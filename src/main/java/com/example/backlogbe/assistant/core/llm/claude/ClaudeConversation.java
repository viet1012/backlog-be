package com.example.backlogbe.assistant.core.llm.claude;

import com.anthropic.client.AnthropicClient;
import com.anthropic.core.JsonValue;
import com.anthropic.core.RequestOptions;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.models.messages.CacheControlEphemeral;
import com.anthropic.models.messages.CacheCreation;
import com.anthropic.models.messages.ContentBlock;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolChoice;
import com.anthropic.models.messages.ToolChoiceNone;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.anthropic.models.messages.Usage;
import com.example.backlogbe.assistant.core.api.dto.ChatMessage;
import com.example.backlogbe.assistant.core.api.dto.ToolCall;
import com.example.backlogbe.assistant.core.config.AssistantProperties;
import com.example.backlogbe.assistant.core.llm.LlmClient;
import com.example.backlogbe.assistant.core.llm.LlmResponse;
import com.example.backlogbe.assistant.core.llm.LlmUnavailableException;
import com.example.backlogbe.assistant.core.prompt.PromptBuilder;
import com.example.backlogbe.assistant.core.tool.AssistantTool;
import com.example.backlogbe.logging.RequestTiming;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

// =========================================================
// 1 CÂU HỎI VỚI CLAUDE (mỗi câu hỏi 1 đối tượng, 1 thread)
//
// Mỗi lần chat() = 1 lần gọi API = 1 cặp START / END audit (+ 1 dòng F2_ProductionControl_AssistantLlmUsage):
//   START lỗi -> LlmUnavailableException, KHÔNG gọi Claude.
//   Claude lỗi -> END ERROR, LlmUnavailableException -> ChatOrchestrator chạy lại câu hỏi bằng LLM nội bộ.
//
// Khác LLM nội bộ:
//   - Câu trả lời có tool_use phải gửi lại NGUYÊN VẸN ở lần gọi sau (gồm block suy luận) -> giữ Message gốc.
//   - Danh sách tool không được đổi giữa các lần gọi: yêu cầu "không gửi tools" đổi thành tool_choice none.
//   - Không gửi temperature (API trả 400); mức suy luận đặt bằng effort, bỏ dòng "Reasoning: low" của gpt-oss.
//   - Cache prompt đặt ở cuối system (phần cố định theo màn hình + ngôn ngữ, gồm cả tools đứng trước system),
//     giữ assistant.claude.cache-ttl. Không cache phần hội thoại: đa số câu hỏi chỉ gọi 1 lần, ghi cache sẽ lỗ.
//   - Kết quả tool "error=…" gửi kèm is_error.
// Log chung chỉ ghi metadata, không ghi nội dung.
// =========================================================
@Slf4j
class ClaudeConversation implements LlmClient {

	private static final BigDecimal MILLION = new BigDecimal(1_000_000);

	private final AnthropicClient client;
	private final AssistantProperties.Claude config;
	private final ClaudeAuditLog auditLog;
	private final ClaudeUsageRepository usageRepository;
	private final ObjectMapper objectMapper;
	private final String userId;
	private final String screenKey;
	private final String intent;

	// Tool của lần gọi đầu, dùng cho mọi lần gọi
	private List<AssistantTool> tools;

	// id tool_use đầu tiên -> câu trả lời gốc chứa nó
	private final Map<String, Message> toolUseMessages = new HashMap<>();

	ClaudeConversation(
			AnthropicClient client,
			AssistantProperties.Claude config,
			ClaudeAuditLog auditLog,
			ClaudeUsageRepository usageRepository,
			ObjectMapper objectMapper,
			String userId,
			String screenKey,
			String intent
	) {
		this.client = client;
		this.config = config;
		this.auditLog = auditLog;
		this.usageRepository = usageRepository;
		this.objectMapper = objectMapper;
		this.userId = userId;
		this.screenKey = screenKey;
		this.intent = intent;
	}

