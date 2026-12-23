package com.example.backlogbe.assistant.core.eval;

import com.example.backlogbe.assistant.core.api.dto.AssistantChatRequest;
import com.example.backlogbe.assistant.core.api.dto.AssistantChatResponse;
import com.example.backlogbe.assistant.core.api.dto.AssistantSource;
import com.example.backlogbe.assistant.core.audit.AssistantAuditTrace;
import com.example.backlogbe.assistant.core.chat.ChatOrchestrator;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

// =========================================================
// EVAL TRỢ LÝ (chỉ profile dev)
//
// Đọc resources/assistant/screens/{screenKey}/eval.json, hỏi lần lượt từng câu qua ChatOrchestrator
// (cùng luồng với /api/assistant/chat, không qua rate limit), so câu trả lời với
// mustContain / mustNotContain (không phân biệt hoa thường) và kỳ vọng (nếu có) llmCallCount / answerSource /
// answerIntent (đọc từ audit trace của câu đó). month "current" và biến {{...}}: EvalMonthResolver.
// Nhóm câu (group): mặc định chỉ chạy câu không ghi nhóm; câu hỏi mở (group "open") chạy riêng vì tốn lượt gọi LLM
// và cần người đọc chấm theo checklist.
// Không phải unit test: gọi LLM thật, chạy tuần tự nên có thể mất vài phút.
// =========================================================
@Slf4j
@Service
@Profile("dev")
@RequiredArgsConstructor
public class AssistantEvalService {

	private static final String EVAL_PATH = "assistant/screens/%s/eval.json";
	private static final String LANG = "vi";

	// ?group=all: mọi câu, kể cả câu có nhóm
	private static final String GROUP_ALL = "all";

	// UserId trong claude.audit_log khi assistant.claude.enabled=true (quy ước job tự động: SYSTEM:<tên job>)
	private static final String EVAL_USER_ID = "SYSTEM:eval";

	private final ChatOrchestrator chatOrchestrator;
	private final ObjectMapper objectMapper;

	// group: null / rỗng = câu không ghi nhóm; "all" = tất cả; khác = đúng nhóm đó
	public EvalReport run(String screenKey, String group) {

		List<EvalCase> cases = loadCases(screenKey);
		List<EvalResult> results = new ArrayList<>();

		// Lấy 1 lần: cả lượt eval dùng cùng 1 tháng
		YearMonth currentMonth = YearMonth.now();

		long start = System.nanoTime();

		for (int i = 0; i < cases.size(); i++) {
			// index = thứ tự trong eval.json, không đổi khi chỉ chạy 1 nhóm
			if (inGroup(cases.get(i), group)) {
				results.add(runCase(screenKey, i + 1, cases.get(i), currentMonth));
			}
		}

		if (results.isEmpty() && !cases.isEmpty()) {
			throw new IllegalArgumentException("No eval case in group: " + group);
		}

		int passed = (int) results.stream().filter(EvalResult::pass).count();

		log.info("Assistant eval screenKey={} total={} passed={}", screenKey, results.size(), passed);

		return new EvalReport(
				screenKey,
				results.size(),
				passed,
				results.size() - passed,
				elapsedMs(start),
				results
		);
	}

	private static boolean inGroup(EvalCase c, String group) {
		if (GROUP_ALL.equals(group)) {
			return true;
		}
		boolean noGroup = c.group() == null || c.group().isBlank();
		return group == null || group.isBlank() ? noGroup : group.equals(c.group());
	}

