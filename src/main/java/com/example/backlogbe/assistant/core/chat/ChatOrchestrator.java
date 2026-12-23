package com.example.backlogbe.assistant.core.chat;

import com.example.backlogbe.assistant.core.api.AssistantExceptionHandler;
import com.example.backlogbe.assistant.core.api.AssistantRateLimiter;
import com.example.backlogbe.assistant.core.api.dto.AssistantCard;
import com.example.backlogbe.assistant.core.api.dto.AssistantChart;
import com.example.backlogbe.assistant.core.api.dto.AssistantChatRequest;
import com.example.backlogbe.assistant.core.audit.AssistantAuditLogger;
import com.example.backlogbe.assistant.core.audit.AssistantAuditTrace;
import com.example.backlogbe.assistant.core.config.AssistantProperties;
import com.example.backlogbe.assistant.core.api.dto.AssistantChatResponse;
import com.example.backlogbe.assistant.core.api.dto.AssistantSource;
import com.example.backlogbe.assistant.core.api.dto.AssistantSuggestion;
import com.example.backlogbe.assistant.core.api.dto.ChatMessage;
import com.example.backlogbe.assistant.core.api.dto.ToolCall;
import com.example.backlogbe.assistant.core.llm.LlmBusyException;
import com.example.backlogbe.assistant.core.llm.LlmCircuitBreaker;
import com.example.backlogbe.assistant.core.llm.LlmClient;
import com.example.backlogbe.assistant.core.llm.LlmConcurrencyLimiter;
import com.example.backlogbe.assistant.core.llm.LlmEmptyException;
import com.example.backlogbe.assistant.core.llm.LlmResponse;
import com.example.backlogbe.assistant.core.llm.LlmTruncatedException;
import com.example.backlogbe.assistant.core.llm.LlmUnavailableException;
import com.example.backlogbe.assistant.core.llm.claude.ClaudeProvider;
import com.example.backlogbe.assistant.core.month.QuestionMonthDetector;
import com.example.backlogbe.assistant.core.month.ToolMonthScope;
import com.example.backlogbe.assistant.core.postprocess.AnswerPostProcessor;
import com.example.backlogbe.assistant.core.prefetch.PrefetchRule;
import com.example.backlogbe.assistant.core.prompt.PromptBuilder;
import com.example.backlogbe.assistant.core.screen.AnswerGuide;
import com.example.backlogbe.assistant.core.screen.ScreenModule;
import com.example.backlogbe.assistant.core.screen.ScreenRegistry;
import com.example.backlogbe.assistant.core.tool.AssistantTool;
import com.example.backlogbe.logging.RequestTiming;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