	@Override
	public LlmResponse chat(
			List<ChatMessage> messages,
			List<AssistantTool> requestedTools,
			Duration timeout,
			String toolChoice
	) {

		if (tools == null) {
			tools = requestedTools == null ? List.of() : List.copyOf(requestedTools);
		}

		boolean noToolUse = requestedTools == null || requestedTools.isEmpty() || TOOL_CHOICE_NONE.equals(toolChoice);

		long deadline = System.nanoTime() + callTimeout(timeout).toNanos();
		Request request = buildRequest(messages, noToolUse);
		long logId = startAudit(request.promptText());

		// Thời gian ghi START cũng tính vào timeout của lần gọi
		Duration remaining = Duration.ofNanos(Math.max(1_000_000L, deadline - System.nanoTime()));
		long start = System.nanoTime();
		Result result;

		try {
			Message message = client.messages().create(
					request.params(),
					RequestOptions.builder().timeout(remaining).build()
			);
			result = read(message);

		} catch (RuntimeException e) {
			long ms = elapsedMs(start);
			auditLog.endQuietly(logId, ClaudeAuditLog.STATUS_ERROR, null, e.toString(), null, null);
			usageRepository.saveQuietly(new ClaudeUsageRepository.Usage(logId, config.getModel(), screenKey, intent,
					null, null, null, null, null, ms, ClaudeAuditLog.STATUS_ERROR));
			throw unavailable(e, logId, ms);
		}

		// Ngoài try ở trên: END chỉ được gọi 1 lần cho mỗi LogId
		long ms = elapsedMs(start);
		String status = result.refusal() == null ? ClaudeAuditLog.STATUS_OK : ClaudeAuditLog.STATUS_ERROR;

		auditLog.endQuietly(logId, status, result.auditText(), result.refusal(), result.inputTokens(), result.outputTokens());
		usageRepository.saveQuietly(new ClaudeUsageRepository.Usage(logId, config.getModel(), screenKey, intent,
				result.inputTokens(), result.cacheReadTokens(), result.cacheWriteTokens(), result.outputTokens(),
				costUsd(result), ms, status));

		log.info("LLM call: rid={} llm=claude model={} finish_reason={} inputTokens={} cacheRead={} cacheWrite={} "
						+ "outputTokens={} toolCalls={} auditLogId={} durationMs={}",
				RequestTiming.rid(), config.getModel(), result.response().finishReason(), result.inputTokens(),
				result.cacheReadTokens(), result.cacheWriteTokens(), result.outputTokens(),
				result.response().toolCalls().size(), logId, ms);

		return result.response();
	}

	private long startAudit(String promptText) {

		try {
			return auditLog.start(userId, config.getModel(), promptText);

		} catch (SQLException | RuntimeException e) {
			log.warn("Claude audit: START failed, Claude not called rid={} error={} code={}",
					RequestTiming.rid(), e.getClass().getSimpleName(),
					e instanceof SQLException sql ? sql.getErrorCode() : "-");
			throw new LlmUnavailableException("Claude audit START failed: " + e.getClass().getSimpleName(), e);
		}
	}


	// =========================================================
	// REQUEST
	// =========================================================

	// promptText: toàn bộ text gửi đi (tool, system, hội thoại, kết quả tool) cho audit, dựng song song với params
	private record Request(MessageCreateParams params, String promptText) {
	}

	private Request buildRequest(List<ChatMessage> messages, boolean noToolUse) {

		MessageCreateParams.Builder params = MessageCreateParams.builder()
				.model(config.getModel())
				.maxTokens((long) config.getMaxTokens())
				.outputConfig(OutputConfig.builder().effort(effort(config.getEffort())).build());

		StringBuilder text = new StringBuilder();

		for (AssistantTool tool : tools) {
			params.addTool(toTool(tool));
			section(text, "tool " + tool.name(), tool.description() + "\n" + json(tool.parameters()));
		}

		if (!tools.isEmpty() && noToolUse) {
			params.toolChoice(ToolChoice.ofNone(ToolChoiceNone.builder().build()));
		}

		// Kết quả của mọi tool trong 1 vòng phải nằm chung 1 message user
		List<ContentBlockParam> toolResults = new ArrayList<>();
		boolean hasUser = false;

		for (ChatMessage m : messages) {

			if (!ChatMessage.TOOL.equals(m.role())) {
				flush(params, toolResults);
			}

			switch (m.role()) {
				case ChatMessage.SYSTEM -> {
					String system = withoutReasoningLine(m.content());
					params.systemOfTextBlockParams(List.of(TextBlockParam.builder()
							.text(system)
							.cacheControl(CacheControlEphemeral.builder().ttl(cacheTtl(config.getCacheTtl())).build())
							.build()));
					section(text, "system", system);
				}
				case ChatMessage.USER -> {
					params.addUserMessage(m.content());
					section(text, "user", m.content());
					hasUser = true;
				}
				case ChatMessage.TOOL -> {
					toolResults.add(ContentBlockParam.ofToolResult(ToolResultBlockParam.builder()
							.toolUseId(m.toolCallId())
							.content(m.content())
							.isError(m.content().startsWith("error="))
							.build()));
					section(text, "tool_result " + m.toolCallId(), m.content());
				}
				case ChatMessage.ASSISTANT -> {
					if (m.toolCalls() != null && !m.toolCalls().isEmpty()) {
						params.addMessage(toolUseMessages.get(m.toolCalls().get(0).id()));
						section(text, "assistant", auditText(m.content(), m.toolCalls()));
					} else if (hasUser) {
						params.addAssistantMessage(m.content());
						section(text, "assistant", m.content());
					}
					// Lịch sử bị cắt còn 6 lượt có thể bắt đầu bằng assistant: API bắt buộc message đầu là user -> bỏ
				}
				default -> throw new IllegalArgumentException("Unsupported role: " + m.role());
			}
		}

		flush(params, toolResults);

		return new Request(params.build(), text.toString());
	}

