package com.example.backlogbe.assistant.core.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

// =========================================================
// ASSISTANT CONFIG (assistant.*)
//
// assistant.name  : tên mascot hiển thị / xưng trong prompt (placeholder {{assistantName}} trong .md)
// assistant.llm.* : LLM nội bộ chạy LM Studio, API OpenAI-compatible, không cần API key.
// assistant.audit.*: file audit JSONL của /api/assistant/chat (enabled, dir).
// assistant.template-answers.enabled: câu trả lời template (không gọi LLM) cho intent có kết luận tính sẵn.
// assistant.claude.*: Claude API cho câu hỏi cần LLM (mặc định tắt; lỗi / hết ngân sách -> LLM nội bộ).
// =========================================================
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "assistant")
public class AssistantProperties {

	public static final String DEFAULT_NAME = "AI Assistant";

	private String name = DEFAULT_NAME;

	private Llm llm = new Llm();

	private Audit audit = new Audit();

	private TemplateAnswers templateAnswers = new TemplateAnswers();

	private RateLimit rateLimit = new RateLimit();

	private Claude claude = new Claude();

	// assistant.rate-limit.*: giới hạn số request /api/assistant/chat mỗi phút.
	//   Khóa = mã nhân viên (header X-Employee-Id) nếu có, không thì IP client – nhiều người sau cùng 1 NAT / proxy
	//   không còn chia chung 1 hạn mức (audit 2026-11-10).
	//   per-minute          : mọi request (kể cả câu trả lời template, rất rẻ) – chặn lạm dụng / vòng lặp FE.
	//   llm-per-minute      : chỉ request thật sự gọi LLM (đắt) – 0 = không giới hạn riêng.
	@Getter
	@Setter
	public static class RateLimit {

		private int perMinute = 60;

		private int llmPerMinute = 15;
	}

	// Trống -> DEFAULT_NAME
	public String resolvedName() {
		return name == null || name.isBlank() ? DEFAULT_NAME : name.trim();
	}

	@Getter
	@Setter
	public static class Llm {

		// vd http://192.168.122.16:1234/v1 (không có "/" ở cuối)
		private String baseUrl = "http://192.168.122.16:1234/v1";

		private String model = "openai/gpt-oss-20b";

		// Timeout đọc response (giây). Connect timeout cố định 5 giây.
		private int timeoutSeconds = 180;

		// Gồm cả token reasoning của gpt-oss
		private int maxTokens = 3000;

		private double temperature = 0.2;

		// Số câu hỏi xử lý đồng thời tối đa (1 suất = cả vòng tool calling của 1 câu hỏi).
		private int maxConcurrent = 4;

		// Hết suất: chờ tối đa bấy nhiêu giây để lấy suất, hết giờ -> 503 LLM_BUSY (0 = không chờ, trả 503 ngay).
		private int queueTimeoutSeconds = 30;

		// Số câu hỏi được xếp hàng chờ suất cùng lúc; quá -> 503 LLM_BUSY ngay (bảo vệ khi quá tải).
		private int maxQueue = 16;

		// Gửi "reasoning_effort" nếu có giá trị. Mặc định để trống (không gửi):
		// mức suy luận đặt bằng dòng "Reasoning: low" trong system prompt.
		private String reasoningEffort = "";

		// Prompt (ước tính trước khi gọi, hoặc promptTokens thực tế) vượt mức này -> log WARN (kèm screenKey, intent).
		// Context Length model hiện 16384; chừa chỗ cho câu trả lời + reasoning.
		private int promptTokenWarn = 13000;

		// Ước tính token từ số ký tự prompt (tiếng Việt có dấu + nhãn dữ liệu); hiệu chỉnh theo audit
		// (promptChars / promptTokens của lần gọi đầu). Chưa gồm mô tả tool.
		private double charsPerToken = 3.0;

		// Ngắt nhanh khi LLM treo (LlmCircuitBreaker): số lần lỗi LLM (timeout / HTTP / không kết nối) liên tiếp để
		// mở mạch; trong circuit-open-seconds giây sau đó câu hỏi cần LLM trả 503 LLM_ERROR ngay thay vì chờ ~170 s.
		// 0 = tắt. Hết thời gian mở mạch: cho 1 request thử lại, thành công thì đóng mạch.
		private int circuitFailureThreshold = 2;

		private int circuitOpenSeconds = 60;
	}