// =========================================================
// CHAT ORCHESTRATOR (chung cho mọi màn hình; mọi thứ riêng màn hình lấy qua ScreenRegistry)
//
// validate -> hướng dẫn trả lời (ScreenModule.answerGuide, chỉ câu hỏi theo tháng đang xem)
//   -> có directAnswer + assistant.template-answers.enabled: trả câu trả lời template ngay (hậu xử lý + suggestions),
//      KHÔNG gọi LLM, không context / pre-fetch, không giữ suất LLM (audit answerSource="template", llmCallCount=0)
// -> context theo screenKey (ScreenModule.buildContext)
//   -> tháng nhắc trong câu hỏi (QuestionMonthDetector): màn hình hỗ trợ tháng thì dựng thêm
//      context rút gọn tối đa 2 tháng được hỏi (ScreenModule.buildCompactContext)
//   -> pre-fetch tool (ScreenModule.prefetchRules) theo tháng được hỏi -> lưu ý tháng ở cuối câu hỏi
//   -> hướng dẫn trả lời (đã tính ở bước đầu): khối kết luận đặt ngay trước
//      "Câu hỏi:"; toolsSufficient + mọi tool pre-fetch ra kết quả -> gọi LLM với tool_choice "none"
//      (server vẫn trả tool_calls: không chạy; content rỗng thì gọi lại 1 lần không gửi tools)
//   -> prompt -> LLM (+ tool calling; tham số month của tool qua ToolMonthScope)
//      LLM = Claude nếu ClaudeProvider.open cho phép (assistant.claude.*, mặc định tắt); Claude lỗi / không trả lời
//      -> chạy lại từ prompt gốc bằng LLM nội bộ. 1 câu hỏi không trộn 2 LLM trong cùng 1 hội thoại.
//   -> hậu xử lý (AnswerPostProcessor): thay mã nội bộ, (vi) dấu phẩy thập phân thành dấu chấm.
// Log chung: chỉ screenKey, số lần gọi LLM, tên tool, thời gian xử lý, lỗi.
// KHÔNG log câu hỏi / câu trả lời / params / tham số tool vào log chung.
// Audit (AssistantAuditLogger, file riêng): 1 dòng / request gồm câu hỏi, câu trả lời, params, thời gian từng bước.
// Kết quả tool: chỉ log (DEBUG) khi chạy profile "dev".
// =========================================================
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatOrchestrator {

	static final int MAX_HISTORY = 6;
	static final int MAX_QUESTION_LENGTH = 2000;
	static final int MAX_HISTORY_CONTENT_LENGTH = 4000;
	static final int MAX_PARAMS = 20;
	static final int MAX_PARAM_VALUE_LENGTH = 100;

	private static final Pattern SCREEN_KEY = Pattern.compile("^[a-z0-9-]{1,50}$");

	// Số vòng chạy tool tối đa cho 1 câu hỏi
	static final int MAX_TOOL_ROUNDS = 3;

	// answerIntent trong audit khi PromptGuard từ chối câu đòi in hướng dẫn hệ thống
	static final String INTENT_PROMPT_GUARD = "prompt_guard";
	// Câu hỏi tiếng Nhật, LLM lỗi nhưng đã có câu trả lời template tiếng Anh
	private static final String UNTRANSLATED_NOTE_JA = "（現在、日本語に翻訳できないため、英語で表示します。）\n\n";
	// answerIntent khi PromptGuard từ chối yêu cầu soạn email / văn bản / dịch / code
	static final String INTENT_OFF_TOPIC = "off_topic";

	// Tổng thời gian tối đa cho 1 câu hỏi (FE timeout 190s)
	static final Duration MAX_TOTAL_DURATION = Duration.ofSeconds(170);

	// Còn ít hơn mức này thì không gọi LLM nữa
	private static final Duration MIN_CALL_DURATION = Duration.ofSeconds(1);

	private final ScreenRegistry screenRegistry;
	private final PromptBuilder promptBuilder;
	private final JapaneseQuestionNormalizer japaneseNormalizer;
	private final AnswerPostProcessor answerPostProcessor;
	private final LlmClient llmClient;
	private final LlmConcurrencyLimiter concurrencyLimiter;
	private final LlmCircuitBreaker circuitBreaker;
	private final ClaudeProvider claudeProvider;
	private final ObjectMapper objectMapper;
	private final Environment environment;
	private final AssistantProperties assistantProperties;
	private final AssistantAuditLogger auditLogger;
	private final AssistantRateLimiter rateLimiter;

	// Profile được log toàn bộ kết quả tool (DEBUG)
	private static final String DEV_PROFILE = "dev";

	public AssistantChatResponse chat(AssistantChatRequest request) {
		return chat(request, null);
	}

	/**
	 * @param userId mã nhân viên (header X-Employee-Id, đã kiểm định dạng; null = không có) – chỉ ghi vào audit log
	 */
	public AssistantChatResponse chat(AssistantChatRequest request, String userId) {
		return chat(request, userId, null, null);
	}

	/**
	 * @param clientKey khóa rate limit (AssistantRateLimiter.clientKey); chỉ request gọi LLM mới tính vào
	 *                  hạn mức llm-per-minute (câu trả lời template không tính)
	 * @param verifiedUserId mã NV từ phiên đăng nhập (token); null = chưa xác thực -> chỉ dùng LLM nội bộ
	 */
	public AssistantChatResponse chat(AssistantChatRequest request, String userId, String clientKey, String verifiedUserId) {
		AssistantAuditTrace trace = new AssistantAuditTrace(AssistantAuditTrace.SOURCE_CHAT, userId);
		trace.verifiedUserId(verifiedUserId);
		return chatWithTrace(request, trace, clientKey);
	}

	/**
	 * @param source nguồn request cho audit log: AssistantAuditTrace.SOURCE_CHAT | SOURCE_EVAL
	 */
	public AssistantChatResponse chatForEval(AssistantChatRequest request, String userId, String source) {
		return chatWithTrace(request, new AssistantAuditTrace(source, userId));
	}

	/**
	 * Tên riêng (không overload chat) để tránh mơ hồ khi gọi chat(request, null).
	 *
	 * @param trace audit trace do người gọi tạo (eval đọc lại llmCallCount / answerSource sau khi chạy)
	 */
	public AssistantChatResponse chatWithTrace(AssistantChatRequest request, AssistantAuditTrace trace) {
		return chatWithTrace(request, trace, null);
	}

	public AssistantChatResponse chatWithTrace(AssistantChatRequest request, AssistantAuditTrace trace, String clientKey) {

		// Audit: đúng 1 dòng / request (thành công hoặc lỗi), ghi ở finally
		try {
			AssistantChatResponse response = doChat(request, trace, clientKey);
			trace.success(response.answer());
			return trace.usedEngine() == null ? response
					: response.withAnsweredBy(new AssistantChatResponse.AnsweredBy(
							trace.usedEngine(), trace.usedModel(), trace.fallback()));

		} catch (RuntimeException e) {
			trace.failure(AssistantExceptionHandler.codeOf(e), e.getMessage());
			throw e;

		} finally {
			auditLogger.write(trace);
		}
	}

	private AssistantChatResponse doChat(AssistantChatRequest request, AssistantAuditTrace trace, String clientKey) {

		if (request == null) {
			throw new IllegalArgumentException("Request body is required.");
		}

		// Giá trị thô trước validate (validate lỗi vẫn có câu hỏi trong audit); ghi đè bằng giá trị đã validate
		trace.request(request.screenKey(), request.lang(), null, abbreviate(request.question(), MAX_QUESTION_LENGTH));

		String screenKey = validateScreenKey(request.screenKey());
		String question = validateQuestion(request.question());
		Map<String, String> params = validateParams(request.params());
		boolean localOnly = isLocalOnly(request.engine());
		List<ChatMessage> history = sanitizeHistory(request.history());
		// Câu hỏi tiếng Anh / Nhật rõ ràng -> trả lời bằng ngôn ngữ đó dù FE gửi lang=vi
		String replyLang = PromptGuard.effectiveLang(question, validateLang(request.lang()));
		// Nhãn context / tool / kết luận / chart: chỉ có vi, en
		String lang = PromptBuilder.dataLang(replyLang);
		boolean japanese = PromptBuilder.LANG_JA.equals(replyLang);
		// Bản dùng để nhận diện tháng, loại câu hỏi, pre-fetch; LLM vẫn nhận câu gốc
		String matchQuestion = japanese ? japaneseNormalizer.normalize(question, screenKey) : question;

		trace.request(screenKey, replyLang, params, question);

		Route localRoute = new Route(llmClient, circuitBreaker, assistantProperties.getLlm().getModel(),
				reasoningEffort(question), assistantProperties.getLlm().getPromptTokenWarn(),
				assistantProperties.getLlm().getCharsPerToken(), 0, MAX_TOTAL_DURATION, false);
		trace.model(AssistantAuditTrace.ENGINE_LOCAL, localRoute.model(), localRoute.effort());

		long start = System.nanoTime();
		int[] llmCalls = {0};
		// Tool đã gọi thành công (giữ thứ tự, bỏ trùng)
		Set<AssistantSource> sources = new LinkedHashSet<>();
		// Tháng câu trả lời dùng khi khác tháng đang xem (null = tháng đang xem)
		String[] answeredMonth = {null};
		// Log: số tháng phụ đã dựng context; promptTokens của lần gọi LLM đầu tiên (prompt gốc, gồm khối tháng phụ)
		int[] extraMonths = {0};
		Integer[] promptTokens = {null};
		boolean ok = false;
		String answerSource = AssistantAuditTrace.ANSWER_LLM;

		try {
			// Đòi in / bỏ qua hướng dẫn hệ thống: từ chối ngay, không gọi LLM
			if (PromptGuard.isPromptExtraction(question)) {
				trace.templateAnswer(INTENT_PROMPT_GUARD);
				answerSource = AssistantAuditTrace.ANSWER_TEMPLATE;
				ok = true;
				return new AssistantChatResponse(PromptGuard.refusal(replyLang), List.of(), null);
			}

			// Yêu cầu soạn email / văn bản / dịch / code: ngoài phạm vi, từ chối ngay, không gọi LLM
			if (PromptGuard.isOffTopicTask(question)) {
				trace.templateAnswer(INTENT_OFF_TOPIC);
				answerSource = AssistantAuditTrace.ANSWER_TEMPLATE;
				ok = true;
				return new AssistantChatResponse(PromptGuard.offTopicRefusal(replyLang), List.of(), null);
			}

			ScreenModule module = screenRegistry.find(screenKey);
			screenRegistry.checkParams(screenKey, params);

			boolean supportsMonth = module != null && module.supportsMonthQuestions();

			// Tháng nhắc trong câu hỏi (QuestionMonthDetector); màn hình hỗ trợ tháng: dựng thêm context tháng được hỏi
			QuestionMonthDetector.MonthPlan plan =
					QuestionMonthDetector.plan(matchQuestion, supportsMonth, params, YearMonth.now());

			// Hướng dẫn trả lời của màn hình (chỉ câu hỏi theo tháng đang xem; params tháng đang xem = params gốc)
			List<String> previousQuestions = previousQuestions(history, screenKey, japanese);
			AnswerGuide guide = answerGuide(module, screenKey, matchQuestion, previousQuestions, plan, params, lang);
			trace.intentMatch(guide != null ? guide.intentMatch() : null);

			// Câu trả lời template: code render sẵn -> không context / pre-fetch / LLM, không giữ suất LLM
			boolean hasTemplate = guide != null && guide.hasDirectAnswer()
					&& assistantProperties.getTemplateAnswers().isEnabled();
			// Template không có bản Nhật: số vẫn do code tính, LLM chỉ dịch (PromptBuilder.precomputedAnswer)
			String toTranslate = japanese && hasTemplate ? guide.directAnswer() : null;

			if (hasTemplate && toTranslate == null) {

				trace.templateAnswer(guide.intent());
				answerSource = AssistantAuditTrace.ANSWER_TEMPLATE;

				String answer = answerPostProcessor.process(guide.directAnswer(), screenKey, lang);
				List<AssistantChart> charts = charts(module, screenKey, guide, matchQuestion, plan, params, lang);
				AssistantCard card = card(module, screenKey, guide, matchQuestion, plan, params, lang);
				ok = true;

				return new AssistantChatResponse(answer, List.of(), null, suggestions(guide), charts, card);
			}

			// Chỉ request gọi LLM mới tính vào hạn mức llm-per-minute
			if (clientKey != null) {
				rateLimiter.checkLlm(clientKey);
			}

			// Claude (nếu được phép) hoặc LLM nội bộ; request.engine = "local" -> luôn LLM nội bộ
			Route claudeRoute = localOnly ? null : claudeRoute(trace.verifiedUserId(), screenKey, guide);

			if (claudeRoute != null) {
				trace.model(AssistantAuditTrace.ENGINE_CLAUDE, claudeRoute.model(), claudeRoute.effort());
			} else if (toTranslate == null) {
				checkLocalCircuit(screenKey);
			}

			Route firstRoute = claudeRoute != null ? claudeRoute : localRoute;
			int promptTokenWarn = firstRoute.promptTokenWarn();

			// Giữ 1 suất đồng thời cho cả câu hỏi (context + mọi lần gọi LLM); đầy thì xếp hàng chờ (LlmConcurrencyLimiter).
			// Claude có suất riêng, chỉ lấy suất LLM nội bộ khi phải chạy lại bằng LLM nội bộ
			LlmConcurrencyLimiter limiter = claudeRoute != null ? claudeProvider.concurrencyLimiter() : concurrencyLimiter;
			Supplier<String> llmAnswer = () -> limiter.run(() -> {

				// Có sẵn template để trả thay: LLM đang lỗi -> báo lỗi tại đây để dùng template
				if (claudeRoute == null && toTranslate != null) {
					checkLocalCircuit(screenKey);
				}

				// Hạn chót cho cả câu hỏi (context + tool + mọi lần gọi LLM)
				long deadlineNanos = System.nanoTime() + MAX_TOTAL_DURATION.toNanos();

				long stepStart = System.nanoTime();
				String context = screenRegistry.buildContext(screenKey, params, lang, matchQuestion);
				trace.contextMs(logStep("context", stepStart));

				List<AssistantTool> tools = screenRegistry.tools(screenKey);

				List<YearMonth> builtMonths = new ArrayList<>();
				List<YearMonth> noDataMonths = new ArrayList<>();
				if (plan != null && !plan.extra().isEmpty()) {
					stepStart = System.nanoTime();
					context = appendAskedMonths(module, screenKey, context, plan, lang, builtMonths, noDataMonths);
					trace.askedMonthsMs(logStep("askedMonths", stepStart));
				}
				extraMonths[0] = builtMonths.size();

				ToolMonthScope monthScope = new ToolMonthScope(
						plan == null ? null : plan.viewed(),
						params,
						builtMonths,
						module != null ? module::paramsForMonth : (p, m) -> p
				);

				// Pre-fetch tool theo PrefetchRule (theo tháng được hỏi): kết quả nối vào cuối context, tool vào sources;
				// quy tắc khớp mà không ra kết quả -> fallbackHint vào cuối câu hỏi
				List<String> questionHints = new ArrayList<>();
				PrefetchStats prefetchStats = new PrefetchStats();
				stepStart = System.nanoTime();
				Prefetched prefetched = prefetch(module, screenKey, matchQuestion, context, tools, prefetchMonths(plan, builtMonths),
						monthScope, lang, firstRoute.toolResultMaxChars(), sources, questionHints, prefetchStats, trace);
				trace.prefetchMs(logStep("prefetch", stepStart));

				String annotated = annotateQuestion(question, plan, builtMonths, noDataMonths, lang);

				// Trả lời theo tháng khác tháng đang xem (không nhắc tháng đang xem) -> answeredMonth
				// (khoảng nhiều tháng: không gán – câu trả lời không thuộc 1 tháng)
				if (plan != null && plan.range() == null && !builtMonths.isEmpty() && !plan.viewedMentioned()) {
					answeredMonth[0] = builtMonths.get(0).toString();
				}

				// Hướng dẫn trả lời của màn hình (đã tính ở trên): khối kết luận trước "Câu hỏi:";
				// pre-fetch đã đủ -> tool_choice none
				String conclusion = toTranslate != null ? PromptBuilder.precomputedAnswer(toTranslate)
						: guide != null && guide.hasConclusion() ? guide.conclusion() : null;
				// Template cần dịch có thể khớp nhầm -> vẫn cho gọi tool
				boolean toolsDisabled = toTranslate == null
						&& guide != null && guide.toolsSufficient() && prefetchStats.allSucceeded();
				String toolChoice = toolsDisabled ? LlmClient.TOOL_CHOICE_NONE : LlmClient.TOOL_CHOICE_AUTO;

				trace.answerGuide(guide != null ? guide.intent() : null, conclusion != null, toolChoice);

				List<ChatMessage> messages =
						promptBuilder.build(screenKey, prefetched.context(), history, annotated, replyLang, questionHints, conclusion);

				// Kích thước prompt (audit + WARN khi gần Context Length)
				int promptChars = promptChars(messages);
				int estimatedTokens = estimateTokens(promptChars, firstRoute.charsPerToken());
				trace.prompt(promptChars, estimatedTokens, conclusion);

				if (estimatedTokens > promptTokenWarn) {
					log.warn("Assistant: prompt too large (estimated) rid={} screenKey={} intent={} promptChars={} estimatedTokens={} warnAt={}",
							RequestTiming.rid(), screenKey, trace.answerIntent(), promptChars, estimatedTokens,
							promptTokenWarn);
				}

				String raw = null;

				if (claudeRoute != null) {

					Set<AssistantSource> sourcesBefore = new LinkedHashSet<>(sources);
					long claudeDeadline = Math.min(deadlineNanos, System.nanoTime() + claudeRoute.maxDuration().toNanos());

					try {
						raw = runConversation(claudeRoute, screenKey, messages, tools, toolChoice, params, monthScope, lang,
								llmCalls, promptTokens, claudeDeadline, sources, trace);

					} catch (LlmUnavailableException e) {
						// Lỗi API / audit, hết giờ, bị từ chối, trả rỗng -> làm lại từ prompt gốc bằng LLM nội bộ
						log.warn("Assistant: Claude failed, fallback to local LLM rid={} screenKey={} error={}",
								RequestTiming.rid(), screenKey, e.getClass().getSimpleName());
						sources.clear();
						sources.addAll(sourcesBefore);
						checkLocalCircuit(screenKey);
						trace.fallbackToLocal(localRoute.model(), localRoute.effort());
					}
				}

				if (raw == null && claudeRoute == null) {
					raw = runConversation(localRoute, screenKey, messages, tools, toolChoice, params, monthScope, lang,
							llmCalls, promptTokens, deadlineNanos, sources, trace);

				} else if (raw == null) {
					// Kết quả pre-fetch cắt theo giới hạn của tool: bản gửi Claude có thể vượt Context Length của LLM nội bộ
					List<ChatMessage> localMessages = promptBuilder.build(screenKey, prefetched.localContext(), history,
							annotated, replyLang, questionHints, conclusion);
					raw = concurrencyLimiter.run(() -> runConversation(localRoute, screenKey, localMessages, tools, toolChoice,
							params, monthScope, lang, llmCalls, promptTokens, deadlineNanos, sources, trace));
				}

				// Câu trả lời chép nguyên văn system prompt -> thay bằng câu từ chối
				if (PromptGuard.leaksSystemPrompt(raw, systemPrompt(messages))) {
					log.warn("Assistant: system prompt leak blocked rid={} screenKey={}", RequestTiming.rid(), screenKey);
					return PromptGuard.refusal(replyLang);
				}

				// Chốt chặn cuối: thay mã nội bộ còn sót; vi: dấu phẩy thập phân -> dấu chấm
				return answerPostProcessor.process(raw, screenKey, lang);
			});

			String answer;
			try {
				answer = llmAnswer.get();
			} catch (LlmUnavailableException | LlmBusyException e) {
				if (toTranslate == null) {
					throw e;
				}
				log.warn("Assistant: translation failed, return template rid={} screenKey={} error={}",
						RequestTiming.rid(), screenKey, e.getClass().getSimpleName());
				answer = UNTRANSLATED_NOTE_JA + answerPostProcessor.process(toTranslate, screenKey, lang);
			}

			// Câu từ chối do lộ system prompt: không kèm chart / thẻ
			boolean refused = PromptGuard.refusal(replyLang).equals(answer);
			List<AssistantChart> charts = refused ? List.of() : charts(module, screenKey, guide, matchQuestion, plan, params, lang);
			AssistantCard card = refused ? null : card(module, screenKey, guide, matchQuestion, plan, params, lang);
			ok = true;

			return new AssistantChatResponse(answer, List.copyOf(sources), answeredMonth[0], List.of(), charts, card);

		} finally {
			log.info(
					"Assistant chat: rid={} screenKey={} ok={} answerSource={} llmCalls={} extraMonths={} promptTokens={} durationMs={}",
					RequestTiming.rid(),
					screenKey,
					ok,
					answerSource,
					llmCalls[0],
					extraMonths[0],
					promptTokens[0] != null ? promptTokens[0] : "?",
					elapsedMs(start)
			);
		}
	}


	// =========================================================
	// CHỌN LLM
	// =========================================================

	// LLM dùng cho 1 câu hỏi và các giới hạn riêng của nó. maxDuration: tổng thời gian cho cả vòng tool calling.
	// toolResultMaxChars: mỗi kết quả tool được dài ít nhất bấy nhiêu ký tự; 0 = theo AssistantTool.maxResultLength
	// retryEmpty: trả content rỗng (không phải từ chối / hết max_tokens) thì hỏi lại 1 lần trước khi báo lỗi
	private record Route(
			LlmClient client,
			LlmCircuitBreaker breaker,
			String model,
			String effort,
			int promptTokenWarn,
			double charsPerToken,
			int toolResultMaxChars,
			Duration maxDuration,
			boolean retryEmpty
	) {
	}

	// engine của request: trống / "auto" -> false; "local" -> true
	private static boolean isLocalOnly(String engine) {
		if (engine == null || engine.isBlank() || "auto".equals(engine.trim())) {
			return false;
		}
		if (AssistantAuditTrace.ENGINE_LOCAL.equals(engine.trim())) {
			return true;
		}
		throw new IllegalArgumentException("engine must be auto or local.");
	}

	// null = không dùng Claude cho câu hỏi này (tắt, màn hình / người dùng không được phép, hết ngân sách, đang lỗi)
	private Route claudeRoute(String verifiedUserId, String screenKey, AnswerGuide guide) {

		AssistantProperties.Claude config = assistantProperties.getClaude();

		return claudeProvider.open(verifiedUserId, screenKey, guide != null ? guide.intent() : null)
				.map(client -> new Route(client, claudeProvider.circuitBreaker(), config.getModel(), config.getEffort(),
						config.getPromptTokenWarn(), config.getCharsPerToken(), config.getToolResultMaxChars(),
						Duration.ofSeconds(Math.max(1, config.getConversationTimeoutSeconds())), true))
				.orElse(null);
	}

	// LLM nội bộ vừa lỗi liên tiếp (treo / mất kết nối): báo lỗi ngay thay vì chờ ~170 s (LlmCircuitBreaker)
	private void checkLocalCircuit(String screenKey) {
		if (!circuitBreaker.allow()) {
			log.warn("Assistant: LLM circuit open, fail fast screenKey={}", screenKey);
			throw new LlmUnavailableException("LLM circuit open");
		}
	}


	// =========================================================
	// TOOL CALLING LOOP
	//
	// Gửi messages + tools. Có tool_calls -> chạy tool, thêm message "tool", gọi lại.
	// Tối đa MAX_TOOL_ROUNDS vòng chạy tool; quá thì lấy content của lần gọi cuối,
	// rỗng thì LLM_EMPTY (hoặc LLM_TRUNCATED nếu finish_reason=length).
	// Tổng thời gian tối đa MAX_TOTAL_DURATION: mỗi lần gọi LLM dùng timeout = thời gian còn lại;
	// hết giờ -> LlmUnavailableException (503 LLM_ERROR).
	// =========================================================

	private String runConversation(
			Route route,
			String screenKey,
			List<ChatMessage> initialMessages,
			List<AssistantTool> tools,
			String toolChoice,
			Map<String, String> screenParams,
			ToolMonthScope monthScope,
			String lang,
			int[] llmCalls,
			Integer[] promptTokens,
			long deadlineNanos,
			Set<AssistantSource> sources,
			AssistantAuditTrace trace
	) {

		List<ChatMessage> messages = new ArrayList<>(initialMessages);
		Map<String, AssistantTool> toolsByName = new HashMap<>();
		tools.forEach(tool -> toolsByName.put(tool.name(), tool));

		boolean toolsDisabled = LlmClient.TOOL_CHOICE_NONE.equals(toolChoice);
		// tool_choice none mà server vẫn trả tool_calls, content rỗng -> gọi lại 1 lần không gửi tools
		boolean retriedWithoutTools = false;
		List<AssistantTool> callTools = tools;

		int toolRounds = 0;
		// Content là token điều khiển (vd "commentary to=functions?"): gọi lại 1 lần không gửi tools
		boolean forceNoTools = false;
		// Content rỗng: đã hỏi lại (route.retryEmpty)
		boolean retriedEmpty = false;

		while (true) {

			Duration remaining = Duration.ofNanos(deadlineNanos - System.nanoTime());

			if (remaining.compareTo(MIN_CALL_DURATION) < 0) {
				log.warn(
						"Assistant: total time limit reached rid={} screenKey={} llmCalls={} toolRounds={}",
						RequestTiming.rid(),
						screenKey,
						llmCalls[0],
						toolRounds
				);
				throw new LlmUnavailableException("Assistant total time limit exceeded");
			}

			long callStart = System.nanoTime();
			LlmResponse response;

			// Đã chạy đủ MAX_TOOL_ROUNDS vòng: lần gọi này không gửi tools -> model phải trả lời bằng dữ liệu đã có
			// (audit 2026-11-10: lần gọi thứ 4 vẫn trả tool_calls, content rỗng -> LLM_EMPTY)
			boolean lastCall = forceNoTools || (!toolsDisabled && toolRounds >= MAX_TOOL_ROUNDS);

			try {
				response = lastCall
						? route.client().chat(messages, List.of(), remaining, LlmClient.TOOL_CHOICE_NONE)
						: route.client().chat(messages, callTools, remaining, toolChoice);
			} catch (RuntimeException e) {
				trace.llmCall(elapsedMs(callStart), null, null, "error");
				if (e instanceof LlmUnavailableException) {
					route.breaker().recordFailure();
				}
				throw e;
			}

			route.breaker().recordSuccess();
			trace.llmCall(elapsedMs(callStart), response.promptTokens(), response.completionTokens(),
					response.finishReason());
			llmCalls[0]++;

			// promptTokens của lần gọi đầu (prompt gốc)
			if (llmCalls[0] == 1) {
				promptTokens[0] = response.promptTokens();
			}

			// Số token thực tế (mọi lần gọi, gồm kết quả tool đã nối) gần Context Length -> WARN
			Integer actualPrompt = response.promptTokens();
			if (actualPrompt != null && actualPrompt > route.promptTokenWarn()) {
				log.warn("Assistant: prompt too large rid={} screenKey={} intent={} call={} promptTokens={} warnAt={}",
						RequestTiming.rid(), screenKey, trace.answerIntent(), llmCalls[0], actualPrompt,
						route.promptTokenWarn());
			}

			if (!response.hasToolCalls() && PromptGuard.isControlText(response.content())) {
				log.warn("Assistant: control text in answer rid={} screenKey={} retried={}",
						RequestTiming.rid(), screenKey, forceNoTools);
				if (!forceNoTools) {
					forceNoTools = true;
					trace.retriedWithoutTools();
					continue;
				}
				throw new LlmEmptyException(response.finishReason());
			}

			// Model kết thúc bình thường nhưng không viết gì (test 2026-12-23: 170 token, content rỗng): gửi lại y nguyên dễ
			// rỗng tiếp -> thêm 1 câu yêu cầu viết câu trả lời, đúng 1 lần. Vẫn rỗng -> answerOrThrow
			if (route.retryEmpty() && !retriedEmpty && isEmptyStop(response)) {
				log.warn("Assistant: empty answer, ask again rid={} screenKey={}", RequestTiming.rid(), screenKey);
				retriedEmpty = true;
				messages.add(ChatMessage.user(PromptBuilder.LANG_EN.equals(lang) ? EMPTY_RETRY_EN : EMPTY_RETRY_VI));
				continue;
			}

			// Đã cấm gọi tool (pre-fetch đủ): không chạy tool_calls dù server trả về
			if (toolsDisabled && response.hasToolCalls()) {

				log.warn("Assistant: tool_calls ignored (tool_choice=none) rid={} screenKey={} count={}",
						RequestTiming.rid(), screenKey, response.toolCalls().size());

				if ((response.content() == null || response.content().isBlank()) && !retriedWithoutTools) {
					retriedWithoutTools = true;
					callTools = List.of();
					trace.retriedWithoutTools();
					continue;
				}

				return answerOrThrow(response);
			}

			if (!response.hasToolCalls() || toolRounds >= MAX_TOOL_ROUNDS) {
				if (response.hasToolCalls()) {
					log.warn("Assistant: tool round limit reached rid={} screenKey={} rounds={}",
							RequestTiming.rid(), screenKey, toolRounds);
				}
				return answerOrThrow(response);
			}

			toolRounds++;
			messages.add(ChatMessage.assistantToolCalls(response.content(), response.toolCalls()));

			// Ngân sách ký tự cho mỗi kết quả tool của vòng này, để lần gọi sau không vượt promptTokenWarn
			// (audit 2026-11-17: 75/319 lần gọi vượt Context Length 16384 do kết quả tool nối dồn qua các vòng)
			int budgetChars = toolResultBudgetChars(route.promptTokenWarn(), actualPrompt, response.toolCalls().size(),
					route.charsPerToken());
			int cut = 0;

			for (ToolCall call : response.toolCalls()) {
				String result = runTool(toolsByName.get(call.name()), call, screenParams, monthScope, lang, toolRounds,
						route.toolResultMaxChars(), sources, trace);
				String fitted = budgetChars > 0 ? truncateToolResult(result, budgetChars) : result;
				if (fitted.length() < result.length()) {
					cut++;
				}
				messages.add(ChatMessage.toolResult(call.id(), fitted));
			}

			if (cut > 0) {
				log.warn("Assistant: tool results cut to prompt budget rid={} screenKey={} round={} cut={} budgetChars={}",
						RequestTiming.rid(), screenKey, toolRounds, cut, budgetChars);
			}
		}
	}

	// =========================================================
	// PRE-FETCH (PrefetchRule)
	//
	// Mỗi quy tắc khớp: chạy các ToolCall qua runTool (round = 0 trong log; thành công -> vào sources).
	// Kết quả thành công gom theo tên tool, nối vào cuối context:
	//   "[Kết quả <tool> đã tra sẵn]\n<kết quả 1>\n\n<kết quả 2>…"
	// Tool không thuộc màn hình / lỗi -> bỏ qua (model vẫn tự gọi được như bình thường).
	// months: tháng chạy pre-fetch (null = tháng đang xem); mỗi tháng chạy đủ calls() của quy tắc
	//   với params của tháng đó (ToolMonthScope.paramsFor).
	// hintsOut: quy tắc khớp nhưng không có tool nào của quy tắc ra kết quả -> rule.fallbackHint(lang)
	//   (tool đã ra kết quả nhờ quy tắc khác cũng tính là có kết quả).
	// toolResultMaxChars: như Route.toolResultMaxChars của LLM sẽ gọi.
	// =========================================================

	private static final int PREFETCH_ROUND = 0;

	// Số lần chạy tool pre-fetch ra kết quả / lỗi (tool không thuộc màn hình, error=…, rỗng)
	static final class PrefetchStats {
		int succeeded;
		int failed;

		boolean allSucceeded() {
			return succeeded > 0 && failed == 0;
		}
	}

	// context: cho LLM sẽ gọi; localContext: cùng dữ liệu, mỗi kết quả cắt theo AssistantTool.maxResultLength (LLM nội bộ)
	private record Prefetched(String context, String localContext) {
	}

	private Prefetched prefetch(
			ScreenModule module,
			String screenKey,
			String question,
			String context,
			List<AssistantTool> tools,
			List<YearMonth> months,
			ToolMonthScope monthScope,
			String lang,
			int toolResultMaxChars,
			Set<AssistantSource> sources,
			List<String> hintsOut,
			PrefetchStats statsOut,
			AssistantAuditTrace trace
	) {

		List<PrefetchRule> rules = module != null ? module.prefetchRules() : List.of();

		if (rules == null || rules.isEmpty()) {
			return new Prefetched(context, context);
		}

		Map<String, AssistantTool> toolsByName = new HashMap<>();
		tools.forEach(tool -> toolsByName.put(tool.name(), tool));

		// tên tool -> các kết quả thành công (giữ thứ tự)
		Map<String, List<String>> results = new LinkedHashMap<>();
		Map<String, List<String>> localResults = new LinkedHashMap<>();
		// quy tắc khớp -> tên tool của quy tắc
		Map<PrefetchRule, Set<String>> matched = new LinkedHashMap<>();

		for (PrefetchRule rule : rules) {

			if (!rule.matches(question, screenKey, monthScope.paramsFor(null))) {
				continue;
			}

			Set<String> ruleTools = matched.computeIfAbsent(rule, r -> new LinkedHashSet<>());

			for (YearMonth month : months) {

				Map<String, String> params = monthScope.paramsFor(month);

				for (ToolCall call : rule.calls(question, params)) {

					ruleTools.add(call.name());
					AssistantTool tool = toolsByName.get(call.name());

					if (tool == null) {
						statsOut.failed++;
						continue;
					}

					String result = runTool(tool, call, params, monthScope, lang, PREFETCH_ROUND, toolResultMaxChars,
							sources, trace);

					if (result != null && !result.isBlank() && !result.startsWith("error=")) {
						results.computeIfAbsent(call.name(), k -> new ArrayList<>()).add(result);
						localResults.computeIfAbsent(call.name(), k -> new ArrayList<>())
								.add(truncateToolResult(result, tool.maxResultLength(parseArguments(call.arguments()))));
						statsOut.succeeded++;
					} else {
						statsOut.failed++;
					}
				}
			}
		}

		for (Map.Entry<PrefetchRule, Set<String>> entry : matched.entrySet()) {
			boolean anyResult = entry.getValue().stream().anyMatch(results::containsKey);
			String hint = anyResult ? null : entry.getKey().fallbackHint(lang);
			if (hint != null && !hint.isBlank()) {
				hintsOut.add(hint);
			}
		}

		return new Prefetched(appendPrefetched(context, results), appendPrefetched(context, localResults));
	}

	private static String appendPrefetched(String context, Map<String, List<String>> results) {

		if (results.isEmpty()) {
			return context;
		}

		StringBuilder sb = new StringBuilder(context == null ? "" : context.trim());

		for (Map.Entry<String, List<String>> entry : results.entrySet()) {
			sb.append("\n\n[Kết quả ").append(entry.getKey()).append(" đã tra sẵn]\n")
					.append(String.join("\n\n", entry.getValue()));
		}

		return sb.toString();
	}

	// =========================================================
	// HƯỚNG DẪN TRẢ LỜI (ScreenModule.answerGuide)
	//
	// Đúng 1 tháng khác dựng được -> ScreenModule.answerGuideForOtherMonth (template tháng đó, không có -> null);
	// ≥ 2 tháng khác, hoặc nhắc tháng khác không dựng được (mismatch) -> null, vì kết luận màn hình tính theo
	// tháng đang xem. Lỗi -> null (log WARN tên lỗi, không log nội dung).
	// =========================================================

	// Các câu người dùng đã hỏi trước trong hội thoại (cũ -> mới), cùng dạng với câu dùng để nhận diện
	private List<String> previousQuestions(List<ChatMessage> history, String screenKey, boolean japanese) {
		return history.stream()
				.filter(m -> ChatMessage.USER.equals(m.role()))
				.map(m -> japanese ? japaneseNormalizer.normalize(m.content(), screenKey) : m.content())
				.toList();
	}

	private static AnswerGuide answerGuide(
			ScreenModule module,
			String screenKey,
			String question,
			List<String> previousQuestions,
			QuestionMonthDetector.MonthPlan plan,
			Map<String, String> params,
			String lang
	) {

		if (module == null) {
			return null;
		}

		// Khoảng nhiều tháng ("trong 3 tháng", "quý này"…): chỉ template của màn hình tính theo cả khoảng; không có ->
		// LLM với context các tháng trong khoảng (trước: câu hỏi khoảng rơi vào template / kết luận 1 tháng đang xem)
		if (plan != null && plan.range() != null) {
			try {
				AnswerGuide ranged = module.answerGuideForRange(question, params, plan.range(), lang);
				return ranged != null && ranged.hasDirectAnswer() ? ranged : null;
			} catch (RuntimeException e) {
				log.warn("Assistant: cannot build range answer guide screenKey={} error={}",
						screenKey, e.getClass().getSimpleName());
				return null;
			}
		}

		// Xét tháng khác TRƯỚC mismatch: câu chỉ nhắc 1 tháng khác (vd "Tháng 9 có gì bất thường?") luôn mismatch,
		// kiểm tra mismatch trước làm nhánh template tháng khác không bao giờ chạy (test 2026-11-10 ext-17 / ext-68).
		if (plan != null && !plan.extra().isEmpty()) {
			// Đúng 1 tháng khác: màn hình có thể trả template cho tháng đó; còn lại -> LLM với context tháng được hỏi
			if (plan.extra().size() != 1) {
				return null;
			}
			try {
				AnswerGuide other = module.answerGuideForOtherMonth(question, params, lang);
				return other != null && other.hasDirectAnswer() ? other : null;
			} catch (RuntimeException e) {
				log.warn("Assistant: cannot build other-month answer guide screenKey={} error={}",
						screenKey, e.getClass().getSimpleName());
				return null;
			}
		}

		// Nhắc tháng khác nhưng không dựng được (ngoài phạm vi / tương lai): kết luận tháng đang xem không áp dụng
		if (plan != null && plan.mismatch()) {
			return null;
		}

		try {
			return module.answerGuide(question, previousQuestions, params, lang);
		} catch (RuntimeException e) {
			log.warn("Assistant: cannot build answer guide screenKey={} error={}",
					screenKey, e.getClass().getSimpleName());
			return null;
		}
	}

	// =========================================================
	// BIỂU ĐỒ (ScreenModule.answerCharts)
	//
	// Chỉ khi câu trả lời theo tháng đang xem: không khoảng nhiều tháng, không nhắc tháng khác (kể cả không dựng được).
	// Không có intent -> không vẽ. Lỗi -> rỗng (log WARN tên lỗi), câu trả lời vẫn trả bình thường.
	// =========================================================
	private static List<AssistantChart> charts(
			ScreenModule module,
			String screenKey,
			AnswerGuide guide,
			String question,
			QuestionMonthDetector.MonthPlan plan,
			Map<String, String> params,
			String lang
	) {

		if (!visualsAllowed(module, guide, plan)) {
			return List.of();
		}

		try {
			List<AssistantChart> charts = module.answerCharts(guide.intent(), question, params, lang);
			return charts == null ? List.of() : charts;
		} catch (RuntimeException e) {
			log.warn("Assistant: cannot build answer charts screenKey={} error={}",
					screenKey, e.getClass().getSimpleName());
			return List.of();
		}
	}

	// Thẻ tóm tắt (ScreenModule.answerCard) – cùng điều kiện với chart; lỗi -> null
	private static AssistantCard card(
			ScreenModule module,
			String screenKey,
			AnswerGuide guide,
			String question,
			QuestionMonthDetector.MonthPlan plan,
			Map<String, String> params,
			String lang
	) {

		// FE gập phần chữ dưới thẻ: câu LLM trả lời (code không chắc người dùng hỏi gì) không kèm thẻ, để chữ hiện ngay
		if (!visualsAllowed(module, guide, plan) || !guide.hasDirectAnswer()) {
			return null;
		}

		try {
			return module.answerCard(guide.intent(), question, params, lang);
		} catch (RuntimeException e) {
			log.warn("Assistant: cannot build answer card screenKey={} error={}",
					screenKey, e.getClass().getSimpleName());
			return null;
		}
	}

	// Chart / thẻ chỉ khi có intent và câu trả lời theo tháng đang xem (không khoảng / tháng khác)
	private static boolean visualsAllowed(ScreenModule module, AnswerGuide guide, QuestionMonthDetector.MonthPlan plan) {
		return module != null && guide != null && guide.intent() != null && !guide.intent().isBlank()
				&& (plan == null || (plan.range() == null && plan.extra().isEmpty() && !plan.mismatch()));
	}

	// Gợi ý tiếp theo của câu trả lời template (kind = dynamic: theo dữ liệu màn hình)
	private static List<AssistantSuggestion> suggestions(AnswerGuide guide) {
		return guide.suggestions().stream()
				.filter(s -> s != null && !s.isBlank())
				.map(s -> new AssistantSuggestion(s, AssistantSuggestion.DYNAMIC))
				.toList();
	}

	// Tháng chạy pre-fetch: có dựng context tháng được hỏi -> các tháng đó
	//   (+ tháng đang xem nếu câu hỏi cũng nhắc tới, vd so sánh); không -> chỉ tháng đang xem (null)
	private static List<YearMonth> prefetchMonths(QuestionMonthDetector.MonthPlan plan, List<YearMonth> builtMonths) {

		if (plan == null || builtMonths.isEmpty()) {
			return Collections.singletonList(null);
		}

		List<YearMonth> months = new ArrayList<>();
		if (plan.viewedMentioned()) {
			months.add(plan.viewed());
		}
		months.addAll(builtMonths);

		return months;
	}

	// =========================================================
	// THÁNG ĐƯỢC HỎI (màn hình có supportsMonthQuestions)
	//
	// Mỗi tháng trong plan.extra(): dựng context RÚT GỌN (ScreenModule.buildCompactContext),
	// nối sau context chính:
	//   "[Dữ liệu tháng YYYY-MM (được hỏi trong câu hỏi)]\n<context rút gọn>"
	// Module trả null / rỗng (tháng chưa có dữ liệu) -> không thêm khối, đưa vào noDataOut.
	// Lỗi dựng context 1 tháng -> bỏ tháng đó (log WARN, không log nội dung).
	// builtOut: các tháng dựng thành công.
	// =========================================================

	private String appendAskedMonths(
			ScreenModule module,
			String screenKey,
			String context,
			QuestionMonthDetector.MonthPlan plan,
			String lang,
			List<YearMonth> builtOut,
			List<YearMonth> noDataOut
	) {

		if (plan == null || plan.extra().isEmpty() || module == null || !module.supportsMonthQuestions()) {
			return context;
		}

		StringBuilder sb = new StringBuilder(context == null ? "" : context.trim());

		for (YearMonth month : plan.extra()) {
			try {
				String monthContext = module.buildCompactContext(month, lang);

				if (monthContext == null || monthContext.isBlank()) {
					noDataOut.add(month);
					continue;
				}

				sb.append("\n\n[Dữ liệu tháng ").append(month).append(" (được hỏi trong câu hỏi)]\n")
						.append(monthContext.trim());
				builtOut.add(month);
			} catch (RuntimeException e) {
				log.warn("Assistant: cannot build asked-month context screenKey={} error={}",
						screenKey, e.getClass().getSimpleName());
			}
		}

		return sb.toString();
	}

	// Câu hỏi + lưu ý tháng:
	//   đã dựng context tháng được hỏi -> "trả lời theo dữ liệu tháng … đã gửi kèm; câu đầu ghi rõ…"
	//   tháng được hỏi chưa có dữ liệu  -> "tháng … chưa có dữ liệu trên hệ thống; nói rõ điều này."
	//   chỉ nhắc tháng khác, không dựng được và không thuộc 2 trường hợp trên
	//     (ngoài phạm vi / màn khác / lỗi) -> nhắc đổi tháng trên màn hình
	private static String annotateQuestion(
			String question,
			QuestionMonthDetector.MonthPlan plan,
			List<YearMonth> builtMonths,
			List<YearMonth> noDataMonths,
			String lang
	) {

		if (plan == null) {
			return question;
		}

		StringBuilder sb = new StringBuilder(question);

		// Khoảng nhiều tháng: 1 lưu ý gộp (tháng nào có dữ liệu gửi kèm, trả lời theo từng tháng)
		if (plan.range() != null) {
			sb.append('\n').append(QuestionMonthDetector.rangeNote(plan.range(), plan.viewed(), builtMonths, noDataMonths, lang));
			for (YearMonth month : noDataMonths) {
				sb.append('\n').append(QuestionMonthDetector.noDataNote(month, lang));
			}
			return sb.toString();
		}

		if (!builtMonths.isEmpty()) {
			sb.append('\n')
					.append(QuestionMonthDetector.answerMonthNote(builtMonths, plan.viewed(), plan.viewedMentioned(), lang));
		}

		for (YearMonth month : noDataMonths) {
			sb.append('\n').append(QuestionMonthDetector.noDataNote(month, lang));
		}

		if (builtMonths.isEmpty() && noDataMonths.isEmpty() && plan.mismatch()) {
			sb.append('\n').append(QuestionMonthDetector.note(plan.mentioned().get(0), plan.viewed(), lang));
		}

		return sb.toString();
	}

	private String runTool(
			AssistantTool tool,
			ToolCall call,
			Map<String, String> screenParams,
			ToolMonthScope monthScope,
			String lang,
			int round,
			int toolResultMaxChars,
			Set<AssistantSource> sources,
			AssistantAuditTrace trace
	) {

		long start = System.nanoTime();
		String outcome = "ok";
		// Kết quả trả về (audit: chỉ ghi cho pre-fetch)
		String output = null;

		try {
			if (tool == null) {
				outcome = "unknown";
				return output = "error=unknown_tool|tool=" + call.name();
			}

			Map<String, Object> args = parseArguments(call.arguments());
			// Tham số month (tùy chọn): tháng đang xem hoặc tháng đã dựng context; khác -> invalid_argument
			Map<String, String> effectiveParams = monthScope.resolve(args, screenParams);
			String result = tool.execute(args, effectiveParams, lang);

			sources.add(new AssistantSource(
					call.name(),
					stringArg(args, "div"),
					stringArg(args, "cost"),
					monthScope.monthOf(effectiveParams)
			));

			// Chỉ profile dev: log toàn bộ kết quả tool (chưa cắt) ở DEBUG
			if (log.isDebugEnabled() && isDevProfile()) {
				log.debug("Assistant tool result: name={} round={}\n{}", call.name(), round, result);
			}

			return output = truncateToolResult(result, Math.max(toolResultMaxChars, tool.maxResultLength(args)));

		} catch (IllegalArgumentException e) {
			outcome = "invalid_argument";
			// Message của tool dạng key=value (vd "arg=<tên>|allowed=<giá trị hợp lệ>")
			return output = "error=invalid_argument" + (e.getMessage() != null ? "|" + e.getMessage() : "");

		} catch (RuntimeException e) {
			outcome = "error " + e.getClass().getSimpleName();
			log.warn("Assistant: tool failed tool={}", call.name(), e);
			return output = "error=tool_failed";

		} finally {
			trace.tool(call.name(), round, elapsedMs(start), outcome, output);

			// Chỉ log tên tool, vòng, kết quả, thời gian; không log tham số / nội dung
			log.info(
					"Assistant tool: rid={} name={} round={} outcome={} durationMs={}",
					RequestTiming.rid(),
					call.name(),
					round,
					outcome,
					elapsedMs(start)
			);
		}
	}

	private Map<String, Object> parseArguments(String json) {

		if (json == null || json.isBlank()) {
			return Map.of();
		}

		try {
			Map<String, Object> args =
					objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {
					});

			return args != null ? args : Map.of();

		} catch (JsonProcessingException e) {
			throw new IllegalArgumentException("arg=arguments|expected=json_object");
		}
	}

	// div / cost chuẩn hóa chữ hoa cho sources (giữ field của API response; tool đã validate)
	private static String stringArg(Map<String, Object> args, String key) {

		Object value = args.get(key);

		return value == null || value.toString().isBlank()
				? null
				: value.toString().trim().toUpperCase(Locale.ROOT);
	}

	private boolean isDevProfile() {
		return environment.acceptsProfiles(Profiles.of(DEV_PROFILE));
	}

	// Chỗ dành cho phần model sinh thêm vào prompt lần sau (message tool_calls) – ước lượng
	private static final int TOOL_CALL_MESSAGE_TOKENS = 300;
	// Mỗi kết quả tool giữ ít nhất bấy nhiêu ký tự (dòng tóm tắt / kết luận đầu kết quả), kể cả khi đã hết ngân sách
	static final int MIN_TOOL_RESULT_CHARS = 800;

	// Số ký tự tối đa cho mỗi kết quả tool của vòng hiện tại: (promptTokenWarn − promptTokens lần gọi vừa rồi
	// − phần tool_calls) × charsPerToken, chia đều cho các tool; không nhỏ hơn MIN_TOOL_RESULT_CHARS.
	// Server không trả promptTokens -> -1 (chỉ giới hạn theo tool, như cũ).
	static int toolResultBudgetChars(int promptTokenWarn, Integer promptTokens, int toolCount, double charsPerToken) {

		if (promptTokens == null || toolCount <= 0) {
			return -1;
		}

		int freeTokens = promptTokenWarn - promptTokens - TOOL_CALL_MESSAGE_TOKENS;
		long chars = (long) Math.floor(
				Math.max(0, freeTokens) * charsPerToken / toolCount);

		return (int) Math.max(MIN_TOOL_RESULT_CHARS, Math.min(Integer.MAX_VALUE, chars));
	}

	// maxLength theo tool (AssistantTool.maxResultLength, mặc định 3000). Cắt ở cuối dòng gần nhất
	// (kết quả dạng "Nhãn=giá trị" theo dòng – không để dòng / số bị cắt dở) nếu dòng đó không quá ngắn.
	static String truncateToolResult(String result, int maxLength) {

		if (result == null) {
			return "";
		}

		int limit = maxLength > 0 ? maxLength : AssistantTool.DEFAULT_MAX_RESULT_LENGTH;

		if (result.length() <= limit) {
			return result;
		}

		int lineEnd = result.lastIndexOf('\n', limit);
		int end = lineEnd >= limit / 2 ? lineEnd : limit;

		return result.substring(0, end) + "\n(đã rút gọn)";
	}

	private static String systemPrompt(List<ChatMessage> messages) {
		return messages.stream()
				.filter(m -> "system".equals(m.role()))
				.map(ChatMessage::content)
				.findFirst()
				.orElse(null);
	}

	private static final String EMPTY_RETRY_VI = "Bạn chưa viết câu trả lời. Hãy viết ngay câu trả lời cho câu hỏi trên.";
	private static final String EMPTY_RETRY_EN =
			"You have not written an answer yet. Write the answer to the question above now, in the language already requested.";

	// "stop" = kết thúc bình thường; "length" (hết max_tokens) và "refusal" (từ chối) thì hỏi lại cũng không khác
	private static boolean isEmptyStop(LlmResponse response) {
		return !response.hasToolCalls() && "stop".equals(response.finishReason())
				&& (response.content() == null || response.content().isBlank());
	}

	private static String answerOrThrow(LlmResponse response) {

		if (response.content() != null && !response.content().isBlank()) {
			return response.content();
		}

		// length: reasoning / câu trả lời dùng hết max_tokens
		if ("length".equals(response.finishReason())) {
			throw new LlmTruncatedException();
		}

		throw new LlmEmptyException(response.finishReason());
	}

	private static long elapsedMs(long startNanos) {
		return (System.nanoTime() - startNanos) / 1_000_000;
	}

	// Tổng ký tự content mọi message (chưa gồm mô tả tool / token định dạng của template)
	static int promptChars(List<ChatMessage> messages) {
		int total = 0;
		for (ChatMessage m : messages) {
			total += m.content() != null ? m.content().length() : 0;
		}
		return total;
	}

	// Ước tính token = ký tự / chars-per-token của LLM sẽ gọi (≤ 0 -> 3.0)
	private static int estimateTokens(int chars, double charsPerToken) {
		return (int) Math.ceil(chars / (charsPerToken > 0 ? charsPerToken : 3.0));
	}

	// 1 dòng INFO mỗi bước dựng prompt (không log nội dung); trả về số ms (dùng cho audit)
	private static long logStep(String step, long startNanos) {
		long ms = elapsedMs(startNanos);
		log.info("Assistant step: rid={} step={} durationMs={}", RequestTiming.rid(), step, ms);
		return ms;
	}

	// Mức suy luận thực tế: assistant.llm.reasoning-effort nếu có, không thì theo dòng "Reasoning:" của prompt
	private String reasoningEffort(String question) {

		String configured = assistantProperties.getLlm().getReasoningEffort();

		if (configured != null && !configured.isBlank()) {
			return configured.trim();
		}

		return PromptBuilder.reasoningLine(question).replace("Reasoning:", "").trim();
	}

	private static String abbreviate(String text, int max) {
		return text == null || text.length() <= max ? text : text.substring(0, max) + "…";
	}


	// =========================================================
	// VALIDATE
	// =========================================================

	// Bỏ trống -> "vi"
	private static String validateLang(String lang) {

		if (lang == null || lang.isBlank()) {
			return PromptBuilder.LANG_VI;
		}

		String value = lang.trim().toLowerCase(Locale.ROOT);

		if (!PromptBuilder.LANG_VI.equals(value) && !PromptBuilder.LANG_EN.equals(value)
				&& !PromptBuilder.LANG_JA.equals(value)) {
			throw new IllegalArgumentException("lang must be \"vi\", \"en\" or \"ja\".");
		}

		return value;
	}

	// Bỏ trống -> chỉ dùng quy tắc chung + core/common.md, không có context
	private static String validateScreenKey(String screenKey) {

		if (screenKey == null || screenKey.isBlank()) {
			return null;
		}

		String key = screenKey.trim();

		if (!SCREEN_KEY.matcher(key).matches()) {
			throw new IllegalArgumentException("screenKey is invalid.");
		}

		return key;
	}

	private static String validateQuestion(String question) {

		if (question == null || question.isBlank()) {
			throw new IllegalArgumentException("question is required.");
		}

		String q = question.trim();

		if (q.length() > MAX_QUESTION_LENGTH) {
			throw new IllegalArgumentException(
					"question must be at most " + MAX_QUESTION_LENGTH + " characters."
			);
		}

		return q;
	}

	private static Map<String, String> validateParams(Map<String, String> params) {

		if (params == null) {
			return Map.of();
		}

		if (params.size() > MAX_PARAMS) {
			throw new IllegalArgumentException("Too many params.");
		}

		for (Map.Entry<String, String> entry : params.entrySet()) {
			if (entry.getValue() != null && entry.getValue().length() > MAX_PARAM_VALUE_LENGTH) {
				throw new IllegalArgumentException("Param value is too long.");
			}
		}

		return params;
	}

	// Chỉ giữ user/assistant (không cho FE chèn "system"), bỏ rỗng, cắt dài, lấy 6 lượt cuối
	static List<ChatMessage> sanitizeHistory(List<ChatMessage> history) {

		if (history == null || history.isEmpty()) {
			return List.of();
		}

		List<ChatMessage> valid = history.stream()
				.filter(m -> m != null && m.content() != null && !m.content().isBlank())
				.filter(m -> ChatMessage.USER.equals(m.role()) || ChatMessage.ASSISTANT.equals(m.role()))
				.map(m -> new ChatMessage(m.role(), truncate(m.content().trim())))
				.toList();

		return valid.size() > MAX_HISTORY
				? valid.subList(valid.size() - MAX_HISTORY, valid.size())
				: valid;
	}

	private static String truncate(String text) {

		return text.length() > MAX_HISTORY_CONTENT_LENGTH
				? text.substring(0, MAX_HISTORY_CONTENT_LENGTH)
				: text;
	}
}
