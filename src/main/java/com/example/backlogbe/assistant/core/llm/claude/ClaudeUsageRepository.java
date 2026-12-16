package com.example.backlogbe.assistant.core.llm.claude;

import com.example.backlogbe.logging.RequestTiming;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;

/*
 * [KVH].[dbo].[F2_ProductionControl_AssistantLlmUsage] – token và chi phí từng lần gọi Claude (sql/08_assistant_llm_usage.sql).
 * Dùng để theo dõi chi phí và chặn ngân sách ngày. KHÔNG chứa câu hỏi, câu trả lời, mã nhân viên.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class ClaudeUsageRepository {

	private final NamedParameterJdbcTemplate jdbcTemplate;

	// Chi phí hôm nay chưa ghi được vào bảng (lỗi DB): vẫn tính vào ngân sách, tránh gọi không giới hạn
	private LocalDate unsavedDate;
	private BigDecimal unsavedUsd = BigDecimal.ZERO;

	/**
	 * @param inputTokens usage.input_tokens: KHÔNG gồm token đọc / ghi cache (2 cột riêng)
	 * @param costUsd     null = lần gọi lỗi, không có số token
	 */
	record Usage(
			long auditLogId,
			String model,
			String screenKey,
			String intent,
			Integer inputTokens,
			Integer cacheReadTokens,
			Integer cacheWriteTokens,
			Integer outputTokens,
			BigDecimal costUsd,
			long durationMs,
			String status
	) {
	}

	void saveQuietly(Usage u) {

		try {
			jdbcTemplate.update(
					"""
					INSERT INTO [KVH].[dbo].[F2_ProductionControl_AssistantLlmUsage]
					    (AuditLogId, Model, ScreenKey, Intent, InputTokens, CacheReadTokens, CacheWriteTokens,
					     OutputTokens, CostUsd, DurationMs, Status)
					VALUES
					    (:auditLogId, :model, :screenKey, :intent, :inputTokens, :cacheReadTokens, :cacheWriteTokens,
					     :outputTokens, :costUsd, :durationMs, :status)
					""",
					new MapSqlParameterSource()
							.addValue("auditLogId", u.auditLogId())
							.addValue("model", u.model())
							.addValue("screenKey", u.screenKey())
							.addValue("intent", u.intent())
							.addValue("inputTokens", u.inputTokens())
							.addValue("cacheReadTokens", u.cacheReadTokens())
							.addValue("cacheWriteTokens", u.cacheWriteTokens())
							.addValue("outputTokens", u.outputTokens())
							.addValue("costUsd", u.costUsd())
							.addValue("durationMs", u.durationMs())
							.addValue("status", u.status())
			);
		} catch (DataAccessException e) {
			addUnsaved(u.costUsd());
			log.warn("Claude usage: cannot save rid={} auditLogId={} error={}",
					RequestTiming.rid(), u.auditLogId(), e.getClass().getSimpleName());
		}
	}

	// Chi phí hôm nay (theo giờ server DB). Lỗi DB -> ném: không biết đã tiêu bao nhiêu thì không được gọi Claude
	BigDecimal spentTodayUsd() {

		BigDecimal saved = jdbcTemplate.queryForObject(
				"""
				SELECT COALESCE(SUM(CostUsd), 0)
				FROM [KVH].[dbo].[F2_ProductionControl_AssistantLlmUsage]
				WHERE CreatedAt >= CAST(SYSDATETIME() AS DATE)
				""",
				new MapSqlParameterSource(),
				BigDecimal.class
		);

		return (saved != null ? saved : BigDecimal.ZERO).add(unsavedToday());
	}

	private synchronized void addUnsaved(BigDecimal usd) {
		if (usd != null) {
			unsavedUsd = unsavedToday().add(usd);
			unsavedDate = LocalDate.now();
		}
	}

	private synchronized BigDecimal unsavedToday() {
		return LocalDate.now().equals(unsavedDate) ? unsavedUsd : BigDecimal.ZERO;
	}
}