	private static void flush(MessageCreateParams.Builder params, List<ContentBlockParam> toolResults) {
		if (!toolResults.isEmpty()) {
			params.addUserMessageOfContentBlockParams(List.copyOf(toolResults));
			toolResults.clear();
		}
	}

	// parameters(): JSON Schema { type: object, properties: {...}, required: [...] }
	private static Tool toTool(AssistantTool tool) {

		Map<String, Object> schema = tool.parameters();
		Tool.InputSchema.Properties.Builder properties = Tool.InputSchema.Properties.builder();

		if (schema.get("properties") instanceof Map<?, ?> map) {
			map.forEach((name, value) -> properties.putAdditionalProperty(String.valueOf(name), JsonValue.from(value)));
		}

		Tool.InputSchema.Builder input = Tool.InputSchema.builder().properties(properties.build());

		if (schema.get("required") instanceof List<?> required) {
			required.forEach(name -> input.addRequired(String.valueOf(name)));
		}

		return Tool.builder()
				.name(tool.name())
				.description(tool.description())
				.inputSchema(input.build())
				.build();
	}

	private static OutputConfig.Effort effort(String value) {
		return switch (value == null ? "" : value.trim().toLowerCase(Locale.ROOT)) {
			case "low" -> OutputConfig.Effort.LOW;
			case "medium" -> OutputConfig.Effort.MEDIUM;
			case "high" -> OutputConfig.Effort.HIGH;
			case "xhigh" -> OutputConfig.Effort.XHIGH;
			case "max" -> OutputConfig.Effort.MAX;
			default -> throw new LlmUnavailableException("assistant.claude.effort is invalid");
		};
	}

	private static CacheControlEphemeral.Ttl cacheTtl(String value) {
		return switch (value == null ? "" : value.trim().toLowerCase(Locale.ROOT)) {
			case "5m" -> CacheControlEphemeral.Ttl.TTL_5M;
			case "1h" -> CacheControlEphemeral.Ttl.TTL_1H;
			default -> throw new LlmUnavailableException("assistant.claude.cache-ttl is invalid");
		};
	}

	private static String withoutReasoningLine(String system) {
		String line = PromptBuilder.reasoningLine(null);
		return system.endsWith(line) ? system.substring(0, system.length() - line.length()).stripTrailing() : system;
	}

	private Duration callTimeout(Duration timeout) {
		Duration configured = Duration.ofSeconds(Math.max(1, config.getTimeoutSeconds()));
		return timeout != null && timeout.compareTo(configured) < 0 ? timeout : configured;
	}


	// =========================================================
	// RESPONSE
	// =========================================================

	// inputTokens: usage.input_tokens (không gồm cache). cacheWrite1hTokens: phần của cacheWriteTokens ghi với TTL 1 giờ
	// (giá khác). refusal: null = trả lời bình thường
	private record Result(
			LlmResponse response,
			String auditText,
			String refusal,
			int inputTokens,
			int cacheReadTokens,
			int cacheWriteTokens,
			int cacheWrite1hTokens,
			int outputTokens
	) {
	}