	private EvalResult runCase(String screenKey, int index, EvalCase raw, YearMonth currentMonth) {

		long start = System.nanoTime();
		AssistantAuditTrace trace = new AssistantAuditTrace(AssistantAuditTrace.SOURCE_EVAL, null);
		trace.verifiedUserId(EVAL_USER_ID);

		try {
			EvalCase c = EvalMonthResolver.resolve(raw, currentMonth);

			Map<String, String> params = new HashMap<>(c.params() != null ? c.params() : Map.of());
			if (c.month() != null && !c.month().isBlank()) {
				params.put("month", c.month());
			}

			AssistantChatResponse response = chatOrchestrator.chatWithTrace(new AssistantChatRequest(
					screenKey,
					params,
					c.question(),
					List.of(),
					LANG,
					null
			), trace);

			String answer = response.answer() != null ? response.answer() : "";
			String lower = answer.toLowerCase(Locale.ROOT);

			List<String> missing = new ArrayList<>();
			for (String s : nullToEmpty(c.mustContain())) {
				if (!lower.contains(s.toLowerCase(Locale.ROOT))) {
					missing.add(s);
				}
			}

			List<String> unexpected = new ArrayList<>();
			for (String s : nullToEmpty(c.mustNotContain())) {
				if (lower.contains(s.toLowerCase(Locale.ROOT))) {
					unexpected.add(s);
				}
			}

			List<String> tools = response.sources() == null
					? List.of()
					: response.sources().stream().map(AssistantEvalService::sourceText).toList();

			// Kỳ vọng số lần gọi LLM (vd 0 = câu trả lời template), nguồn câu trả lời, loại câu hỏi
			List<String> mismatches = new ArrayList<>();
			if (c.llmCallCount() != null && c.llmCallCount() != trace.llmCallCount()) {
				mismatches.add(mismatch("llmCallCount", c.llmCallCount(), trace.llmCallCount()));
			}
			if (c.answerSource() != null && !c.answerSource().equals(trace.answerSource())) {
				mismatches.add(mismatch("answerSource", c.answerSource(), trace.answerSource()));
			}
			if (c.answerIntent() != null && !c.answerIntent().equals(trace.answerIntent())) {
				mismatches.add(mismatch("answerIntent", c.answerIntent(), trace.answerIntent()));
			}

			return new EvalResult(
					index, c.question(), c.month(),
					missing.isEmpty() && unexpected.isEmpty() && mismatches.isEmpty(),
					missing, unexpected, answer, tools, null,
					elapsedMs(start),
					trace.llmCallCount(), trace.answerSource(), trace.answerIntent(), mismatches,
					c.group(), trace.usedModel(), trace.usedEffort(), trace.modelToolNames(), nullToEmpty(c.checklist())
			);

		} catch (RuntimeException e) {
			// Lỗi 1 câu (LLM bận, timeout, 400, case khai báo sai...) không dừng cả lượt eval
			return new EvalResult(
					index, raw.question(), raw.month(),
					false, List.of(), List.of(), null, List.of(),
					e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : ""),
					elapsedMs(start),
					trace.llmCallCount(), trace.answerSource(), trace.answerIntent(), List.of(),
					raw.group(), trace.usedModel(), trace.usedEffort(), trace.modelToolNames(), nullToEmpty(raw.checklist())
			);
		}
	}

	private static String mismatch(String field, Object expected, Object actual) {
		return field + ": expected=" + expected + " actual=" + actual;
	}

	private List<EvalCase> loadCases(String screenKey) {

		ClassPathResource resource = new ClassPathResource(EVAL_PATH.formatted(screenKey));

		if (!resource.exists()) {
			throw new IllegalArgumentException("Eval file not found: " + EVAL_PATH.formatted(screenKey));
		}

		try (InputStream in = resource.getInputStream()) {
			List<EvalCase> cases = objectMapper.readValue(in, new TypeReference<List<EvalCase>>() {
			});
			return cases != null ? cases : List.of();
		} catch (IOException e) {
			throw new UncheckedIOException("Cannot read eval file: " + EVAL_PATH.formatted(screenKey), e);
		}
	}

	// "<tool> <div> <cost> (yyyy-MM)"
	private static String sourceText(AssistantSource s) {

		StringBuilder sb = new StringBuilder(s.tool());

		if (s.div() != null) {
			sb.append(' ').append(s.div());
		}

		if (s.cost() != null) {
			sb.append(' ').append(s.cost());
		}

		if (s.month() != null) {
			sb.append(" (").append(s.month()).append(')');
		}

		return sb.toString();
	}

	private static List<String> nullToEmpty(List<String> list) {
		return list != null ? list : List.of();
	}

	private static long elapsedMs(long startNanos) {
		return (System.nanoTime() - startNanos) / 1_000_000;
	}
}
