package com.example.backlogbe.assistant.core.llm.claude;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.example.backlogbe.assistant.core.config.AssistantProperties;
import com.example.backlogbe.assistant.core.llm.LlmCircuitBreaker;
import com.example.backlogbe.assistant.core.llm.LlmClient;
import com.example.backlogbe.assistant.core.llm.LlmConcurrencyLimiter;
import com.example.backlogbe.logging.RequestTiming;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

// =========================================================
// CHỌN CLAUDE CHO 1 CÂU HỎI (assistant.claude.*)
//
// open() trả Optional rỗng -> ChatOrchestrator dùng LLM nội bộ như cũ. Chỉ mở Claude khi ĐỦ mọi điều kiện:
//   1. assistant.claude.enabled = true và đủ cấu hình (API key, workspace, app-code, DB audit)
//   2. screenKey nằm trong assistant.claude.screen-keys (màn hình được phép gửi dữ liệu ra ngoài)
//   3. Có mã người gọi đã xác thực (audit phải đúng người)
//   4. Chưa hết ngân sách ngày (không đọc được chi phí -> coi như hết)
//   5. Mạch Claude không mở (lỗi liên tiếp -> nghỉ assistant.llm.circuit-open-seconds giây)
// =========================================================
@Slf4j
@Component
public class ClaudeProvider {

	private final AssistantProperties.Claude config;
	private final ClaudeAuditLog auditLog;
	private final ClaudeUsageRepository usageRepository;
	private final ObjectMapper objectMapper;
	private final LlmCircuitBreaker circuitBreaker;
	// Suất riêng: câu hỏi Claude không chiếm suất của LLM nội bộ
	private final LlmConcurrencyLimiter concurrencyLimiter;

	// null = tắt hoặc thiếu cấu hình
	private final AnthropicClient client;

	ClaudeProvider(
			AssistantProperties properties,
			ClaudeAuditLog auditLog,
			ClaudeUsageRepository usageRepository,
			ObjectMapper objectMapper
	) {
		this.config = properties.getClaude();
		this.auditLog = auditLog;
		this.usageRepository = usageRepository;
		this.objectMapper = objectMapper;
		this.circuitBreaker = new LlmCircuitBreaker("claude", properties);
		this.concurrencyLimiter = new LlmConcurrencyLimiter(config.getMaxConcurrent(), properties);
		this.client = createClient();
	}

	/**
	 * @param verifiedUserId mã NV của phiên đăng nhập hoặc "SYSTEM:<tên job>"; null = chưa xác thực
	 * @param intent         loại câu hỏi (AnswerGuide.intent), chỉ để thống kê chi phí; có thể null
	 * @return client dùng cho ĐÚNG 1 câu hỏi (giữ trạng thái hội thoại, không dùng chung giữa các request)
	 */
	public Optional<LlmClient> open(String verifiedUserId, String screenKey, String intent) {

		if (client == null || screenKey == null || !config.getScreenKeys().contains(screenKey)
				|| verifiedUserId == null || verifiedUserId.isBlank()) {
			return Optional.empty();
		}

		// allow() sau cùng: khi mạch đang thử lại, allow() = true tính là 1 lượt thử
		if (!withinBudget() || !circuitBreaker.allow()) {
			return Optional.empty();
		}

		return Optional.of(new ClaudeConversation(
				client, config, auditLog, usageRepository, objectMapper, verifiedUserId, screenKey, intent));
	}

	public LlmCircuitBreaker circuitBreaker() {
		return circuitBreaker;
	}

	public LlmConcurrencyLimiter concurrencyLimiter() {
		return concurrencyLimiter;
	}

	private boolean withinBudget() {

		BigDecimal budget = config.getDailyBudgetUsd();

		if (budget == null || budget.signum() <= 0) {
			return true;
		}

		try {
			BigDecimal spent = usageRepository.spentTodayUsd();

			if (spent.compareTo(budget) >= 0) {
				log.warn("Claude: daily budget reached rid={} spentUsd={} budgetUsd={}", RequestTiming.rid(), spent, budget);
				return false;
			}
			return true;

		} catch (DataAccessException e) {
			log.warn("Claude: cannot read daily cost, skip rid={} error={}", RequestTiming.rid(), e.getClass().getSimpleName());
			return false;
		}
	}

	private AnthropicClient createClient() {

		if (!config.isEnabled()) {
			log.info("Claude: disabled");
			return null;
		}

		List<String> missing = missingKeys();

		if (!missing.isEmpty()) {
			// Chỉ ghi tên key, không ghi giá trị
			log.error("Claude: enabled but not configured, using local LLM only. Missing: {}", missing);
			return null;
		}

		log.info("Claude: enabled model={} effort={} screens={} dailyBudgetUsd={}",
				config.getModel(), config.getEffort(), config.getScreenKeys(), config.getDailyBudgetUsd());

		// maxRetries(0): mỗi dòng audit START / END ứng với đúng 1 lần gọi API; lỗi thì về LLM nội bộ, không thử lại
		return AnthropicOkHttpClient.builder()
				.apiKey(config.getApiKey().trim())
				.maxRetries(0)
				.build();
	}

	private List<String> missingKeys() {

		List<String> missing = new ArrayList<>();

		check(missing, "api-key (ANTHROPIC_API_KEY)", config.getApiKey());
		check(missing, "model", config.getModel());
		check(missing, "workspace", config.getWorkspace());
		check(missing, "app-code", config.getAppCode());
		check(missing, "audit-db.url", config.getAuditDb().getUrl());
		check(missing, "audit-db.username", config.getAuditDb().getUsername());
		check(missing, "audit-db.password (CLAUDE_AUDIT_DB_PASSWORD)", config.getAuditDb().getPassword());

		return missing;
	}

	private static void check(List<String> missing, String name, String value) {
		if (value == null || value.isBlank()) {
			missing.add(name);
		}
	}
}