	private Result read(Message message) {

		Usage usage = message.usage();
		int input = (int) usage.inputTokens();
		int cacheRead = usage.cacheReadInputTokens().orElse(0L).intValue();
		int cacheWrite = usage.cacheCreationInputTokens().orElse(0L).intValue();
		int cacheWrite1h = usage.cacheCreation().map(CacheCreation::ephemeral1hInputTokens).orElse(0L).intValue();
		int output = (int) usage.outputTokens();

		StopReason stopReason = message.stopReason().orElse(StopReason.END_TURN);
		StringBuilder content = new StringBuilder();
		List<ToolCall> toolCalls = new ArrayList<>();

		for (ContentBlock block : message.content()) {

			block.text().ifPresent(t -> content.append(t.text()));

			// Dừng vì lý do khác (hết max_tokens) thì tham số tool có thể bị cắt dở -> không chạy
			if (StopReason.TOOL_USE.equals(stopReason)) {
				block.toolUse().ifPresent(use ->
						toolCalls.add(new ToolCall(use.id(), use.name(), json(use._input().convert(Map.class)))));
			}
		}

		if (!toolCalls.isEmpty()) {
			toolUseMessages.put(toolCalls.get(0).id(), message);
		}

		boolean refused = StopReason.REFUSAL.equals(stopReason);
		String auditText = auditText(content.toString(), toolCalls);

		// promptTokens = toàn bộ prompt (cả phần đọc / ghi cache), để so với prompt-token-warn.
		// Từ chối: content rỗng -> ChatOrchestrator ném LlmEmptyException -> LLM nội bộ
		LlmResponse response = new LlmResponse(
				refused ? "" : content.toString().trim(),
				List.copyOf(toolCalls),
				finishReason(stopReason),
				input + cacheRead + cacheWrite,
				output
		);

		return new Result(response, auditText, refused ? "stop_reason=refusal" : null, input, cacheRead, cacheWrite,
				cacheWrite1h, output);
	}

	// Cùng giá trị với API OpenAI-compatible (ChatOrchestrator so "length")
	private static String finishReason(StopReason reason) {
		if (StopReason.TOOL_USE.equals(reason)) {
			return "tool_calls";
		}
		if (StopReason.MAX_TOKENS.equals(reason) || StopReason.MODEL_CONTEXT_WINDOW_EXCEEDED.equals(reason)) {
			return "length";
		}
		return StopReason.END_TURN.equals(reason) ? "stop" : reason.asString();
	}

	private BigDecimal costUsd(Result r) {

		AssistantProperties.Price price = config.getPrice();

		return price.getInput().multiply(BigDecimal.valueOf(r.inputTokens()))
				.add(price.getCacheRead().multiply(BigDecimal.valueOf(r.cacheReadTokens())))
				.add(price.getCacheWrite().multiply(BigDecimal.valueOf(r.cacheWriteTokens() - r.cacheWrite1hTokens())))
				.add(price.getCacheWrite1h().multiply(BigDecimal.valueOf(r.cacheWrite1hTokens())))
				.add(price.getOutput().multiply(BigDecimal.valueOf(r.outputTokens())))
				.divide(MILLION, 6, RoundingMode.HALF_UP);
	}

	// Log chung chỉ ghi loại lỗi / HTTP status; message đầy đủ nằm trong audit (ErrorMsg)
	private static LlmUnavailableException unavailable(RuntimeException e, long logId, long ms) {

		if (e instanceof AnthropicServiceException service) {

			int status = service.statusCode();

			// Sai key, sai quyền, sai model, sai request: không tự hết, cần người sửa
			if (status == 400 || status == 401 || status == 403 || status == 404) {
				log.error("LLM call: rid={} llm=claude HTTP {} auditLogId={} durationMs={} (check assistant.claude.*)",
						RequestTiming.rid(), status, logId, ms);
			} else {
				log.warn("LLM call: rid={} llm=claude HTTP {} auditLogId={} durationMs={}",
						RequestTiming.rid(), status, logId, ms);
			}
			return new LlmUnavailableException("Claude HTTP " + status, e);
		}

		log.warn("LLM call: rid={} llm=claude failed {} auditLogId={} durationMs={}",
				RequestTiming.rid(), e.getClass().getSimpleName(), logId, ms);
		return new LlmUnavailableException("Claude call failed: " + e.getClass().getSimpleName(), e);
	}


	// =========================================================
	// HELPER
	// =========================================================

	private static String auditText(String content, List<ToolCall> toolCalls) {

		StringBuilder sb = new StringBuilder(content == null ? "" : content);

		for (ToolCall call : toolCalls) {
			if (!sb.isEmpty()) {
				sb.append('\n');
			}
			sb.append("[tool_use ").append(call.id()).append("] ").append(call.name()).append(' ').append(call.arguments());
		}

		return sb.toString();
	}

	private static void section(StringBuilder text, String title, String content) {
		if (!text.isEmpty()) {
			text.append("\n\n");
		}
		text.append("=== ").append(title).append(" ===\n").append(content);
	}

	private String json(Object value) {
		try {
			return objectMapper.writeValueAsString(value);
		} catch (JsonProcessingException e) {
			throw new IllegalStateException("Cannot serialize tool data", e);
		}
	}

	private static long elapsedMs(long startNanos) {
		return (System.nanoTime() - startNanos) / 1_000_000;
	}
}