	// assistant.audit.* – file audit JSONL (logger "assistant.audit", cấu hình appender trong logback-spring.xml)
	@Getter
	@Setter
	public static class Audit {

		// false -> không ghi audit
		private boolean enabled = true;

		// Thư mục file audit (logback đọc trực tiếp key này); file: <dir>/assistant-audit-yyyy-MM-dd.jsonl
		private String dir = "logs/assistant";
	}

	// assistant.template-answers.* – câu trả lời do code render (AnswerGuide.directAnswer), không gọi LLM
	@Getter
	@Setter
	public static class TemplateAnswers {

		// false -> mọi câu hỏi đi qua LLM (khối KẾT LUẬN vẫn chèn như trước)
		private boolean enabled = true;
	}

	// assistant.claude.* – Claude API (core/llm/claude). Dữ liệu màn hình được gửi ra ngoài công ty:
	// chỉ màn hình trong screenKeys và chỉ người dùng có phiên đăng nhập hợp lệ.
	@Getter
	@Setter
	public static class Claude {

		private boolean enabled = false;

		// screenKey được phép gửi dữ liệu cho Claude; trống = không màn hình nào
		private List<String> screenKeys = new ArrayList<>();

		// Chỉ đặt qua biến môi trường ANTHROPIC_API_KEY
		private String apiKey = "";

		private String model = "claude-opus-5-5";

		// low | medium | high | xhigh | max
		private String effort = "low";

		// Gồm cả token suy luận
		private int maxTokens = 16000;

		// Timeout mỗi lần gọi (giây)
		private int timeoutSeconds = 60;

		// Tổng thời gian tối đa dành cho Claude trong 1 câu hỏi (giây); hết -> LLM nội bộ dùng phần còn lại của 170 s
		private int conversationTimeoutSeconds = 90;

		// Số câu hỏi Claude xử lý đồng thời, tách khỏi assistant.llm.max-concurrent (hàng đợi: dùng chung assistant.llm.*queue*)
		private int maxConcurrent = 8;

		// Thời gian giữ cache prompt: 5m | 1h. Phần cố định ~30k token; người dùng hỏi cách nhau thường > 5 phút nên 1h rẻ hơn
		// (audit 2026-12-16/17, 24 câu: 5m phải ghi lại cache 9 lần, 1h 3 lần). Ghi 1h đắt hơn: price.cache-write-1h
		private String cacheTtl = "1h";

		// Như assistant.llm.prompt-token-warn (WARN + ngân sách kết quả tool). Đặt theo chi phí, không theo context window.
		// Prompt gốc thực tế 33k–43k token (audit 2026-12-16): phải chừa đủ cho kết quả tool của các vòng sau
		private int promptTokenWarn = 60000;

		// Như assistant.llm.chars-per-token, đo với tokenizer của Claude (audit 2026-12-16: ~1.5, gồm cả mô tả tool)
		private double charsPerToken = 1.5;

		// Mỗi kết quả tool / pre-fetch gửi Claude được dài ít nhất bấy nhiêu ký tự. Giới hạn của từng tool
		// (AssistantTool.maxResultLength) đặt theo context 16k của LLM nội bộ, làm mất phần cuối của kết quả dài
		private int toolResultMaxChars = 8000;

		// USD / ngày theo bảng F2_ProductionControl_AssistantLlmUsage; 0 = không giới hạn
		private BigDecimal dailyBudgetUsd = new BigDecimal("5");

		// Tham số @WORKSPACE, @APP_CODE của claude.CLAUDE_LOG_START
		private String workspace = "";

		private String appCode = "";

		private Price price = new Price();

		private AuditDb auditDb = new AuditDb();
	}

	// assistant.claude.price.* – USD / 1 triệu token
	@Getter
	@Setter
	public static class Price {

		private BigDecimal input = new BigDecimal("4");

		private BigDecimal output = new BigDecimal("20");

		private BigDecimal cacheRead = new BigDecimal("0.20");

		// Ghi cache 5 phút
		private BigDecimal cacheWrite = new BigDecimal("5");

		// Ghi cache 1 giờ
		private BigDecimal cacheWrite1h = new BigDecimal("8");
	}

	// assistant.claude.audit-db.* – DB chứa claude.CLAUDE_LOG_START / CLAUDE_LOG_END (mật khẩu: CLAUDE_AUDIT_DB_PASSWORD)
	@Getter
	@Setter
	public static class AuditDb {

		private String url = "";

		private String username = "";

		private String password = "";
	}
}
