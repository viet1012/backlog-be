package com.example.backlogbe.assistant.screens.costmonitoring;

import com.example.backlogbe.assistant.core.screen.AnswerGuide;
import com.example.backlogbe.assistant.screens.costmonitoring.ExplainVariancePrefetchRule.Plan;
import com.example.backlogbe.dto.costmonitoring.CostChartDto;
import com.example.backlogbe.dto.costmonitoring.CostChartForecastDto;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import static com.example.backlogbe.assistant.screens.costmonitoring.CmText.t;

// =========================================================
// HƯỚNG DẪN TRẢ LỜI COST MONITORING (ScreenModule.answerGuide)
//
// Lý do: gpt-oss-20b (Reasoning: low) bỏ qua kết quả pre-fetch nằm giữa context dài. Code tự kết luận, đặt sát câu hỏi.
//
// "Dự báo vượt" thống nhất với /chart và /suggestions (CostMonitoringAssessment.mainStatus):
//   CHÍNH  = PL Estimate (estMonthEnd; không PL thì Act + Fluct / N × (N − D))  -> estimate*
//   PHỤ    = tốc độ chi hiện tại (projected*), chỉ cho câu "cứ chi như vậy / giữ tốc độ" (Plan.atCurrentRate)
//   Khung 2 cách trái chiều (projectionsDisagree): thêm ghi chú "theo tốc độ chi hiện tại thì …".
//
// Loại câu hỏi (ExplainVariancePrefetchRule.plan):
//   OVERVIEW, FORECAST_ALL (không "cứ chi"): nhóm theo trạng thái chính, chỉ ghi nhóm CÓ khung:
//     (a) Dự báo vượt Fluct (WILL_EXCEED, chưa vượt thực tế), (a2) dự báo vượt FC nhưng trong Fluct,
//     (b) Đã vượt thực tế (OVER), (r) chỉ vượt theo tốc độ chi hiện tại (tham khảo) – khung trái chiều không thuộc (a)/(b)
//     mọi nhóm rỗng -> 1 dòng khẳng định.
//     Số khung "dự báo vượt" ở câu mở đầu = (a) + (b): CostMonitoringAssessment.overOrWillExceed.
//   FORECAST_ALL "cứ chi như vậy": nhóm theo projected (như trước), ghi rõ "theo tốc độ chi hiện tại".
//   RANKING: xếp hạng theo % Fluct dự báo chính + khung vượt nhiều nhất theo K$ + (b).
//     Hỏi vật tư / máy / cost center / Category -> vẫn cho gọi tool.
//   FORECAST_ONE: 1 dòng mỗi khung được hỏi (chính, hoặc tốc độ chi nếu "cứ chi như vậy"), cấm gọi thêm tool.
//   FRAME / không pre-fetch -> null.
// Tháng đã kết thúc: không có dự báo; (b) theo Kết quả tháng; xếp hạng theo Actual / Fluct.
// toolsSufficient = true: ChatOrchestrator chỉ cấm tool khi pre-fetch thực sự ra kết quả, không lỗi.
//
// CÂU TRẢ LỜI TEMPLATE (directAnswer, CostMonitoringAnswerTemplate – không gọi LLM): OVERVIEW, RANKING (không hỏi chi
// tiết), FORECAST_ALL, FORECAST_ONE (+ "_current_rate"), khi templateEligible: không hỏi nguyên nhân, vật tư / máy /
// cost center / Category, theo ngày, tháng trước, và (FORECAST_ONE) không hỏi kèm khung khác.
// Lý do: dù có khối KẾT LUẬN, gpt-oss-20b (low) vẫn trả lời "không có bất thường" khi có khung dự báo vượt.
// Khối KẾT LUẬN vẫn được tính (dùng khi assistant.template-answers.enabled = false hoặc câu hỏi không đủ điều kiện).
// =========================================================
@lombok.extern.slf4j.Slf4j
@Component
@RequiredArgsConstructor
public class CostMonitoringAnswerGuide {

	// Hỏi chi tiết (vật tư / máy / cost center / Category) -> cần get_top_items, không cấm tool, không template.
	// Không dấu, khớp trên câu đã bỏ dấu (CostMonitoringIntentClassifier.fold)
	private static final List<String> DETAIL_KEYWORDS = List.of(
			"vat tu", "cost center", "category", "may", "item", "machine", "material",
			"tool", "tools", "dung cu", "dao cu", "vat lieu", "phu tung"
	);

	// "Vì sao" cần giải thích sâu hơn kết luận tính sẵn (Ratio, so cùng kỳ, nhiều khung) -> vẫn qua LLM
	private static final List<String> WHY_LLM_KEYWORDS = List.of(
			"ratio", "fluct bi", "fluct duoc", "target bi", "target duoc", "cung ky", "thang truoc", "khung nao", "bo phan nao",
			"last month", "previous month"
	);

	// So sánh: chênh % Fluct dự báo dưới mức này (điểm %) -> "tương đương"
	private static final double COMPARE_EQUAL_POINTS = 1.0;

	private final CostMonitoringSnapshotLoader loader;
	private final CostMonitoringLookupAnswers lookupAnswers;
	private final CostMonitoringManagerAnswers managerAnswers;
	private final CostMonitoringItemAnswers itemAnswers;
	private final CostMonitoringRangeAnswers rangeAnswers;
	private final ExplainVarianceTool explainVariance;

	// Câu hỏi về khoảng nhiều tháng (ChatOrchestrator -> answerGuideForRange): chỉ template tính theo cả khoảng
	// (vật tư xuất nhiều lần nhất / 1 vật tư; top vật tư / máy / cost center / Category; tổng hợp theo từng tháng).
	// Ngoại lệ: "N tháng gần đây / qua / trước" không hỏi chi tiết -> multi_month của manager (các tháng đã kết thúc).
	// Không dùng template / khối kết luận của 1 tháng (manager, lookup, tổng quan…) – không khớp -> null (LLM + rangeNote).
	//
	// Giới hạn thời gian (test 0758 ext-244 "từ đầu năm": template đúng nhưng 262–277 s, FE hết chờ ở ~190 s và báo lỗi):
	// quá RANGE_TIMEOUT -> trả lời "đang tổng hợp, hỏi lại sau" (directAnswer, không gọi LLM); phần tính vẫn chạy nền
	// đến hết và nạp cache repository (tháng đã kết thúc giữ 6 giờ) -> hỏi lại trả ngay.
	public AnswerGuide range(String question, Map<String, String> params,
							 com.example.backlogbe.assistant.core.month.QuestionMonthDetector.MonthRange range, String lang) {

		java.util.concurrent.CompletableFuture<AnswerGuide> future =
				java.util.concurrent.CompletableFuture.supplyAsync(() -> rangeNow(question, params, range, lang), rangeExecutor);

		try {
			return future.get(RANGE_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
		} catch (java.util.concurrent.TimeoutException e) {
			log.warn("Assistant range answer slow, timeout={}s months={}", RANGE_TIMEOUT_SECONDS, range.months());
			return slowRange(question, range, lang);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return null;
		} catch (java.util.concurrent.ExecutionException e) {
			log.warn("Assistant range answer failed error={}",
					e.getCause() != null ? e.getCause().getClass().getSimpleName() : e.getClass().getSimpleName());
			return null;
		}
	}

	private static final long RANGE_TIMEOUT_SECONDS = 45;

	// Luồng riêng cho câu hỏi theo khoảng (daemon; chạy tiếp sau khi request đã trả "đang tổng hợp")
	private final java.util.concurrent.ExecutorService rangeExecutor = java.util.concurrent.Executors.newFixedThreadPool(4, r -> {
		Thread th = new Thread(r, "assistant-range");
		th.setDaemon(true);
		return th;
	});

	// Quá thời gian: nói rõ đang tính, hỏi lại sau (gợi ý = đúng câu vừa hỏi để bấm gửi lại)
	private static AnswerGuide slowRange(String question,
										 com.example.backlogbe.assistant.core.month.QuestionMonthDetector.MonthRange range, String lang) {
		String text = "**" + t(lang, "Khoảng ", "Range ") + range.label() + " (" + range.months() + t(lang, " tháng)**", " months)**")
				+ t(lang, " – số liệu nhiều tháng đang được tổng hợp, mất hơn " + RANGE_TIMEOUT_SECONDS
								+ " giây nên chưa trả kịp. Hệ thống vẫn tính tiếp ở nền: bạn hỏi lại câu này sau khoảng 1–2 phút sẽ có kết quả ngay, "
								+ "hoặc thu hẹp khoảng (vd 3 tháng).",
						" – the multi-month data is still being aggregated (over " + RANGE_TIMEOUT_SECONDS
								+ " s). It keeps running in the background: ask again in 1–2 minutes for an instant answer, "
								+ "or narrow the range (e.g. 3 months).");
		return new AnswerGuide(null, false, "range_slow", text, List.of(question),
				"range=" + range.from() + ".." + range.to() + "; kind=range_slow; template=yes");
	}

	private AnswerGuide rangeNow(String question, Map<String, String> params,
								 com.example.backlogbe.assistant.core.month.QuestionMonthDetector.MonthRange range, String lang) {

		AnswerGuide item = itemAnswers.guide(question, params, range, lang);
		if (item != null) {
			return item;
		}

		// "3 tháng gần đây PRESS T&SL có tháng nào vượt?" -> multi_month (tháng đã kết thúc), như trước khi có luồng khoảng
		AnswerGuide multi = managerAnswers.multiMonthGuide(question, params, lang);
		if (multi != null) {
			return multi;
		}

		return rangeAnswers.guide(question, params, range, lang);
	}

	// "3 tháng tới / quý tới / các tháng tới": lõi không nhận khoảng tương lai, câu trả lời là dự báo tháng đang xem ->
	// thêm ghi chú không có dự báo cho các tháng sau (test 0758 ext-255: chỉ trả dự báo tháng 11, không nói gì về 12–01)
	private static final Pattern FUTURE_MONTHS = CostMonitoringQuestion.word(
			"(?:\\d{1,2}|hai|ba|bon|nam|sau|cac|may|nhung) thang (?:toi|sap toi|tiep theo|ke tiep|sau)|quy toi|quy sau|nam sau"
					+ "|next (?:\\d{1,2}|two|three|four|five|six) months|coming months|next quarter|next year");

	public AnswerGuide guide(String question, Map<String, String> params, String lang) {

		// Câu mở mà từ khóa trùng template hẹp hơn (openKind): luôn qua LLM
		String open = openKind(CostMonitoringIntentClassifier.fold(question));
		if (open != null) {
			return AnswerGuide.matchOnly(open, "open=" + open + "; template=no");
		}

		AnswerGuide g = withDataGap(guideCurrent(question, params, lang), question, params, lang);

		if (g == null || !g.hasDirectAnswer() || !FUTURE_MONTHS.matcher(CostMonitoringIntentClassifier.fold(question)).find()) {
			return g;
		}

		java.time.YearMonth viewed = loader.month(params != null ? params : Map.of());
		String note = t(lang, "_Các tháng sau " + viewed + " chưa có Actual hay dự báo trên màn hình – số trên chỉ là dự báo cuối tháng "
						+ viewed + ". Muốn xem target tháng sau: chọn tháng đó trên màn hình._",
				"_Months after " + viewed + " have no Actual or forecast on screen – the numbers above are the " + viewed
						+ " month-end forecast only. For next month's targets, select that month on the screen._");

		return new AnswerGuide(g.conclusion(), g.toolsSufficient(), g.intent(), g.directAnswer() + "\n\n" + note,
				g.suggestions(), g.intentMatch() + "; futureNote=yes");
	}

	// Eval câu mở 2026-12-23: 3 câu bị template bắt nhầm vì trùng từ khóa, trả đúng số nhưng không trả lời điều được hỏi:
	//   "Nếu X ngừng dùng vật tư tốn nhất thì còn vượt không?"        -> top_item (chỉ liệt kê vật tư)
	//   "X đã vượt rồi, các ngày còn lại nên xử lý thế nào?"          -> already_over (chỉ xác nhận đã vượt)
	//   "Các bộ phận dự báo vượt có chung một nguyên nhân không?"     -> total_forecast (chỉ cộng dự báo)
	static final String OPEN_STOP_ITEM = "open_stop_item";
	static final String OPEN_OVER_ACTION = "open_over_action";
	static final String OPEN_COMMON_CAUSE = "open_common_cause";
	// Test câu mở 2026-12-23 (lần 2), cũng bị template / khối kết luận bắt nhầm:
	//   "Vì sao X không chi đồng nào?"                              -> why_frame (không nói tiền đề đúng hay sai)
	//   "X vượt là do máy hỏng nhiều đúng không?"                   -> top_detail (liệt kê máy, không trả lời đúng / không)
	//   "FC bị hạ nên mới vượt phải không?"                         -> khối kết luận ép câu mở đầu, Claude trả rỗng
	//   "Với sản lượng hiện tại, X chi như vậy có hợp lý không?"    -> frame_value (chỉ đưa số)
	//   "Số hôm qua chưa đủ thì kết luận còn đáng tin không?"       -> forecast_reliability (không nói số thiếu ảnh hưởng gì)
	static final String OPEN_NO_SPEND = "open_no_spend";
	static final String OPEN_CLAIM_CAUSE = "open_claim_cause";
	static final String OPEN_REASONABLE = "open_reasonable";
	static final String OPEN_TRUST = "open_trust";

	private static final Pattern OPEN_IF = CostMonitoringQuestion.word("neu|gia su|gia dinh|what if|if|suppose");
	private static final Pattern OPEN_STOP = CostMonitoringQuestion.word(
			"ngung|ngung dung|dung dung|khong dung|khong mua|khong xuat|bo (?:han|bot|vat tu|mon|tool)|hoan|stop|stops|stopped|without|postpone");
	private static final Pattern OPEN_ITEM = CostMonitoringQuestion.word("vat tu|mon|tool|item|items|material|materials");
	private static final Pattern OPEN_EXCEED = CostMonitoringQuestion.word("vuot|exceed|over");
	private static final Pattern OPEN_ALREADY = CostMonitoringQuestion.word("da vuot|vuot roi|already over|already exceeded|already above");
	private static final Pattern OPEN_ACTION = CostMonitoringQuestion.word(
			"(?:nen|phai|can) (?:lam gi|lam the nao|lam sao|xu ly)|xu ly (?:the nao|ra sao|sao)|lam gi (?:tiep|bay gio)"
					+ "|what should|what to do|how should|how to handle");
	private static final Pattern OPEN_SAME_CAUSE = CostMonitoringQuestion.word(
			"(?:co chung|cung|chung) (?:mot |1 )nguyen nhan|co chung nguyen nhan|cung nguyen nhan"
					+ "|(?:same|common|shared) (?:root )?cause");

	private static final Pattern OPEN_WHY = CostMonitoringQuestion.word("vi sao|tai sao|sao|why|how come");
	private static final Pattern OPEN_NOTHING = CostMonitoringQuestion.word(
			"(?:khong|chua|ko) (?:he )?(?:chi|tieu|xai|ton|mat) (?:(?:mot|1) )?(?:dong|xu|gi)(?: nao)?"
					+ "|(?:khong|chua|ko) (?:co|phat sinh) chi phi(?: nao)?"
					+ "|(?:spent|spend|spending) nothing|no spending|not (?:spent|spend|spending) anything|zero spend(?:ing)?");
	// Hỏi 1 ngày cụ thể -> template "vì sao" theo ngày
	private static final Pattern OPEN_DAY = CostMonitoringQuestion.word(
			"hom qua|hom nay|hom kia|ngay|chu nhat|cuoi tuan|thu (?:hai|ba|tu|nam|sau|bay|[2-7])|yesterday|today|sunday|day");
	// Hỏi xác nhận nguyên nhân: "… do A đúng không / phải không"
	private static final Pattern OPEN_CONFIRM = Pattern.compile(
			"(?<![\\p{L}\\p{N}_])(?:(?:dung|phai) (?:khong|ko|k|hong)|right|correct|isn't it)\\s*\\??$");
	private static final Pattern OPEN_BECAUSE = CostMonitoringQuestion.word("do|vi|tai|boi|nen|because|due to|caused by");
	private static final Pattern OPEN_RISE = CostMonitoringQuestion.word(
			"vuot|tang|chi nhieu|exceed|exceeds|exceeded|exceeding|over|increase|increased");
	// Sản lượng / doanh số: đã có template "không có dữ liệu" (CostMonitoringManagerAnswers.PRODUCTION)
	private static final Pattern OPEN_PRODUCTION = CostMonitoringQuestion.word(
			"san luong|san xuat|production|output|volume|doanh so|doanh thu|sales");
	// "bất hợp lý" = hỏi vật tư bất thường (CostMonitoringItemAnswers)
	private static final Pattern OPEN_SENSIBLE = CostMonitoringQuestion.word("(?<!bat )hop ly|reasonable|justified");
	private static final Pattern OPEN_INCOMPLETE = CostMonitoringQuestion.word(
			"chua du|chua day du|khong du|thieu so|thieu du lieu|con thieu|chua cap nhat|incomplete|not complete|missing");
	private static final Pattern OPEN_RELIABLE = CostMonitoringQuestion.word(
			"dang tin|tin cay|tin duoc|con dung|chinh xac|reliable|trust|trusted|trustworthy|still valid");

	// f: câu hỏi đã fold; null = không phải các câu trên
	static String openKind(String f) {

		if (OPEN_IF.matcher(f).find() && OPEN_STOP.matcher(f).find() && OPEN_ITEM.matcher(f).find()
				&& OPEN_EXCEED.matcher(f).find()) {
			return OPEN_STOP_ITEM;
		}
		if (OPEN_ALREADY.matcher(f).find() && OPEN_ACTION.matcher(f).find()) {
			return OPEN_OVER_ACTION;
		}
		if (OPEN_SAME_CAUSE.matcher(f).find()) {
			return OPEN_COMMON_CAUSE;
		}
		if (OPEN_WHY.matcher(f).find() && OPEN_NOTHING.matcher(f).find() && !OPEN_DAY.matcher(f).find()) {
			return OPEN_NO_SPEND;
		}
		if (OPEN_SENSIBLE.matcher(f).find()) {
			return OPEN_REASONABLE;
		}
		if (OPEN_INCOMPLETE.matcher(f).find() && OPEN_RELIABLE.matcher(f).find()) {
			return OPEN_TRUST;
		}
		return OPEN_CONFIRM.matcher(f).find() && OPEN_BECAUSE.matcher(f).find() && OPEN_RISE.matcher(f).find()
				&& !OPEN_PRODUCTION.matcher(f).find() ? OPEN_CLAIM_CAUSE : null;
	}

	// Template có Actual lũy kế / dự báo của tháng đang xem -> thêm "Lưu ý" khi số hôm qua có thể chưa đủ (CostMonitoringDataGap).
	// So theo phần đầu intent (trước "_current_rate", "_premise"…). Không gồm: target, vật tư, khái niệm, từ chối, tháng khác.
	private static final java.util.Set<String> GAP_INTENTS = java.util.Set.of(
			"overview", "ranking", "forecast_one", "forecast_all", "compare", "why",
			"overview_current_rate", "ranking_current_rate", "forecast_one_current_rate", "forecast_all_current_rate",
			"compare_current_rate", "why_premise",
			CostMonitoringManagerAnswers.FACTORY_PREV, CostMonitoringManagerAnswers.WHAT_IF, CostMonitoringManagerAnswers.RELIABILITY,
			CostMonitoringManagerAnswers.SAVING, CostMonitoringManagerAnswers.TOTAL, CostMonitoringManagerAnswers.DIV_RANK,
			CostMonitoringManagerAnswers.REPORT_LIST, CostMonitoringManagerAnswers.ATTENTION, CostMonitoringManagerAnswers.SHORT,
			CostMonitoringManagerAnswers.SUMMARY, CostMonitoringManagerAnswers.DIV_SPEND, CostMonitoringManagerAnswers.SPEND_CHECK,
			CostMonitoringManagerAnswers.RED_FRAMES, CostMonitoringManagerAnswers.STATUS_PREV,
			CostMonitoringLookupAnswers.ANOMALY_TODAY, CostMonitoringLookupAnswers.ALREADY_OVER,
			CostMonitoringLookupAnswers.WHEN_EXCEED, CostMonitoringLookupAnswers.WHEN_EXCEED_FC, CostMonitoringLookupAnswers.WHEN_EXCEED_PL,
			CostMonitoringLookupAnswers.REMAINING_BUDGET, CostMonitoringLookupAnswers.AT_DAILY_TARGET,
			CostMonitoringLookupAnswers.FORECAST_BASES, CostMonitoringLookupAnswers.PREV_MONTH, CostMonitoringLookupAnswers.TREND,
			CostMonitoringLookupAnswers.WEEK_SPEND, CostMonitoringLookupAnswers.WEEK_COMPARE, CostMonitoringLookupAnswers.BP_COMPARE,
			CostMonitoringLookupAnswers.FRAME_STATUS, CostMonitoringLookupAnswers.WHY_FRAME, CostMonitoringLookupAnswers.DATA_UPDATE);
	// Hỏi thẳng hôm qua: kèm cả câu chi trong ngày / vật tư của ngày
	private static final java.util.Set<String> GAP_YESTERDAY_INTENTS = java.util.Set.of(
			CostMonitoringLookupAnswers.DAY_SPEND, CostMonitoringLookupAnswers.WHY_DAY, CostMonitoringLookupAnswers.DAY_COMPARE,
			CostMonitoringLookupAnswers.TOP_DETAIL, CostMonitoringLookupAnswers.TOP_ITEM, CostMonitoringItemAnswers.MOST_ISSUED);
	private static final Pattern YESTERDAY_REF = CostMonitoringQuestion.word("hom qua|yesterday");
	private static final Pattern ACTUAL_REF = CostMonitoringQuestion.word("actual|chi|da chi|spent|spend|spending");

	private AnswerGuide withDataGap(AnswerGuide g, String question, Map<String, String> params, String lang) {

		if (g == null || !g.hasDirectAnswer() || g.intent() == null) {
			return g;
		}

		String match = g.intentMatch() == null ? "" : g.intentMatch();
		if (match.contains("otherMonth=") || match.contains("previousMonth=")) {
			return g;
		}

		String f = CostMonitoringIntentClassifier.fold(question);
		List<String> intents = List.of(g.intent().split("\\+"));
		boolean relevant = intents.stream().anyMatch(GAP_INTENTS::contains)
				|| (YESTERDAY_REF.matcher(f).find() && intents.stream().anyMatch(GAP_YESTERDAY_INTENTS::contains))
				|| (intents.contains(CostMonitoringLookupAnswers.FRAME_VALUE) && ACTUAL_REF.matcher(f).find());

		if (!relevant) {
			return g;
		}

		try {
			Map<String, String> safe = params != null ? params : Map.of();
			CostMonitoringDataGap gap = CostMonitoringDataGap.of(loader.load(safe));
			CostMonitoringFocus frame = CostMonitoringQuestion.frame(question, safe);
			List<String> costs = frame != null ? List.of(frame.cost())
					: CostMonitoringQuestion.costs(CostMonitoringQuestion.normalize(question));

			// Chỉ hỏi loại chi phí không bị thiếu số (vd OT) -> không cảnh báo
			if (gap == null || (!costs.isEmpty() && costs.stream().allMatch(c -> gap.state(c) == null))) {
				return g;
			}

			return new AnswerGuide(g.conclusion(), g.toolsSufficient(), g.intent(),
					g.directAnswer() + "\n\n" + t(lang, "**Lưu ý:** ", "**Note:** ") + gap.text(lang),
					g.suggestions(), match + "; dataGap=" + gap.day());
		} catch (RuntimeException e) {
			log.warn("Assistant data gap check failed error={}", e.getClass().getSimpleName());
			return g;
		}
	}

	// Chi phí có trong file "Daily Cost monitoring" nhưng không có trên màn hình (2026-11-18). Câu hỏi không nêu OT / T&SL / RM
	// -> trả lời bằng code, không để template tra cứu số đưa số khung PRESS / MOLD / GUIDE thay thế.
	// "luong" đứng riêng trùng "lượng" (số lượng) -> chỉ nhận cụm.
	static final String NOT_ON_SCREEN = "not_on_screen";
	private static final Pattern NOT_ON_SCREEN_RM = CostMonitoringQuestion.word(
			"r&m|r & m|repair|maintenance|sua chua|bao tri|bao duong");
	private static final Pattern NOT_ON_SCREEN_LABOR = CostMonitoringQuestion.word(
			"luong co ban|tien luong|quy luong|basic|labor cost|labour cost|chi phi nhan cong|nhan cong");
	private static final Pattern NOT_ON_SCREEN_OTHER = CostMonitoringQuestion.word(
			"packing|packing material|bao bi|outside cost|gia cong ngoai|thue ngoai|mto|mts");

	static AnswerGuide notOnScreen(String question, String lang) {

		if (question == null || question.isBlank()) {
			return null;
		}

		String f = CostMonitoringIntentClassifier.fold(question);

		if (!CostMonitoringQuestion.costs(CostMonitoringQuestion.normalize(question)).isEmpty()) {
			return null;
		}

		boolean rm = NOT_ON_SCREEN_RM.matcher(f).find();
		boolean labor = NOT_ON_SCREEN_LABOR.matcher(f).find();
		boolean other = NOT_ON_SCREEN_OTHER.matcher(f).find();

		if (!rm && !labor && !other) {
			return null;
		}

		StringBuilder text = new StringBuilder(t(lang,
				"Màn hình Cost Monitoring chưa có số này – chỉ theo dõi 3 loại chi phí của PRESS, MOLD, GUIDE: "
						+ "**OT** (tăng ca), **T&SL** (tool, vật tư tiêu hao) và **RM** (nguyên vật liệu).",
				"Cost Monitoring does not have this figure – it only tracks 3 cost types for PRESS, MOLD, GUIDE: "
						+ "**OT** (overtime), **T&SL** (tools, consumables) and **RM** (raw material)."));
		if (rm) {
			text.append("\n- ").append(t(lang,
					"RM ở đây là nguyên vật liệu (Raw Material), không phải R&M (sửa chữa – bảo trì).",
					"RM here is Raw Material, not R&M (repair & maintenance)."));
		}
		if (labor) {
			text.append("\n- ").append(t(lang,
					"Về nhân công, màn hình chỉ có OT (tăng ca); không có lương cơ bản (Basic) hay tổng Labor Cost.",
					"For labor, only OT (overtime) is shown; no Basic labor or total Labor Cost."));
		}
		if (other) {
			text.append("\n- ").append(t(lang,
					"Không có Packing material, Outside Cost hay chi phí tách theo dòng sản phẩm (MTO / MTS / RE).",
					"No Packing material, Outside Cost or split by product line (MTO / MTS / RE)."));
		}

		List<String> suggestions = labor
				? List.of(t(lang, "OT PRESS tháng này thế nào?", "How is PRESS OT this month?"))
				: List.of(t(lang, "RM PRESS tháng này thế nào?", "How is PRESS RM this month?"));

		return new AnswerGuide(null, false, NOT_ON_SCREEN, text.toString(), suggestions,
				NOT_ON_SCREEN + "(rm=" + rm + ",labor=" + labor + ",other=" + other + "); template=yes");
	}

	// "… mua những gì nhiều nhất và ngày nào là dùng tiền nhiều nhất?" (test 2026-11-18: chỉ trả lịch xuất của 1 vật tư,
	// bỏ phần ngày chi nhiều nhất). Tách tại "và ngày / hôm nào": phần 1 -> item_most_issued, phần 2 -> top_day của khung.
	private static final Pattern DAY_SPLIT = Pattern.compile("(?iu)[,;]?\\s+(?:v[àa]|and)\\s+(?=(?:ng[àa]y|h[ôo]m)\\s+n[àa]o|which day)");
	private static final Pattern DAY_MONEY = CostMonitoringQuestion.word(
			"dung tien|chi tien|ton tien|tieu tien|chi nhieu|ton nhieu|tieu nhieu|chi phi cao|spend|spent|spending|cost the most");

	private AnswerGuide itemAndTopDay(String question, Map<String, String> params, String lang) {

		String[] parts = DAY_SPLIT.split(question, 2);
		if (parts.length != 2 || !DAY_MONEY.matcher(CostMonitoringIntentClassifier.fold(parts[1])).find()) {
			return null;
		}

		AnswerGuide item = itemAnswers.guide(parts[0], params, lang);
		if (item == null || !item.hasDirectAnswer() || !CostMonitoringItemAnswers.MOST_ISSUED.equals(item.intent())) {
			return null;
		}

		// Phần ngày mượn khung từ phần 1 ("press t&sl"): "Ngày nào chi nhiều nhất – <phần 1>"
		AnswerGuide day = lookup("Ngày nào chi nhiều nhất " + parts[0], params, lang);
		if (day == null || !day.hasDirectAnswer() || !CostMonitoringLookupAnswers.TOP_DAY.equals(day.intent())) {
			return null;
		}

		return new AnswerGuide(null, false, item.intent() + "+" + day.intent(),
				item.directAnswer() + "\n\n" + t(lang, "**Ngày chi nhiều nhất** (tổng chi của khung):", "**Top spending day** (frame total):")
						+ "\n" + day.directAnswer(),
				java.util.stream.Stream.concat(item.suggestions().stream(), day.suggestions().stream()).distinct().limit(3).toList(),
				item.intentMatch() + "; " + day.intentMatch());
	}

	private AnswerGuide guideCurrent(String question, Map<String, String> params, String lang) {

		// Chi phí không có trên màn hình (R&M, lương cơ bản, Packing…): trả lời trước mọi luồng khác
		AnswerGuide missing = notOnScreen(question, lang);
		if (missing != null) {
			return missing;
		}

		// Target mỗi ngày / so dự báo theo PL với theo tốc độ hiện tại: câu hẹp, xét trước các template rộng hơn
		if (CostMonitoringLookupAnswers.perDayOrBasesKind(question, CostMonitoringIntentClassifier.fold(question)) != null) {
			AnswerGuide narrow = lookup(question, params, lang);
			if (narrow != null) {
				return narrow;
			}
		}

		// Câu hỏi cấp quản lý (tóm tắt, báo cáo, tổng dự kiến, what-if, bộ phận đáng lo, duyệt / xuất file…): template
		// trước mọi luồng khác (test 2026-11-11 nhóm 30–34: qua LLM 12–70 s, nhiều câu sai)
		AnswerGuide manager = managerAnswers.guide(question, params, lang);
		if (manager != null) {
			return manager;
		}

		// Câu ghép "X mua những gì nhiều nhất và ngày nào chi nhiều nhất": trả cả 2 phần
		AnswerGuide combo = itemAndTopDay(question, params, lang);
		if (combo != null) {
			return combo;
		}

		// Chi tiết vật tư: xuất nhiều lần nhất, xuất vào lúc nào, đơn giá thay đổi, vật tư bất thường (template từ dòng xuất kho)
		AnswerGuide item = itemAnswers.guide(question, params, lang);
		if (item != null) {
			// "Chi tiết những bất thường" (không nêu vật tư): khung nào dự báo vượt trước, rồi vật tư cần kiểm tra
			// (eval #13: chỉ trả danh sách vật tư, thiếu khung dự báo vượt Fluct)
			if (CostMonitoringItemAnswers.ITEM_ANOMALY.equals(item.intent()) && !CostMonitoringItemAnswers.mentionsItem(question)) {
				AnswerGuide merged = withOverview(item, question, params, lang);
				if (merged != null) {
					return merged;
				}
			}
			return item;
		}

		// "PRESS T&SL tháng trước chi bao nhiêu?": QuestionMonthDetector không coi "tháng trước" là tháng khác nên câu đi
		// luồng này (eval 2026-11-18 #93: qua LLM 31 s) -> template số của tháng được hỏi
		AnswerGuide value = otherMonthValue(question, params, lang);
		if (value != null) {
			return value;
		}

		// "Tháng trước có gì bất thường / tình hình tháng trước": template tổng quan của tháng trước
		AnswerGuide previous = previousMonthOverview(question, params, lang);
		if (previous != null) {
			return previous;
		}

		// Câu tra cứu (top vật tư / ngày chi nhiều nhất / ngân sách mỗi ngày / bất thường hôm nay): template trước
		AnswerGuide lookup = lookup(question, params, lang);

		if (lookup == null) {
			return byIntent(question, params, lang);
		}

		if (!CostMonitoringLookupAnswers.ANOMALY_TODAY.equals(lookup.intent())) {
			return lookup;
		}

		// "Hôm nay có gì bất thường": câu trả lời anomaly_today đã gồm kết luận dự báo vượt + khung nặng nhất
		// (đánh giá 2026-11-20: ghép nguyên template tổng quan làm câu trả lời dài, dồn điểm chính xuống cuối).
		// Vẫn lấy khối KẾT LUẬN của tổng quan cho luồng LLM (tắt template) và intent "overview+…" cho chart % Fluct.
		AnswerGuide overview = byIntent(question, params, lang);

		if (overview == null || !overview.hasDirectAnswer()) {
			return lookup;
		}

		return new AnswerGuide(overview.conclusion(), overview.toolsSufficient(), overview.intent() + "+" + lookup.intent(),
				lookup.directAnswer(),
				lookup.suggestions(),
				overview.intentMatch() + "; " + lookup.intentMatch());
	}

	// Tổng quan khung (template OVERVIEW, rút gọn) + câu trả lời chi tiết vật tư; tổng quan không có template -> null
	private AnswerGuide withOverview(AnswerGuide item, String question, Map<String, String> params, String lang) {

		AnswerGuide overview;
		try {
			overview = byIntent(question, params, lang);
		} catch (RuntimeException e) {
			return null;
		}

		if (overview == null || !overview.hasDirectAnswer()) {
			return null;
		}

		List<String> suggestions = new ArrayList<>(overview.suggestions());
		item.suggestions().stream().filter(s -> !suggestions.contains(s)).forEach(suggestions::add);

		return new AnswerGuide(overview.conclusion(), overview.toolsSufficient(), overview.intent() + "+" + item.intent(),
				t(lang, "**Tình hình các khung:**", "**Frames:**") + "\n" + compactOverview(overview.directAnswer(), lang)
						+ "\n\n" + t(lang, "**Vật tư cần kiểm tra:**", "**Items to check:**") + "\n" + item.directAnswer(),
				suggestions.stream().limit(3).toList(),
				overview.intentMatch() + "; " + item.intentMatch());
	}

	// Audit 2026-11-10: "Tháng trước có gì bất thường?" qua LLM gọi tool lung tung, trả "commentary to=functions?".
	// Chỉ khi hỏi tình hình chung của tháng trước (không so sánh với tháng này / cùng kỳ).
	private static final Pattern PREVIOUS_MONTH = CostMonitoringQuestion.word("thang truoc|last month|previous month");
	private static final Pattern PREVIOUS_MONTH_COMPARE = CostMonitoringQuestion.word(
			"so voi|so sanh|cung ky|hon|compare|compared|vs|versus|than|thang nay|this month");

	// "tháng 9", "tháng 09/2026" (test 2026-11-10 ext-17: "Tháng 9 có gì bất thường?" qua LLM 34 s)
	private static final Pattern NAMED_MONTH = Pattern.compile("(?<![\\p{L}\\d])thang (1[0-2]|0?[1-9])(?:\\s*[/-]\\s*(20\\d{2}))?(?!\\d)");

	// ChatOrchestrator gọi khi câu hỏi nhắc 1 tháng khác (không đi qua guide()): chỉ template tổng quan tháng đó
	public AnswerGuide otherMonth(String question, Map<String, String> params, String lang) {
		AnswerGuide missing = notOnScreen(question, lang);
		if (missing != null) {
			return missing;
		}
		AnswerGuide availability = dataAvailability(question, params, lang);
		if (availability != null) {
			return availability;
		}
		// Chi tiết vật tư tự dò tháng trong câu ("tháng 9", "T10"…) – test 1643 ext-232 / 233: nhánh tháng khác không
		// gọi itemAnswers nên qua LLM 15–40 s, trả "không có dữ liệu" / "275 đ/ST"
		AnswerGuide item = itemAnswers.guide(question, params, lang);
		if (item != null) {
			return item;
		}
		AnswerGuide value = otherMonthValue(question, params, lang);
		if (value != null) {
			return value;
		}
		return previousMonthOverview(question, params, lang);
	}

	// Cụm tháng trong câu gốc (có / không dấu): "tháng trước", "tháng 10", "tháng 10/2026", "last month"
	private static final Pattern RAW_MONTH = Pattern.compile(
			"(?iu)(?<![\\p{L}\\p{N}_])(?:th[aá]ng\\s+(?:tr[uư][oớ]c|\\d{1,2}(?:\\s*[/-]\\s*20\\d{2})?)|last month|previous month)(?![\\p{L}\\p{N}_])");

	// Chỉ các template hỏi SỐ, tính được trên snapshot của 1 tháng bất kỳ (tháng đã kết thúc: không có dự báo).
	// Theo ngày (day_spend, top_day, spike_days): test 2026-11-18 ext-253 "Ngày 3 tháng 10 PRESS T&SL chi bao nhiêu?" qua LLM 15 s.
	private static final java.util.Set<String> OTHER_MONTH_VALUE_KINDS =
			java.util.Set.of(CostMonitoringManagerAnswers.OT_VALUE, CostMonitoringLookupAnswers.FRAME_VALUE,
					CostMonitoringLookupAnswers.DAILY_TARGET, CostMonitoringLookupAnswers.DAY_SPEND, CostMonitoringLookupAnswers.TOP_DAY, CostMonitoringLookupAnswers.SPIKE_DAYS);

	// "OT PRESS tháng 10 bao nhiêu?", "PRESS T&SL tháng trước chi bao nhiêu?" (eval 2026-11-18: qua LLM 7–34 s dù đã có số):
	// bỏ cụm tháng khỏi câu, phân loại như câu tháng đang xem, chỉ nhận ot_value / frame_value, tính trên snapshot tháng hỏi.
	private AnswerGuide otherMonthValue(String question, Map<String, String> params, String lang) {

		String folded = CostMonitoringIntentClassifier.fold(question);
		// So sánh 2 tháng ("… tháng trước so với tháng này", "cùng kỳ") -> không phải số của 1 tháng
		if (PREVIOUS_MONTH_COMPARE.matcher(folded).find()) {
			return null;
		}

		Map<String, String> safe = params != null ? params : Map.of();
		java.time.YearMonth viewed = loader.month(safe);
		java.time.YearMonth asked = CostMonitoringItemAnswers.askedMonth(question, folded, viewed);

		if (asked == null || asked.equals(viewed) || asked.isAfter(java.time.YearMonth.from(loader.today()))) {
			return null;
		}

		String stripped = RAW_MONTH.matcher(question).replaceAll(" ").replaceAll("\\s+", " ").trim();
		if (stripped.isEmpty()) {
			return null;
		}

		Map<String, String> monthParams = new java.util.HashMap<>(safe);
		monthParams.put("month", asked.toString());
		monthParams.remove("simuWeek");
		monthParams.remove("plTgtMode");

		AnswerGuide g = managerAnswers.guide(stripped, monthParams, lang);
		if (g == null || !OTHER_MONTH_VALUE_KINDS.contains(g.intent())) {
			g = lookupAnswers.guide(stripped, monthParams, lang);
		}
		if (g == null || !g.hasDirectAnswer() || !OTHER_MONTH_VALUE_KINDS.contains(g.intent())) {
			return null;
		}

		return new AnswerGuide(null, false, g.intent(), g.directAnswer(), g.suggestions(),
				g.intentMatch() + "; otherMonth=" + asked);
	}

	// "Tháng 3 năm nay có dữ liệu không?", "Tháng 9 đã có số chưa?" -> trả bằng code từ snapshot tháng đó
	// (test 2026-11-12 ext-254: LLM 53 s bịa "Có, tháng 3/2026 đã có dữ liệu" và trích nhãn khối dữ liệu nội bộ)
	private static final Pattern DATA_ASK = CostMonitoringQuestion.word(
			"co du lieu|co so lieu|co data|co so chua|da co so|du lieu chua|so lieu chua|co so lieu chua|du lieu khong"
					+ "|have data|any data|data available|is there data");

	private AnswerGuide dataAvailability(String question, Map<String, String> params, String lang) {

		String f = CostMonitoringIntentClassifier.fold(question);
		if (!DATA_ASK.matcher(f).find()) {
			return null;
		}

		Map<String, String> safe = params != null ? params : Map.of();
		java.time.YearMonth viewed = loader.month(safe);
		java.time.YearMonth month = CostMonitoringItemAnswers.askedMonth(question, f, viewed);
		if (month == null || month.equals(viewed)) {
			return null;
		}

		String label = "**" + t(lang, "Tháng ", "Month ") + month + "**: ";
		String text;
		boolean hasActual = false;

		if (month.isAfter(java.time.YearMonth.from(loader.today()))) {
			text = label + t(lang, "chưa tới nên chưa có số chi (Actual) – chỉ có target nếu kế hoạch đã nhập.",
					"not reached yet, so no Actual spending – only targets if the plan has been entered.");
		} else {
			CostMonitoringSnapshot s = loader.load(month.toString(), null);
			List<CostChartDto> charts = s.response() == null || s.response().charts() == null ? List.of() : s.response().charts();
			boolean target = charts.stream().anyMatch(c -> c.fcTgt() != null);
			int tsl = 0;
			int rm = 0;
			int ot = 0;
			for (CostChartDto c : charts) {
				if (c.actMtdLatest() == null) {
					continue;
				}
				int day = s.lastActualDay(c);
				if ("T&SL".equals(c.chart())) {
					tsl = Math.max(tsl, day);
				} else if ("RM".equals(c.chart())) {
					rm = Math.max(rm, day);
				} else if ("OT".equals(c.chart())) {
					ot = Math.max(ot, day);
				}
			}
			hasActual = tsl > 0 || rm > 0 || ot > 0;
			if (!hasActual) {
				text = label + t(lang, "**chưa có số chi (Actual)** trên màn hình Cost Monitoring",
						"**no Actual spending** on the Cost Monitoring screen")
						+ (target ? t(lang, "; chỉ có target (FC / FC+Inven).", "; targets only (FC / FC+Inven).")
						: t(lang, "; cũng chưa có target.", "; no targets either."));
			} else {
				List<String> parts = new ArrayList<>();
				if (tsl > 0) {
					parts.add(t(lang, "Actual T&SL đến ", "Actual T&SL up to ") + CostMonitoringSnapshot.ddmm(month.atDay(tsl)));
				}
				if (rm > 0) {
					parts.add(t(lang, "RM đến ", "RM up to ") + CostMonitoringSnapshot.ddmm(month.atDay(rm)));
				}
				if (ot > 0) {
					parts.add(t(lang, "OT đến ", "OT up to ") + CostMonitoringSnapshot.ddmm(month.atDay(ot)));
				}
				text = label + t(lang, "**có dữ liệu** – ", "**data available** – ") + String.join(", ", parts)
						+ (s.monthClosed() ? t(lang, " (tháng đã kết thúc)", " (closed month)") : "")
						+ (ot > 0 ? "" : t(lang, "; OT chưa có Actual (chưa nạp số OT, chỉ có FC / FC+Inven).",
								"; OT has no Actual (OT figures not loaded yet, FC / FC+Inven only)."));
			}
		}

		String mm = String.format(Locale.ROOT, "%d", month.getMonthValue());
		List<String> suggestions = hasActual
				? List.of(t(lang, "Tháng " + mm + " có gì bất thường?", "Anything unusual in month " + mm + "?"))
				: List.of(t(lang, "Tháng này có khung nào vượt không?", "Is any frame above FC+Inven this month?"));

		return new AnswerGuide(null, false, "data_availability", text, suggestions,
				"dataAvailability=" + month + "; template=yes");
	}

	private AnswerGuide previousMonthOverview(String question, Map<String, String> params, String lang) {

		String folded = CostMonitoringIntentClassifier.fold(question);

		// Hỏi vật tư / tool mà template vật tư không trả được: không dùng template tổng quan / xếp hạng khung
		// (audit 2026-11-18: "Ở tháng trước PRESS mua tool nào nhiều nhất" trả xếp hạng khung theo Actual / Fluct)
		if (PREVIOUS_MONTH_COMPARE.matcher(folded).find() || CostMonitoringItemAnswers.mentionsItem(question)) {
			return null;
		}

		Map<String, String> safeParams = params != null ? params : Map.of();
		java.time.YearMonth viewed = loader.load(safeParams).month();
		java.time.YearMonth target;
		String stripped;
		boolean previous = PREVIOUS_MONTH.matcher(folded).find();

		if (previous) {
			target = viewed.minusMonths(1);
			stripped = PREVIOUS_MONTH.matcher(folded).replaceAll(" ");
		} else {
			java.util.regex.Matcher m = NAMED_MONTH.matcher(folded);
			if (!m.find()) {
				return null;
			}
			int mm = Integer.parseInt(m.group(1));
			int yyyy = m.group(2) != null ? Integer.parseInt(m.group(2))
					: mm > viewed.getMonthValue() ? viewed.getYear() - 1 : viewed.getYear();
			target = java.time.YearMonth.of(yyyy, mm);
			// Chỉ tháng đã qua so với tháng đang xem; tháng đang xem / tương lai -> luồng thường
			if (!target.isBefore(viewed)) {
				return null;
			}
			stripped = m.replaceAll(" ");
		}

		stripped = stripped.replaceAll("\\s+", " ").trim();
		String month = target.toString();

		Map<String, String> previousParams = new java.util.HashMap<>(safeParams);
		previousParams.put("month", month);
		previousParams.remove("simuWeek");
		previousParams.remove("plTgtMode");

		AnswerGuide g = byIntent(stripped, previousParams, lang);

		if (g == null || !g.hasDirectAnswer()) {
			return null;
		}

		String title = previous
				? t(lang, "**Tháng trước (" + month + "):**\n\n", "**Previous month (" + month + "):**\n\n")
				: t(lang, "**Tháng " + month + ":**\n\n", "**Month " + month + ":**\n\n");
		return new AnswerGuide(null, false, g.intent() + "_previous_month",
				title + g.directAnswer(),
				g.suggestions(), g.intentMatch() + "; previousMonth=" + month);
	}

	// Câu hỏi về 1 ngày: tổng quan tháng chỉ giữ câu tóm tắt + nhóm đầu (dự báo vượt nặng nhất) + footer;
	// các nhóm sau đã được đếm trong câu tóm tắt. Ít đoạn (không có nhóm phụ) -> giữ nguyên.
	static String compactOverview(String overview, String lang) {

		String[] parts = overview.trim().split("\n\\s*\n");

		if (parts.length <= 3) {
			return overview;
		}

		String last = parts[parts.length - 1].trim();
		boolean footer = last.startsWith("_");
		int groups = parts.length - 1 - (footer ? 1 : 0);

		if (groups <= 1) {
			return overview;
		}

		StringBuilder sb = new StringBuilder(parts[0].trim()).append("\n\n").append(parts[1].trim());
		sb.append("\n\n").append(t(lang, "_(Chi tiết các khung khác: hỏi \"Có gì bất thường trong tháng này?\")_",
				"_(Other frames: ask \"Anything unusual this month?\")_"));
		if (footer) {
			sb.append("\n\n").append(last);
		}

		return sb.toString();
	}

	// Phân loại intent (luồng trước khi có câu tra cứu)
	private AnswerGuide byIntent(String question, Map<String, String> params, String lang) {

		// Cùng kế hoạch với ExplainVariancePrefetchRule.calls (mặc định có OT khi tháng đã nạp Actual OT)
		Plan plan = ExplainVariancePrefetchRule.plan(question, params) == null ? null
				: ExplainVariancePrefetchRule.plan(question, params, ExplainVariancePrefetchRule.otActual(loader, params));

		if (plan == null) {
			// Không có kế hoạch: vẫn ghi cách phân loại cho audit (câu khái niệm / xu hướng Fluct -> null)
			CostMonitoringIntentClassifier.Result r = ExplainVariancePrefetchRule.classify(question, params);
			if (TopItemsPrefetchRule.isTopItemsQuestion(question, params)) {
				// Pre-fetch get_top_items đủ trả lời -> 1 lần gọi LLM (tool_choice none khi pre-fetch thành công)
				return new AnswerGuide(null, true, TopItemsPrefetchRule.INTENT, null, List.of(),
						r == null ? "prefetch=get_top_items" : r.describe() + "; prefetch=get_top_items");
			}
			return r == null ? null : AnswerGuide.matchOnly(null, r.describe());
		}

		String intent = plan.intent().name().toLowerCase(Locale.ROOT) + (plan.atCurrentRate() ? "_current_rate" : "");
		String match = plan.match() != null ? plan.match().describe() : null;
		String folded = CostMonitoringIntentClassifier.fold(question);
		boolean detail = containsWord(folded, DETAIL_KEYWORDS);

		return switch (plan.intent()) {
			case FORECAST_ONE, FORECAST_ALL, OVERVIEW -> precomputed(plan, question, folded, params, lang, true, intent, match);
			case RANKING -> precomputed(plan, question, folded, params, lang, !detail, intent, match);
			// So sánh 2–3 khung (không hỏi vật tư / tháng trước / nguyên nhân): template từ kết luận tính sẵn.
			// Test 2026-11-11 "hôm nay Press t&sl so sánh Mold t&sl": qua LLM với 2 explain_variance bản đầy đủ -> prompt quá
			// lớn, LLM lỗi, FE báo "mất kết nối". Còn lại: LLM với khối KẾT LUẬN cho đúng các khung được hỏi.
			case COMPARE -> {
				AnswerGuide direct = detail ? null : compareTemplate(plan, folded, params, lang, intent, match);
				yield direct != null ? direct
						: new AnswerGuide(compareConclusion(plan, params, lang, detail, OPEN_WHY.matcher(folded).find()), !detail, intent, null, List.of(), match);
			}
			// Nguyên nhân: khối sự kiện + chỉ thị; vẫn cho gọi tool (có thể cần get_top_items / get_daily_series)
			case WHY -> {
				// "Vì sao X ngày 14/12 chi cao": nguyên nhân của ĐÚNG ngày đó, không phải nguyên nhân dự báo vượt cả tháng
				// (test 2026-12-16). Không xác định được 1 ngày / so 2 ngày -> LLM, không dùng kết luận cả tháng
				if (!detail && plan.costs().size() == 1 && (plan.match() == null || !plan.match().previousMonth())
						&& CostMonitoringLookupAnswers.asksWhyDay(question, folded)) {
					AnswerGuide whyDay = lookupAnswers.whyDay(new CostMonitoringFocus(plan.div(), plan.costs().get(0)),
							question, folded, params, lang, match);
					yield whyDay != null ? whyDay : AnswerGuide.matchOnly(intent, match + "; day=unresolved");
				}
				// Tiền đề sai ("vì sao thấp hơn target" khi thực tế chi nhanh / dự báo vượt): trả lời bằng code
				AnswerGuide premise = wrongPremise(plan, folded, params, lang, intent, match);
				if (premise != null) {
					yield premise;
				}
				// "Vì sao X tệ hơn / tốt hơn Y": so sánh 2 khung kèm kiểm tra tiền đề (template compare)
				if (!detail && plan.frames().size() == 2
						&& (CLAIM_WORSE.matcher(folded).find() || CLAIM_BETTER.matcher(folded).find())) {
					AnswerGuide versus = compareTemplate(plan, folded, params, lang, intent, match);
					if (versus != null) {
						yield versus;
					}
				}
				// "Vì sao X vượt / dự báo vượt / chi nhiều": nguyên nhân tính bằng code (template); câu hỏi thêm về vật tư /
				// Category / tháng trước / Ratio -> LLM với khối KẾT LUẬN như cũ
				if (!detail && (plan.match() == null || !plan.match().previousMonth()) && plan.costs().size() == 1
						&& !containsWord(folded, WHY_LLM_KEYWORDS)) {
					AnswerGuide why = lookupAnswers.why(new CostMonitoringFocus(plan.div(), plan.costs().get(0)), params, lang, match);
					if (why != null) {
						yield why;
					}
				}
				// "So với tháng trước / cùng kỳ, nguyên nhân do đâu": nguyên nhân của mức TĂNG / GIẢM so với cùng kỳ,
				// không phải nguyên nhân dự báo vượt (test 2026-12-16)
				String samePeriod = plan.match() != null && plan.match().previousMonth()
						? samePeriodConclusion(plan, params, lang) : null;
				yield new AnswerGuide(samePeriod != null ? samePeriod : whyConclusion(plan, params, lang),
						false, intent, null, List.of(), samePeriod != null ? match + "; conclusion=same_period" : match);
			}
			case FRAME -> {
				// "X thì sao / thế nào / tình hình X" (không "đánh giá / phân tích", không hỏi vật tư…): tóm tắt tính sẵn
				if (!detail && STATUS_ASK.matcher(folded).find() && !STATUS_LLM.matcher(folded).find()
						&& plan.costs().size() == 1 && !CostMonitoringToolArgs.ALL.equals(plan.div())) {
					AnswerGuide status = lookupAnswers.frameStatus(
							new CostMonitoringFocus(plan.div(), plan.costs().get(0)), params, lang, match);
					if (status != null) {
						yield status;
					}
				}
				yield AnswerGuide.matchOnly(intent, match);
			}
		};
	}

	private static final java.util.regex.Pattern STATUS_ASK = CostMonitoringQuestion.word(
			"thi sao|the nao|ra sao|tinh hinh|on khong|sao roi|how about|what about|how is"
					// test 2026-11-10 ext-51: "đánh giá chart PRESS RM" qua LLM 36 s, kết luận sai tiến độ / ngân sách
					+ "|danh gia|nhan xet|evaluate|assess");
	// Phân tích tự do / so tháng trước / Ratio -> vẫn LLM
	private static final java.util.regex.Pattern STATUS_LLM = CostMonitoringQuestion.word(
			"phan tich|tot khong|thang truoc|cung ky|ratio|analyze|analyse");

	// Lỗi đọc dữ liệu tra cứu -> bỏ qua, đi luồng phân loại intent như cũ
	private AnswerGuide lookup(String question, Map<String, String> params, String lang) {
		try {
			return lookupAnswers.guide(question, params, lang);
		} catch (RuntimeException e) {
			org.slf4j.LoggerFactory.getLogger(CostMonitoringAnswerGuide.class)
					.warn("Assistant: lookup answer failed error={}", e.getClass().getSimpleName());
			return null;
		}
	}

	// Khối KẾT LUẬN (luồng LLM) + câu trả lời template (CostMonitoringAnswerTemplate, không gọi LLM) khi câu hỏi
	// trả lời trọn được bằng kết luận tính sẵn (templateEligible). ChatOrchestrator chỉ dùng template khi
	// assistant.template-answers.enabled = true; tắt thì vẫn dùng khối KẾT LUẬN như trước.
	private AnswerGuide precomputed(Plan plan, String question, String folded, Map<String, String> params, String lang,
									boolean toolsSufficient, String intent, String match) {

		CostMonitoringSnapshot snapshot = loader.load(params);
		List<Frame> frames = frames(plan, snapshot);
		String conclusion = conclusion(plan, snapshot, frames, lang) + worryInstruction(plan, frames, folded, lang);

		if (!toolsSufficient || frames.isEmpty() || !templateEligible(plan, question, folded)) {
			return new AnswerGuide(conclusion, toolsSufficient, intent, null, List.of(), match);
		}

		return new AnswerGuide(conclusion, true, intent,
				CostMonitoringAnswerTemplate.render(plan, snapshot, frames, lang),
				CostMonitoringAnswerTemplate.suggestions(plan, snapshot, frames, lang),
				match);
	}

	// "… có nên lo không": mở đầu bằng mức rủi ro tính sẵn (test 2026-12-16: LLM đẩy lại "do người quản lý quyết định")
	private static final Pattern WORRY_ASK = CostMonitoringQuestion.word(
			"nen lo|phai lo|can lo|dang lo|lo lang|dang ngai|worry|worried|worrying|concern|concerned|concerning");

	private static String worryInstruction(Plan plan, List<Frame> frames, String folded, String lang) {

		if (plan.intent() != ExplainVariancePrefetchRule.Intent.FORECAST_ONE || !WORRY_ASK.matcher(folded).find()) {
			return "";
		}

		List<String> risks = frames.stream().map(f -> f.a().risk()).toList();
		String verdict = risks.contains(CostMonitoringAssessment.RISK_HIGH)
				? t(lang, "Có, cần chú ý (rủi ro cao).", "Yes, it needs attention (high risk).")
				: risks.contains(CostMonitoringAssessment.RISK_WATCH)
				? t(lang, "Chưa vượt nhưng cần theo dõi.", "Not over yet, but it needs watching.")
				: risks.contains(CostMonitoringAssessment.RISK_OK)
				? t(lang, "Hiện chưa cần lo.", "No need to worry for now.") : null;

		return verdict == null ? "" : t(lang,
				" Người dùng hỏi có nên lo không: mở đầu câu trả lời bằng đúng \"" + verdict + "\" (mức rủi ro hệ thống tính), "
						+ "rồi tới câu bắt buộc ở trên. Không viết \"do người quản lý quyết định\".",
				" The user asks whether to worry: open the answer with exactly \"" + verdict + "\" (system risk level), then the "
						+ "mandatory sentence above. Do not write \"it is up to the manager\".");
	}

	// Template chỉ khi khớp CHẮC CHẮN đúng 1 intent template (CostMonitoringIntentClassifier.Result.certain: không có
	// "đánh giá", "so sánh", "tốt", "nên", "tại sao / vì sao", không khớp nhiều intent) và câu hỏi không có ý ngoài kết
	// luận tính sẵn: vật tư / máy / cost center, theo ngày, tháng trước, dự báo 1 bộ phận kèm hỏi khung khác.
	private static boolean templateEligible(Plan plan, String question, String folded) {

		if (plan.match() == null || !plan.match().certain()) {
			return false;
		}

		// Tổng quan + "hôm qua / chủ nhật…": vẫn cho template (guide() ghép phần ngày gần nhất của lookup ANOMALY_TODAY)
		boolean mergedWithLatestDay = plan.intent() == ExplainVariancePrefetchRule.Intent.OVERVIEW
				&& CostMonitoringLookupAnswers.ANOMALY_TODAY.equals(
				CostMonitoringLookupAnswers.kind(question, CostMonitoringIntentClassifier.fold(question)));
		boolean dailyBlocks = DailySeriesPrefetchRule.isDailyQuestion(question) && !mergedWithLatestDay;

		if (containsWord(folded, DETAIL_KEYWORDS)
				|| plan.match().previousMonth()
				|| dailyBlocks) {
			return false;
		}

		return plan.intent() != ExplainVariancePrefetchRule.Intent.FORECAST_ONE
				|| !CostMonitoringQuestion.asksOtherFrames(CostMonitoringQuestion.normalize(question));
	}

	private static boolean containsWord(String folded, List<String> keywords) {
		return keywords.stream().anyMatch(kw ->
				CostMonitoringQuestion.word(java.util.regex.Pattern.quote(kw)).matcher(folded).find());
	}


	// =========================================================
	// SO SÁNH CÁC KHUNG (COMPARE, luồng LLM)
	//
	// Mỗi khung được hỏi 1 dòng: % đã dùng (Actual / Fluct), tiến độ (+ Chi so với tiến độ), dự báo chính so với
	// Fluct / FC (K$ và %), rủi ro. Dòng "Khung tốt hơn theo dự báo chính = …": % Fluct dự báo thấp hơn là tốt hơn;
	// chênh < 1 điểm % -> "tương đương". Tháng đã kết thúc: theo Actual / Fluct.
	// Mọi chênh lệch tính từ số đã làm tròn 1 chữ số.
	// =========================================================

	// detail = true: hỏi vật tư / Category / máy / cost center của các khung -> chỉ thị so danh sách top, không so dự báo
	// why = true (cùng detail): "vì sao A và B chi khác nhau, vật tư khác ra sao" -> trả lời mức chi khác nhau trước, rồi vật tư
	private String compareConclusion(Plan plan, Map<String, String> params, String lang, boolean detail, boolean why) {

		CostMonitoringSnapshot snapshot = loader.load(params);
		boolean closed = snapshot.monthClosed();
		List<Frame> frames = new ArrayList<>();

		for (CostMonitoringFocus f : plan.frames()) {
			CostChartDto chart = snapshot.find(f.div(), f.cost());
			if (chart != null) {
				frames.add(new Frame(f.div() + " " + f.cost(), CostMonitoringAssessment.of(snapshot, chart)));
			}
		}

		if (frames.isEmpty()) {
			return null;
		}

		StringBuilder sb = new StringBuilder();

		sb.append(t(lang, "[KẾT LUẬN – so sánh, hệ thống đã tính sẵn; tháng ", "[CONCLUSION – comparison, precomputed; month "))
				.append(snapshot.month())
				.append(t(lang, ", actual đến ngày ", ", actual up to day ")).append(snapshot.d())
				.append(closed ? t(lang, "; tháng đã kết thúc", "; month closed") : t(lang, "; dự báo: chính", "; forecast: main"))
				.append("]\n");

		for (Frame f : frames) {
			sb.append("- ").append(f.name()).append(": ").append(compareLine(f.a(), closed, lang)).append('\n');
		}

		// Test câu mở 2026-12-23: chỉ so vật tư, không trả lời vì sao mức chi khác nhau
		if (detail && why) {
			return sb.append(t(lang,
					"Chỉ thị: câu hỏi VÌ SAO các khung chi khác nhau. Gọi get_top_items cho TỪNG khung trên (OT không có). Thứ tự: (1) câu "
							+ "đầu trả lời thẳng vì sao mức chi khác nhau, dùng số ở trên: quy mô FC+Inven, % đã dùng so với tiến độ, "
							+ "dự báo; (2) mỗi khung tiền tập trung vào đâu (mục lớn nhất, K$, % của Actual); (3) vật tư khác nhau ra "
							+ "sao: mục có ở cả hai, mục chỉ có ở một khung (trong top N). Không kết luận khung nào tốt hơn; không suy "
							+ "đoán lý do không có số.",
					"Instruction: the question asks WHY the frames spend differently. Call get_top_items for EACH frame above (not OT). "
							+ "Order: (1) first sentence answers why the spending level differs, using the numbers above: FC+Inven size, "
							+ "% used vs pace, forecast; (2) where each frame's money is concentrated (largest entry, K$, % of Actual); "
							+ "(3) how the items differ: entries in both, entries in only one (within top N). Do not conclude which "
							+ "frame is better; do not guess causes without numbers."))
					.toString().trim();
		}

		// Test 2026-12-16: hỏi so sánh vật tư nhưng câu trả lời mở đầu bằng "khung tốt hơn" và lấy vật tư của 1 ngày
		if (detail) {
			return sb.append(t(lang,
					"Chỉ thị: câu hỏi so sánh VẬT TƯ / Category / máy / cost center. Gọi get_top_items cho TỪNG khung trên (OT không "
							+ "có) rồi so: mục lớn nhất của mỗi khung (tên, K$, % của Actual), mục nào có ở cả hai, mục nào chỉ có ở "
							+ "một khung (trong top N). CẤM thay bằng vật tư của ngày chi lớn nhất hay mục tăng so với tháng trước. "
							+ "Không mở đầu bằng khung nào tốt hơn; tình hình chung của khung (các dòng trên) tối đa 1 câu ở cuối.",
					"Instruction: the question compares ITEMS / categories / machines / cost centers. Call get_top_items for EACH "
							+ "frame above (not OT) and compare: largest entries per frame (name, K$, % of Actual), entries in both, "
							+ "entries in only one (within top N). NEVER substitute items of the top spending day or month-on-month "
							+ "increases. Do not open with which frame is better; overall frame status at most 1 closing sentence."))
					.toString().trim();
		}

		sb.append(betterLine(frames, closed, lang)).append('\n');

		sb.append(t(lang,
				"Chỉ thị: so sánh dựa ĐÚNG KẾT LUẬN này (số, dấu); CHỈ nói về các khung trên, không nêu khung / bộ phận khác. "
						+ "\"Tốt hơn\" = dự báo cuối tháng bằng % FC+Inven thấp hơn (tháng đã kết thúc: Actual / FC+Inven thấp hơn); "
						+ "chép nguyên kết luận \"Khung tốt hơn\". Mỗi khung 1 dòng, rồi 1 câu kết. Không bảng.",
				"Instruction: compare EXACTLY from this CONCLUSION (numbers, signs); ONLY discuss the frames above, no other "
						+ "frames / divisions. \"Better\" = lower month-end forecast as % of FC+Inven (month closed: lower Actual / "
						+ "FC+Inven); copy the \"Better frame\" verdict. One line per frame, then 1 closing sentence. No table."));

		return sb.toString().trim();
	}

	// Câu trả lời template cho so sánh 2–3 khung: mỗi khung 1 dòng (như khối KẾT LUẬN, không nhãn rủi ro) + kết luận
	// khung tốt hơn (betterLine). Không áp dụng: hỏi tháng trước / cùng kỳ, nguyên nhân, < 2 hoặc > 3 khung, thiếu khung.
	private static final Pattern COMPARE_LLM = CostMonitoringQuestion.word(
			"vi sao|tai sao|nguyen nhan|ly do|why|cause|reason|nen|should");

	private AnswerGuide compareTemplate(Plan plan, String folded, Map<String, String> params, String lang,
										String intent, String match) {

		// Drawer + "so sánh với MOLD" (câu chỉ nêu 1 khung khác khung đang mở): so khung drawer với khung đó
		// (test 2026-11-11 1303 ext-131: chỉ lấy MOLD T&SL, qua LLM 10 s, sai chính tả "Rủi rò")
		List<CostMonitoringFocus> targets = new ArrayList<>(plan.frames());
		CostMonitoringFocus drawer = CostMonitoringFocus.from(params);
		if (targets.size() == 1 && drawer != null && !targets.contains(drawer)) {
			targets.add(0, drawer);
		}

		// "Vì sao X tệ hơn / tốt hơn Y" (2 khung): template kèm kiểm tra tiền đề (1303 ext-130: LLM 42 s, "108.4% … trong khi
		// MOLD chỉ 118.7%" rồi kết luận PRESS rủi ro hơn – ngược với % Fluct)
		boolean claimWorse = CLAIM_WORSE.matcher(folded).find();
		boolean claimBetter = !claimWorse && CLAIM_BETTER.matcher(folded).find();
		boolean premiseCheck = (claimWorse || claimBetter) && targets.size() == 2;

		if (targets.size() < 2 || targets.size() > 3 || (COMPARE_LLM.matcher(folded).find() && !premiseCheck)
				|| (plan.match() != null && plan.match().previousMonth())) {
			return null;
		}

		CostMonitoringSnapshot snapshot = loader.load(params);
		boolean closed = snapshot.monthClosed();
		List<Frame> frames = new ArrayList<>();

		for (CostMonitoringFocus f : targets) {
			CostChartDto chart = snapshot.find(f.div(), f.cost());
			if (chart == null) {
				return null;
			}
			CostMonitoringAssessment a = CostMonitoringAssessment.of(snapshot, chart);
			if (a.act() == null || a.fluct() == null) {
				return null;
			}
			frames.add(new Frame(f.div() + " " + f.cost(), a));
		}

		StringBuilder sb = new StringBuilder();
		if (premiseCheck) {
			String premise = premiseLine(frames.get(0), frames.get(1), claimWorse, closed, lang);
			if (premise == null) {
				return null;
			}
			sb.append(premise).append("\n\n");
		}

		List<String> names = frames.stream().map(Frame::name).toList();
		sb.append(t(lang, "**So sánh ", "**Comparison: "))
				.append(names.size() == 2 ? String.join(t(lang, " và ", " vs "), names)
						: String.join(", ", names.subList(0, names.size() - 1)) + t(lang, " và ", " and ") + names.get(names.size() - 1))
				.append(closed ? t(lang, "** (tháng đã kết thúc):", "** (month closed):")
						: t(lang, "** (tháng tính đến ngày có actual mới nhất):", "** (month to date):"))
				.append('\n');

		for (Frame f : frames) {
			sb.append("- **").append(f.name()).append("**: ").append(compareLine(f.a(), closed, lang, false)).append('\n');
		}

		sb.append('\n').append("**").append(betterLine(frames, closed, lang).replace(" = ", ": ")).append("**\n\n");
		sb.append("_").append(t(lang, "Số liệu tháng ", "Data for month ")).append(snapshot.month())
				.append(closed ? t(lang, " (đã kết thúc).", " (closed).")
						: t(lang, ", actual đến ngày ", ", actual up to day ") + snapshot.d()
						+ t(lang, "; \"tốt hơn\" = dự báo cuối tháng bằng % FC+Inven thấp hơn.",
						"; \"better\" = lower month-end forecast as % of FC+Inven."))
				.append("_");

		String first = frames.get(0).name();
		return new AnswerGuide(null, false, intent, sb.toString().trim(), List.of(
				t(lang, "Vì sao " + first + " dự báo vượt?", "Why is " + first + " forecast to exceed?"),
				t(lang, "Ngày nào " + first + " chi nhiều nhất?", "Which day did " + first + " spend the most?")),
				match + "; template=compare");
	}

	// "đã dùng 85.3% Fluct; tiến độ: Chi nhanh hơn tiến độ (+3.2 K$); dự báo cuối tháng 231.0 K$ (theo PL) – vượt Fluct
	//  +46.7 K$ (+25.3%), vượt FC +55.8 K$ (+31.8%); rủi ro: Rủi ro cao"
	private static String compareLine(CostMonitoringAssessment a, boolean closed, String lang) {
		return compareLine(a, closed, lang, true);
	}

	// withRisk = false: bỏ nhãn rủi ro (câu trả lời template cho người đọc)
	private static String compareLine(CostMonitoringAssessment a, boolean closed, String lang, boolean withRisk) {

		StringBuilder sb = new StringBuilder();

		sb.append(t(lang, "đã dùng ", "used ")).append(a.usedPct() == null ? CmText.noData(lang) : CmText.pct1(a.usedPct()))
				.append(t(lang, " FC+Inven (Actual ", " of FC+Inven (Actual ")).append(CmText.k1(a.act()))
				.append("; FC+Inven ").append(CmText.k1(a.fluct())).append("; FC ").append(CmText.k1(a.fc())).append(')');

		if (closed) {
			return sb.append("; ").append(CmText.monthResult(a, lang))
					.append("; ").append(CmText.versus("FC", CmText.subR1(a.act(), a.fc()), a.actOverFcPct(), lang))
					.toString();
		}

		// "Đúng tiến độ" (trong dung sai) nhưng chênh khác 0 -> ghi rõ nhanh / chậm, khớp frame_status / trend
		// (1303 ext-125: PRESS RM "Đúng tiến độ (+10.7 K$)" trong khi câu khác ghi "chi nhanh hơn tiến độ")
		Double excess = a.excessVsPace();
		sb.append(t(lang, "; tiến độ: ", "; pace: "));
		if (a.paceStatus() == null) {
			sb.append(CmText.noData(lang));
		} else if (CostMonitoringAssessment.ON_PACE.equals(a.paceStatus()) && excess != null && CmText.r1(excess) != 0) {
			sb.append(excess > 0 ? t(lang, "sát tiến độ, hơi nhanh (", "close to pace, slightly faster (")
							: t(lang, "sát tiến độ, hơi chậm (", "close to pace, slightly slower ("))
					.append(CmText.signedK(excess)).append(')');
		} else {
			String pace = CmText.pace(a.paceStatus(), lang);
			sb.append(Character.toLowerCase(pace.charAt(0))).append(pace.substring(1));
			if (excess != null) {
				sb.append(" (").append(t(lang, "so với tiến độ ", "vs pace ")).append(CmText.signedK(excess)).append(')');
			}
		}

		if (a.estimateEom() == null) {
			sb.append(t(lang, "; dự báo: chưa có", "; forecast: none"));
		} else {
			String base = CmText.forecastBase(a.estimateBase(), lang);
			sb.append(t(lang, "; dự báo cuối tháng ", "; month-end forecast ")).append(CmText.k1(a.estimateEom()))
					.append(base.isEmpty() ? "" : " (" + base + ")")
					.append(" – ").append(CmText.versus("FC+Inven", a.estimateOver(), a.estimateOverPct(), lang))
					.append(", ").append(CmText.versus("FC", a.estimateOverFc(), a.estimateOverFcPct(), lang));
		}

		if (!withRisk) {
			return sb.toString();
		}

		return sb.append(t(lang, "; rủi ro: ", "; risk: "))
				.append(a.risk() == null ? CmText.noData(lang) : CmText.risk(a.risk(), lang)).toString();
	}

	// "Khung tốt hơn theo dự báo chính = MOLD T&SL (bằng 92.1% Fluct, thấp hơn PRESS T&SL 33.2 điểm %)"
	// / "= tương đương PRESS T&SL và MOLD T&SL (chênh 0.4 điểm %)"
	private static String betterLine(List<Frame> frames, boolean closed, String lang) {

		String label = closed
				? t(lang, "Khung tốt hơn theo Actual / FC+Inven (tháng đã kết thúc) = ",
				"Better frame by Actual / FC+Inven (month closed) = ")
				: t(lang, "Khung tốt hơn theo dự báo chính = ", "Better frame by main forecast = ");

		List<Frame> ranked = frames.stream()
				.filter(f -> comparePct(f.a(), closed) != null)
				.sorted(Comparator.comparing((Frame f) -> comparePct(f.a(), closed)))
				.toList();

		if (ranked.size() < 2) {
			return label + t(lang, "chưa đủ dữ liệu để so sánh", "not enough data to compare");
		}

		Frame best = ranked.get(0);
		Frame second = ranked.get(1);
		double diff = CmText.r1(comparePct(second.a(), closed) - comparePct(best.a(), closed));

		if (diff < COMPARE_EQUAL_POINTS) {
			return label + t(lang, "tương đương ", "equivalent: ") + best.name() + t(lang, " và ", " and ") + second.name()
					+ " (" + CmText.pct1(comparePct(best.a(), closed)) + " / " + CmText.pct1(comparePct(second.a(), closed))
					+ t(lang, " FC+Inven, chênh ", " of FC+Inven, gap ") + String.format(Locale.ROOT, "%.1f", diff)
					+ t(lang, " điểm %)", " pts)");
		}

		return label + best.name() + " (" + t(lang, "bằng ", "at ") + CmText.pct1(comparePct(best.a(), closed))
				+ t(lang, " FC+Inven, thấp hơn ", " of FC+Inven, lower than ") + second.name() + " "
				+ String.format(Locale.ROOT, "%.1f", diff) + t(lang, " điểm %)", " pts)");
	}

	private static final Pattern CLAIM_WORSE = CostMonitoringQuestion.word(
			"te hon|kem hon|xau hon|toi hon|nguy hon|rui ro hon|worse|riskier");
	private static final Pattern CLAIM_BETTER = CostMonitoringQuestion.word(
			"tot hon|on hon|it rui ro hon|better|safer");

	// Câu đầu cho "vì sao X tệ hơn / tốt hơn Y": đúng / sai theo % Fluct (cùng tiêu chí betterLine); kèm K$ vượt nếu
	// 2 tiêu chí cho kết quả ngược nhau (target lớn thì K$ vượt lớn dù % thấp). null = thiếu số -> LLM.
	private static String premiseLine(Frame x, Frame y, boolean claimWorse, boolean closed, String lang) {

		Double px = comparePct(x.a(), closed);
		Double py = comparePct(y.a(), closed);
		if (px == null || py == null) {
			return null;
		}

		String criterion = closed ? t(lang, "Actual / FC+Inven (tháng đã kết thúc)", "Actual / FC+Inven (month closed)")
				: t(lang, "dự báo cuối tháng / FC+Inven", "month-end forecast / FC+Inven");
		String pcts = " (" + CmText.pct1(px) + t(lang, " so với ", " vs ") + CmText.pct1(py) + t(lang, " FC+Inven)", " of FC+Inven)");
		double diff = CmText.r1(Math.abs(px - py));

		StringBuilder sb = new StringBuilder();

		if (diff < COMPARE_EQUAL_POINTS) {
			sb.append(t(lang, "**Theo " + criterion + ", " + x.name() + " và " + y.name() + " tương đương**",
					"**By " + criterion + ", " + x.name() + " and " + y.name() + " are about the same**")).append(pcts).append('.');
		} else {
			boolean xWorse = px > py;
			boolean holds = claimWorse == xWorse;
			String verdict = xWorse ? t(lang, " tệ hơn ", " is worse than ") : t(lang, " tốt hơn ", " is better than ");
			sb.append(holds ? t(lang, "Theo " + criterion + ", ", "By " + criterion + ", ")
							: t(lang, "**Tiền đề chưa đúng:** theo " + criterion + ", ", "**The premise does not hold:** by " + criterion + ", "))
					.append("**").append(x.name()).append(verdict).append(y.name()).append("**").append(pcts).append('.');
		}

		// K$ vượt (dự báo / Actual so với Fluct) – ghi khi xếp ngược với % Fluct
		Double ox = closed ? CmText.subR1(x.a().act(), x.a().fluct()) : CmText.r1(x.a().estimateOver());
		Double oy = closed ? CmText.subR1(y.a().act(), y.a().fluct()) : CmText.r1(y.a().estimateOver());
		if (ox != null && oy != null && diff >= COMPARE_EQUAL_POINTS && (ox > oy) != (px > py) && !ox.equals(oy)) {
			Frame bigK = ox > oy ? x : y;
			Frame smallK = bigK == x ? y : x;
			sb.append(t(lang, " Nếu xét theo K$ vượt FC+Inven thì ", " By K$ above FC+Inven, "))
					.append(bigK.name()).append(t(lang, " lớn hơn (", " is larger ("))
					.append(CmText.signedK(bigK == x ? ox : oy)).append(t(lang, " so với ", " vs "))
					.append(CmText.signedK(bigK == x ? oy : ox)).append(t(lang, ") vì target lớn hơn (FC+Inven ", ") because its target is larger (FC+Inven "))
					.append(CmText.k1(bigK.a().fluct())).append(t(lang, " so với ", " vs ")).append(CmText.k1(smallK.a().fluct()))
					.append(").");
		}

		// Yếu tố (tháng đang diễn ra): chi so với tiến độ và Fluct so với FC của từng khung, theo % Fluct để so được
		// giữa 2 khung có target khác nhau (test 2026-11-18 ext-130: chỉ nêu kết luận, không nêu vì sao)
		if (!closed) {
			String fx = factorText(x, lang);
			String fy = factorText(y, lang);
			if (fx != null && fy != null) {
				sb.append('\n').append(t(lang, "**Yếu tố (hệ thống tính):**", "**Factors (system-computed):**"))
						.append("\n- ").append(fx).append("\n- ").append(fy);
			}
		}

		return sb.toString();
	}

	// "PRESS T&SL: chi so với tiến độ +32.8 K$ (21.4% Fluct); Fluct so với FC -21.8 K$ (target bị hạ)"; thiếu số -> null
	private static String factorText(Frame f, String lang) {

		CostMonitoringAssessment a = f.a();
		Double pace = CmText.r1(a.excessVsPace());
		Double fluct = CmText.r1(a.fluct());
		if (pace == null || fluct == null || fluct == 0) {
			return null;
		}

		StringBuilder sb = new StringBuilder(f.name()).append(t(lang, ": chi so với tiến độ ", ": spending vs pace "))
				.append(CmText.signedK(pace)).append(" (").append(CmText.signedPct1(CmText.r1(pace / fluct * 100)))
				.append(t(lang, " FC+Inven)", " of FC+Inven)"));

		Double vsFc = CmText.subR1(a.fluct(), a.fc());
		if (vsFc != null && Math.round(vsFc * 10) != 0) {
			sb.append(t(lang, "; FC+Inven so với FC ", "; FC+Inven vs FC ")).append(CmText.signedK(vsFc))
					.append(vsFc < 0 ? t(lang, " (target bị hạ)", " (target cut)") : t(lang, " (target được nâng)", " (target raised)"));
		}

		return sb.toString();
	}

	// % Fluct dùng để so (làm tròn 1 chữ số): dự báo chính; tháng đã kết thúc: Actual / Fluct
	private static Double comparePct(CostMonitoringAssessment a, boolean closed) {
		return CmText.r1(closed ? a.usedPct() : a.estimatePctOfFluct());
	}


	// =========================================================
	// "VÌ SAO VƯỢT" (1 khung): nguồn nguyên nhân hợp lệ + Ratio đúng chiều
	//   Chưa vượt Fluct : Chi vượt tiến độ (excessVsPace)
	//   Đã vượt Fluct   : Phần vượt Fluct = Target bị hạ (FC − Fluct) + Chi vượt FC (Actual − FC)
	//   Fluct so với FC : Fluct > FC (Ratio dương, target được nâng) -> GIẢM khả năng vượt, KHÔNG phải nguyên nhân;
	//                     Fluct < FC (Ratio âm, target bị hạ) -> góp phần vào phần vượt Fluct
	// =========================================================

	// "Vì sao … thấp hơn target / chi ít" mà thực tế chi nhanh hơn tiến độ / dự báo vượt / đã vượt, hoặc
	// "vì sao … vượt / cao" mà thực tế trong tiến độ, dự báo trong Fluct và FC -> nói rõ tiền đề không đúng (template).
	// Audit 2026-11-10: "Vì sao GUIDE RM thấp hơn target?" -> LLM giải thích theo Fluct < FC dù GUIDE RM dự báo vượt.
	private static final Pattern PREMISE_LOW = CostMonitoringQuestion.word(
			"thap hon|chi it|it hon|duoi target|duoi fluct|duoi fc|tiet kiem|lower|below|under target|under budget");
	private static final Pattern PREMISE_HIGH = CostMonitoringQuestion.word(
			"vuot|cao hon|nhieu hon|qua tay|over|exceed|exceeds|exceeded|above|higher");

	private AnswerGuide wrongPremise(Plan plan, String folded, Map<String, String> params, String lang,
									 String intent, String match) {

		boolean low = PREMISE_LOW.matcher(folded).find();
		boolean high = PREMISE_HIGH.matcher(folded).find();

		if (low == high || plan.costs().size() != 1) {
			return null;
		}

		CostMonitoringSnapshot snapshot = loader.load(params);
		String cost = plan.costs().get(0);
		CostChartDto chart = snapshot.find(plan.div(), cost);

		if (chart == null || snapshot.monthClosed()) {
			return null;
		}

		CostMonitoringAssessment a = CostMonitoringAssessment.of(snapshot, chart);

		if (a.act() == null || a.fluct() == null) {
			return null;
		}

		boolean aheadOfPace = positive(a.excessVsPace());
		boolean overSignal = a.alreadyOver() || a.estimateWillExceed() || aheadOfPace;
		boolean fcOver = positive(a.estimateOverFc());

		if (low ? !overSignal : (overSignal || fcOver)) {
			return null;
		}

		String name = plan.div() + " " + cost;
		StringBuilder sb = new StringBuilder("**").append(name).append("** ")
				.append(low
						? t(lang, "thực tế **không thấp hơn** target", "is actually **not below** target")
						: t(lang, "thực tế **không vượt** target", "is actually **not above** target"))
				.append(":\n");

		sb.append("- Actual ").append(CmText.k1(a.act()));
		if (a.excessVsPace() != null) {
			sb.append(t(lang, ", so với tiến độ (FC+Inven × ngày làm việc đã qua / ngày làm việc cả tháng) ", ", vs pace (FC+Inven × working days elapsed / working days in month) "))
					.append(CmText.signedK(a.excessVsPace(),
							t(lang, "chi nhanh hơn tiến độ", "ahead of pace"),
							t(lang, "chi chậm hơn tiến độ", "behind pace")));
		}
		if (a.alreadyOver()) {
			sb.append(t(lang, "; đã vượt FC+Inven ", "; already above FC+Inven "))
					.append(CmText.signedK(CmText.subR1(a.act(), a.fluct())));
		}
		sb.append('\n');

		appendOne(sb, List.of(new Frame(name, a)), false, lang);

		if (positive(CmText.subR1(a.fc(), a.fluct()))) {
			sb.append('\n').append(t(lang, "FC+Inven thấp hơn FC ", "FC+Inven is below FC "))
					.append(CmText.signedK(CmText.subR1(a.fluct(), a.fc())))
					.append(t(lang, " (Ratio âm, target bị hạ) – đây là mức target, không có nghĩa là chi thấp hơn target.",
							" (negative Ratio, target cut) – this is the target level, not lower spending."));
		}

		sb.append("\n\n_").append(t(lang, "Số liệu tháng ", "Data for month ")).append(snapshot.month())
				.append(t(lang, ", actual đến ngày ", ", actual up to day ")).append(snapshot.d()).append("._");

		List<String> suggestions = low
				? List.of(t(lang, "Vì sao " + name + " dự báo vượt?", "Why is " + name + " forecast to exceed?"),
				t(lang, "Ngày nào " + name + " chi nhiều nhất?", "Which day did " + name + " spend the most?"))
				: List.of(t(lang, "Cứ chi như vậy thì " + name + " có vượt FC không?",
				"If spending continues like this, will " + name + " exceed FC?"));

		return new AnswerGuide(null, false, intent + "_premise", sb.toString().trim(), suggestions,
				match + "; premise=" + (low ? "low" : "high") + "_mismatch");
	}

	// "Vì sao khác / nguyên nhân so với tháng trước" (1 khung): chênh Actual cùng kỳ tính sẵn (cùng cách ComparePreviousMonthTool)
	// + chỉ thị nêu nguyên nhân CÙNG CHIỀU với mức chênh trước. Thiếu số 1 trong 2 tháng / lỗi đọc -> null (whyConclusion).
	private String samePeriodConclusion(Plan plan, Map<String, String> params, String lang) {

		CostMonitoringSnapshot current = loader.load(params);
		String cost = plan.costs().get(0);
		CostChartDto cur = current.find(plan.div(), cost);

		if (cur == null) {
			return null;
		}

		CostMonitoringSnapshot previous;
		try {
			previous = loader.load(current.month().minusMonths(1).toString(), null);
		} catch (RuntimeException e) {
			org.slf4j.LoggerFactory.getLogger(CostMonitoringAnswerGuide.class)
					.warn("Assistant: previous month snapshot failed error={}", e.getClass().getSimpleName());
			return null;
		}

		CostChartDto prev = previous.find(plan.div(), cost);

		if (prev == null) {
			return null;
		}

		int last = current.lastActualDay(cur);
		int d = last > 0 ? Math.min(last, current.d()) : current.d();
		int prevDay = Math.min(d, previous.n());

		Double curAct = CmText.r1(current.actAt(cur, d));
		Double prevAct = CmText.r1(previous.actAt(prev, prevDay));
		Double diff = CmText.subR1(curAct, prevAct);

		if (diff == null) {
			return null;
		}

		CostMonitoringAssessment a = CostMonitoringAssessment.of(current, cur);
		Double curFluct = CostMonitoringSnapshot.fluct(cur);
		Double prevFluct = CostMonitoringSnapshot.fluct(prev);
		boolean up = diff > 0;
		boolean down = diff < 0;

		StringBuilder sb = new StringBuilder();

		sb.append(t(lang, "[KẾT LUẬN – so với cùng kỳ tháng trước, hệ thống đã tính sẵn; ",
						"[CONCLUSION – vs same period last month, precomputed; "))
				.append(plan.div()).append(' ').append(cost)
				.append(t(lang, "; kỳ so sánh ", "; compared period "))
				.append(ComparePreviousMonthTool.period(current, d, previous, prevDay)).append("]\n");

		sb.append(t(lang, "- Actual cùng kỳ: ", "- Actual same period: ")).append(CmText.k1(curAct))
				.append(t(lang, " so với ", " vs ")).append(CmText.k1(prevAct))
				.append(" = ").append(CmText.signedK(diff))
				.append(prevAct > 0 ? " (" + CmText.signedPct1(CmText.r1(diff / prevAct * 100)) + ")" : "")
				.append(up ? t(lang, " – tháng này chi NHIỀU hơn", " – spending is HIGHER this month")
						: down ? t(lang, " – tháng này chi ÍT hơn", " – spending is LOWER this month")
						: t(lang, " – bằng nhau", " – equal")).append('\n');

		sb.append("- FC: ").append(CmText.k1(cur.fcTgt())).append(t(lang, " so với ", " vs ")).append(CmText.k1(prev.fcTgt()))
				.append(" = ").append(CmText.signedK(CmText.subR1(cur.fcTgt(), prev.fcTgt())))
				.append("; FC+Inven: ").append(CmText.k1(curFluct)).append(t(lang, " so với ", " vs ")).append(CmText.k1(prevFluct))
				.append(" = ").append(CmText.signedK(CmText.subR1(curFluct, prevFluct)))
				.append(t(lang, " (target, không phải nguyên nhân chi tăng / giảm)",
						" (targets, not a cause of higher / lower spending)")).append('\n');

		if (current.monthClosed()) {
			sb.append(t(lang, "- Kết quả tháng này: ", "- This month result: ")).append(CmText.monthResult(a, lang)).append('\n');
		} else {
			sb.append(t(lang, "- Dự báo tháng này: ", "- This month forecast: ")).append(CmText.estimateBrief(a, lang)).append('\n');
		}

		String changes = samePeriodChanges(current, cur, plan.div(), cost, lang);
		sb.append(changes);

		String first = up
				? t(lang, "\"[Category tăng mạnh nhất]\" / \"[Vật tư tăng mạnh nhất]\"", "\"rising most\" categories / items")
				: t(lang, "\"[Category giảm mạnh nhất]\" / \"[Vật tư giảm mạnh nhất]\"", "\"falling most\" categories / items");
		String second = up
				? t(lang, "\"giảm mạnh nhất\"", "\"falling most\"")
				: t(lang, "\"tăng mạnh nhất\"", "\"rising most\"");

		sb.append(t(lang, "Chỉ thị: câu hỏi về nguyên nhân CHÊNH SO VỚI CÙNG KỲ, không phải nguyên nhân dự báo vượt. Thứ tự: "
						+ "(1) câu đầu nêu chênh Actual cùng kỳ ở trên (số, dấu, tăng / giảm); ",
				"Instruction: the question is about the cause of the CHANGE VS THE SAME PERIOD, not of the forecast excess. Order: "
						+ "(1) first sentence: the same-period Actual change above (number, sign, direction); "));

		if ("OT".equals(cost)) {
			sb.append(t(lang, "(2) OT không có vật tư / Category / số người / giờ làm: nói rõ chưa có dữ liệu để biết nguyên nhân, "
							+ "chỉ nêu các ngày chi lớn; ",
					"(2) OT has no items / categories / headcount / hours: say the data cannot show the cause, only list large days; "));
		} else if (up || down) {
			sb.append(t(lang, "(2) 2–3 mục CÙNG CHIỀU, lấy từ ", "(2) 2–3 entries in the SAME direction, from ")).append(first)
					.append(changes.isEmpty() ? t(lang, " của explain_variance", " in explain_variance")
							: t(lang, " ở trên", " above"))
					.append(t(lang, ", kèm chênh K$ có dấu; (3) rồi 1–2 mục ngược chiều (",
							", with signed K$ change; (3) then 1–2 offsetting entries ("))
					.append(second)
					.append(t(lang, "), nói rõ là phần bù lại. Category / vật tư chỉ gồm chi phí trực tiếp nên cộng lại không bằng chênh "
									+ "Actual; không tự cộng; ",
							"), stated as offsetting. Categories / items cover direct cost only, so they do not add up to the Actual "
									+ "change; do not sum them; "));
		} else {
			sb.append(t(lang, "(2) nói tổng không đổi, nêu mục tăng và mục giảm mạnh nhất bù nhau; ",
					"(2) say the total is unchanged and name the largest rising and falling entries; "));
		}

		sb.append(t(lang, "cuối cùng tối đa 1 câu về dự báo tháng này. Câu đầu luôn có tên khung. ",
				"finally at most 1 sentence on this month's forecast. The first sentence always names the frame. "));

		// Nguyên nhân người dùng nêu sẵn: khoản không thuộc loại chi phí này -> trả lời "Không" (eval 2026-12-22 #125:
		// "có phải do tăng lương không" về T&SL -> "không thể xác nhận hay bác bỏ")
		if (!"OT".equals(cost)) {
			sb.append(t(lang, "Người dùng hỏi có phải do 1 khoản KHÔNG nằm trong " + cost + " (lương, tăng ca, sửa chữa…): mở đầu \"Không, vì "
							+ cost + " chỉ gồm " + costScope(cost, lang) + "\", rồi nêu chênh cùng kỳ và nguyên nhân có số. ",
					"If the user asks whether it is due to something NOT included in " + cost + " (wages, overtime, repairs…): open with \"No, "
							+ cost + " only covers " + costScope(cost, lang) + "\", then the same-period change and the causes with numbers. "));
		}
		sb.append(t(lang, "Nguyên nhân có thể ảnh hưởng nhưng không có dữ liệu (vd sản lượng"
						+ ("OT".equals(cost) ? ", đơn giá lương, số người" : "") + "): nói rõ chưa có dữ liệu để kết luận. Đã đủ số so sánh, "
						+ "không cần gọi compare_previous_month.",
				"A cause that could matter but has no data (e.g. output" + ("OT".equals(cost) ? ", wage rate, headcount" : "")
						+ "): say there is no data to conclude. The comparison numbers are complete; no need to call "
						+ "compare_previous_month."));

		return sb.toString().trim();
	}

	private static String costScope(String cost, String lang) {
		return "RM".equals(cost) ? t(lang, "nguyên vật liệu", "raw material")
				: t(lang, "dụng cụ và vật tư tiêu hao", "tools and consumables");
	}

	// Lỗi đọc chi tiết -> "" (LLM dùng explain_variance như cũ)
	private String samePeriodChanges(CostMonitoringSnapshot snapshot, CostChartDto chart, String div, String cost, String lang) {
		try {
			return explainVariance.samePeriodChanges(snapshot, chart, div, cost, lang);
		} catch (RuntimeException e) {
			org.slf4j.LoggerFactory.getLogger(CostMonitoringAnswerGuide.class)
					.warn("Assistant: same period changes failed error={}", e.getClass().getSimpleName());
			return "";
		}
	}

	private String whyConclusion(Plan plan, Map<String, String> params, String lang) {

		CostMonitoringSnapshot snapshot = loader.load(params);
		String cost = plan.costs().get(0);
		CostChartDto chart = snapshot.find(plan.div(), cost);

		if (chart == null) {
			return null;
		}

		CostMonitoringAssessment a = CostMonitoringAssessment.of(snapshot, chart);
		String name = plan.div() + " " + cost;

		if (a.act() == null || a.fluct() == null) {
			return null;
		}

		StringBuilder sb = new StringBuilder();

		sb.append(t(lang, "[KẾT LUẬN – nguyên nhân, hệ thống đã tính sẵn; ", "[CONCLUSION – causes, precomputed; "))
				.append(name).append(t(lang, "; tháng ", "; month ")).append(snapshot.month())
				.append(t(lang, ", actual đến ngày ", ", actual up to day ")).append(snapshot.d()).append("]\n");

		sb.append("- ").append(CmText.mode(a.mode(), lang))
				.append(": Actual ").append(CmText.k1(a.act()))
				.append("; FC+Inven ").append(CmText.k1(a.fluct()))
				.append("; FC ").append(CmText.k1(a.fc())).append('\n');

		if (a.alreadyOver()) {
			sb.append(t(lang, "- Phần vượt FC+Inven ", "- Excess over FC+Inven ")).append(CmText.signedK(CmText.subR1(a.act(), a.fluct())))
					.append(t(lang, " = Target bị hạ (FC − FC+Inven) ", " = Target cut (FC − FC+Inven) "))
					.append(CmText.signedK(CmText.subR1(a.fc(), a.fluct())))
					.append(t(lang, " + Chi vượt FC (Actual − FC) ", " + Spending above FC (Actual − FC) "))
					.append(CmText.signedK(CmText.subR1(a.act(), a.fc()))).append('\n');
		} else if (a.excessVsPace() != null) {
			String cause = CmText.overCause(a, lang);
			if (cause != null) {
				sb.append(t(lang, "- Nguyên nhân phần dự báo vượt FC+Inven ", "- Cause of the forecast excess over FC+Inven "))
						.append(CmText.signedK(a.estimateOver())).append(": ").append(cause).append('\n');
			}
			sb.append(t(lang, "- Chi vượt tiến độ (Actual − FC+Inven × ngày làm việc đã qua / ngày làm việc cả tháng) ",
							"- Spending ahead of pace (Actual − FC+Inven × working days elapsed / working days in month) "))
					.append(CmText.signedK(a.excessVsPace()))
					.append(positive(a.excessVsPace())
							? t(lang, " (chi nhiều hơn tiến độ tính theo FC+Inven)", " (spending faster than the FC+Inven pace)")
							: t(lang, " (chi trong tiến độ)", " (within pace)"))
					.append('\n');
			Double vsFcPace = CmText.subR1(a.act(), CostMonitoringAssessment.paceTarget(a.fc(), a.pace()));
			if (vsFcPace != null) {
				sb.append(t(lang, "- Chi so với tiến độ FC (chưa tính target bị hạ) ", "- Spending vs FC pace (before the target cut) "))
						.append(CmText.signedK(vsFcPace)).append('\n');
			}
		}

		Double fluctVsFc = CmText.subR1(a.fluct(), a.fc());

		if (positive(fluctVsFc)) {
			sb.append(t(lang, "- FC+Inven cao hơn FC ", "- FC+Inven above FC ")).append(CmText.signedK(fluctVsFc))
					.append(t(lang,
							" (Ratio dương, target được nâng): làm GIẢM khả năng vượt, KHÔNG phải nguyên nhân vượt.\n",
							" (positive Ratio, target raised): REDUCES the chance of exceeding, NOT a cause.\n"));
		} else if (fluctVsFc != null && Math.round(fluctVsFc * 10) < 0) {
			sb.append(t(lang, "- FC+Inven thấp hơn FC ", "- FC+Inven below FC ")).append(CmText.signedK(fluctVsFc))
					.append(t(lang,
							" (Ratio âm, target bị hạ): góp phần làm vượt FC+Inven.\n",
							" (negative Ratio, target cut): contributes to exceeding FC+Inven.\n"));
		}

		sb.append(t(lang,
				"Chỉ thị: có dòng \"Nguyên nhân phần dự báo vượt\" thì câu đầu nêu đúng nguyên nhân đó, chi vượt tiến độ chỉ là biểu hiện. "
						+ "Nguyên nhân CHỈ lấy từ (1) chi vượt tiến độ / chi vượt FC / target bị hạ ở trên và (2) ngày, vật tư chi "
						+ "lớn trong kết quả explain_variance ([3 ngày chi lớn nhất], [Vật tư xuất ngày …], [Khoản lớn bất "
						+ "thường], vật tư / Category tăng mạnh nhất) kèm số. CẤM nêu Ratio dương / FC+Inven cao hơn FC là nguyên "
						+ "nhân vượt. Không suy luận về máy, phân bổ, hiệu suất.",
				"Instruction: if there is a \"Cause of the forecast excess\" line, open with exactly that cause; spending ahead of "
						+ "pace is only a symptom. Causes ONLY from (1) spending ahead of pace / above FC / target cut above and (2) large days and "
						+ "items in the explain_variance result, with numbers. NEVER cite a positive Ratio / FC+Inven above FC as a "
						+ "cause. Do not speculate about machines, allocation, efficiency."));

		return sb.toString().trim();
	}


	// =========================================================
	// KHỐI KẾT LUẬN
	// =========================================================

	record Frame(String name, CostMonitoringAssessment a) {
	}

	// Các khung của câu hỏi (dùng chung khối KẾT LUẬN và template), sắp xếp: tháng đã kết thúc theo Actual / Fluct;
	// "cứ chi như vậy" theo % Fluct dự báo theo tốc độ chi hiện tại; còn lại theo % Fluct dự báo chính (giảm dần)
	static List<Frame> frames(Plan plan, CostMonitoringSnapshot snapshot) {

		boolean one = plan.intent() == ExplainVariancePrefetchRule.Intent.FORECAST_ONE;
		List<String> divs = one ? List.of(plan.div()) : CostMonitoringSnapshot.DIVS;
		List<Frame> frames = new ArrayList<>();

		for (String cost : plan.costs()) {
			for (String div : divs) {
				CostChartDto chart = snapshot.find(div, cost);
				if (chart != null) {
					frames.add(new Frame(div + " " + cost, CostMonitoringAssessment.of(snapshot, chart)));
				}
			}
		}

		frames.sort(snapshot.monthClosed()
				? Comparator.comparing((Frame f) -> f.a().pct(), Comparator.nullsLast(Comparator.reverseOrder()))
				: Comparator.comparing(Frame::a, plan.atCurrentRate()
				? CostMonitoringAssessment.BY_PROJECTED_PCT_DESC
				: CostMonitoringAssessment.BY_ESTIMATE_PCT_DESC));

		return frames;
	}

	private String conclusion(Plan plan, CostMonitoringSnapshot snapshot, List<Frame> frames, String lang) {

		boolean closed = snapshot.monthClosed();
		boolean currentRate = plan.atCurrentRate();
		boolean ranking = plan.intent() == ExplainVariancePrefetchRule.Intent.RANKING;
		boolean one = plan.intent() == ExplainVariancePrefetchRule.Intent.FORECAST_ONE;

		StringBuilder sb = new StringBuilder();

		sb.append(t(lang, "[KẾT LUẬN – hệ thống đã tính sẵn", "[CONCLUSION – precomputed by the system"))
				.append(t(lang, "; tháng ", "; month ")).append(snapshot.month())
				.append(t(lang, ", actual đến ngày ", ", actual up to day ")).append(snapshot.d())
				.append(t(lang, "; loại chi phí: ", "; cost types: ")).append(String.join(", ", plan.costs()))
				.append(closed ? "" : currentRate
						? t(lang, "; dự báo: theo tốc độ chi hiện tại", "; forecast: at current spending rate")
						: t(lang, "; dự báo: chính", "; forecast: main") + baseLabel(frames, lang))
				.append("]\n");

		int groups;

		if (closed) {
			groups = 0;
		} else if (one) {
			appendOne(sb, frames, currentRate, lang);
			groups = 1;
		} else if (ranking) {
			appendRanking(sb, frames, lang, false);
			appendTopByAmount(sb, frames, lang);
			groups = 1;
		} else if (currentRate) {
			groups = appendProjectedGroups(sb, frames, lang, false);
		} else {
			groups = appendEstimateGroups(sb, frames, lang, false);
		}

		if (closed && ranking) {
			appendClosedRanking(sb, frames, lang, false);
			groups++;
		}

		// 1 khung, tháng đang diễn ra: "đã vượt" đã ghi ngay trong dòng của khung (appendOne)
		if ((!one || closed) && appendAlreadyOver(sb, frames, closed, currentRate, lang, false)) {
			groups++;
		}

		// 1 khung: đã ghi trong dòng của khung (appendOne)
		if (!one && appendNearlyUsedUp(sb, frames, lang, false)) {
			groups++;
		}

		// Mọi nhóm rỗng: 1 dòng khẳng định (không liệt kê nhóm rỗng)
		if (groups == 0) {
			sb.append(closed
					? t(lang, "Mọi khung: kết quả tháng trong FC+Inven.\n", "All frames: month result within FC+Inven.\n")
					: t(lang,
					"Mọi khung: dự báo cuối tháng trong FC+Inven và FC; Actual trong FC+Inven.\n",
					"All frames: month-end forecast within FC+Inven and FC; Actual within FC+Inven.\n"));
		}

		sb.append(instruction(frames, closed, ranking, one, currentRate, lang));

		return sb.toString().trim();
	}

	// Dự báo CHÍNH: (a) dự báo vượt Fluct, (a2) vượt FC nhưng trong Fluct, (r) chỉ vượt theo tốc độ chi hiện tại.
	// Khung đã vượt thực tế thuộc (b), không lặp ở đây. Trả về số nhóm đã ghi.
	// md: tiêu đề nhóm dạng markdown (câu trả lời template); false: dạng khối KẾT LUẬN
	static int appendEstimateGroups(StringBuilder sb, List<Frame> frames, String lang, boolean md) {

		List<Frame> willExceed = new ArrayList<>();
		List<Frame> overFcOnly = new ArrayList<>();
		List<Frame> rateOnly = new ArrayList<>();

		for (Frame f : frames) {

			String status = f.a().mainStatus();

			if (CostChartForecastDto.STATUS_WILL_EXCEED.equals(status)) {
				willExceed.add(f);
			} else if (CostChartForecastDto.STATUS_WITHIN.equals(status)) {
				if (positive(f.a().estimateOverFc())) {
					overFcOnly.add(f);
				} else if (positive(f.a().projectedOver())) {
					rateOnly.add(f);
				}
			}
		}

		int groups = 0;

		if (!willExceed.isEmpty()) {
			// md (template): tiêu đề ngắn, không in hoa; cơ sở dự báo (PL / nhịp Fluct) ghi ở dòng cuối
			appendEstimateGroup(sb, md
					? t(lang, "Dự báo vượt FC+Inven, chưa vượt thực tế", "Forecast above FC+Inven, not over yet")
					: t(lang,
					"Dự báo cuối tháng VƯỢT FC+Inven, chưa vượt thực tế (chính)" + baseLabel(willExceed, lang),
					"Month-end forecast ABOVE FC+Inven, not over yet (main)" + baseLabel(willExceed, lang)), willExceed, lang, md);
			groups++;
		}

		if (!overFcOnly.isEmpty()) {
			appendEstimateGroup(sb, md
					? t(lang, "Dự báo vượt FC nhưng trong FC+Inven", "Forecast above FC but within FC+Inven")
					: t(lang,
					"Dự báo VƯỢT FC nhưng vẫn trong FC+Inven (chính)",
					"Forecast ABOVE FC but within FC+Inven (main)"), overFcOnly, lang, md);
			groups++;
		}

		if (!rateOnly.isEmpty()) {
			title(sb, md
					? t(lang, "Theo tốc độ hiện tại thì vượt (tham khảo)", "Above at the current rate (reference)")
					: t(lang,
					"Trong FC+Inven theo dự báo chính, nhưng theo tốc độ chi hiện tại thì vượt (tham khảo)",
					"Within FC+Inven by main forecast, but above at current spending rate (reference)"),
					rateOnly.size(), lang, md);
			for (Frame f : rateOnly) {
				sb.append("- ").append(f.name()).append(": ").append(CmText.estimateBrief(f.a(), lang))
						.append("; ").append(CmText.projectedNote(f.a(), lang)).append('\n');
			}
			groups++;
		}

		return groups;
	}

	// Tiêu đề nhóm "Tiêu đề (N khung):" (count null -> không ghi số khung);
	// md: dòng trống trước + in đậm (câu trả lời template)
	static void title(StringBuilder sb, String text, Integer count, String lang, boolean md) {

		String s = text + (count == null ? "" : " (" + count + t(lang, " khung", " frames") + ")") + ":";

		if (md) {
			sb.append("\n**").append(s).append("**\n");
		} else {
			sb.append(s).append('\n');
		}
	}

	private static void appendEstimateGroup(StringBuilder sb, String title, List<Frame> list, String lang, boolean md) {

		title(sb, title, list.size(), lang, md);

		for (Frame f : list) {
			sb.append("- ").append(f.name()).append(": ").append(CmText.estimateBrief(f.a(), lang))
					.append(disagreeNote(f.a(), lang)).append('\n');
		}
	}

	// Câu "cứ chi như vậy" (chung): nhóm theo tốc độ chi hiện tại. Khung đã vượt thực tế thuộc (b), không lặp ở đây
	static int appendProjectedGroups(StringBuilder sb, List<Frame> frames, String lang, boolean md) {

		List<Frame> overFluct = new ArrayList<>();
		List<Frame> overFcOnly = new ArrayList<>();

		for (Frame f : frames) {
			if (f.a().alreadyOver()) {
				continue;
			}
			if (positive(f.a().projectedOver())) {
				overFluct.add(f);
			} else if (positive(f.a().projectedOverFc())) {
				overFcOnly.add(f);
			}
		}

		int groups = 0;

		if (!overFluct.isEmpty()) {
			appendProjectedGroup(sb, md
					? t(lang, "Dự báo vượt FC+Inven theo tốc độ hiện tại, chưa vượt thực tế",
					"Projected above FC+Inven at the current rate, not over yet")
					: t(lang,
					"Theo tốc độ chi hiện tại, dự báo cuối tháng VƯỢT FC+Inven, chưa vượt thực tế",
					"At current spending rate, month-end projection ABOVE FC+Inven, not over yet"), overFluct, lang, md);
			groups++;
		}

		if (!overFcOnly.isEmpty()) {
			appendProjectedGroup(sb, md
					? t(lang, "Dự báo vượt FC nhưng trong FC+Inven (theo tốc độ hiện tại)",
					"Projected above FC but within FC+Inven (current rate)")
					: t(lang,
					"Theo tốc độ chi hiện tại, dự báo VƯỢT FC nhưng trong FC+Inven",
					"At current spending rate, projected ABOVE FC but within FC+Inven"), overFcOnly, lang, md);
			groups++;
		}

		return groups;
	}

	private static void appendProjectedGroup(StringBuilder sb, String title, List<Frame> list, String lang, boolean md) {

		title(sb, title, list.size(), lang, md);

		for (Frame f : list) {
			sb.append("- ").append(f.name()).append(": ").append(CmText.projectedBrief(f.a(), lang)).append('\n');
		}
	}

	// Dự báo 1 khung (hoặc vài loại chi phí của 1 bộ phận)
	static void appendOne(StringBuilder sb, List<Frame> frames, boolean currentRate, String lang) {

		for (Frame f : frames) {

			sb.append("- ").append(f.name()).append(": ");

			if (currentRate) {
				sb.append(t(lang, "theo tốc độ chi hiện tại ", "at current spending rate "))
						.append(CmText.rate(f.a().currentRate(), lang)).append(", ")
						.append(CmText.projectedBrief(f.a(), lang));
			} else {
				sb.append(CmText.estimateBrief(f.a(), lang)).append(disagreeNote(f.a(), lang));
			}

			if (f.a().alreadyOver()) {
				sb.append(t(lang, "; Actual đã vượt FC+Inven ", "; Actual already above FC+Inven "))
						.append(CmText.signedK(CmText.subR1(f.a().act(), f.a().fluct())));
			}

			String nearly = CmText.nearlyUsedUp(f.a(), lang);
			if (nearly != null) {
				sb.append(t(lang, "; Actual gần hết FC+Inven: ", "; Actual close to FC+Inven: ")).append(nearly);
			}

			sb.append('\n');
		}
	}

	// Xếp hạng mọi khung theo % Fluct dự báo chính (giảm dần)
	static void appendRanking(StringBuilder sb, List<Frame> frames, String lang, boolean md) {

		title(sb, md
				? t(lang, "Xếp hạng theo dự báo cuối tháng (% FC+Inven, cao → thấp)",
				"Ranking by month-end forecast (% of FC+Inven, high → low)")
				: t(lang,
				"Xếp hạng theo dự báo cuối tháng (chính) bằng % FC+Inven (cao → thấp)" + baseLabel(frames, lang),
				"Ranking by month-end forecast (main) as % of FC+Inven (high → low)" + baseLabel(frames, lang)),
				null, lang, md);

		int i = 0;

		for (Frame f : frames) {
			sb.append(++i).append(". ").append(f.name()).append(": ").append(CmText.estimateBrief(f.a(), lang))
					.append(disagreeNote(f.a(), lang)).append('\n');
		}
	}

	static void appendClosedRanking(StringBuilder sb, List<Frame> frames, String lang, boolean md) {

		title(sb, t(lang,
				"Xếp hạng theo Actual bằng % FC+Inven (tháng đã kết thúc, cao → thấp)",
				"Ranking by Actual as % of FC+Inven (month closed, high → low)"), null, lang, md);

		int i = 0;

		for (Frame f : frames) {
			sb.append(++i).append(". ").append(f.name()).append(": ")
					.append(t(lang, "Actual bằng ", "Actual at ")).append(CmText.pct1(f.a().usedPct()))
					.append(t(lang, " FC+Inven; ", " of FC+Inven; ")).append(CmText.monthResult(f.a(), lang))
					.append('\n');
		}
	}

	// Khung dự báo (chính) vượt Fluct nhiều nhất theo K$; không khung nào vượt -> bỏ
	private static void appendTopByAmount(StringBuilder sb, List<Frame> frames, String lang) {

		topByAmount(frames)
				.ifPresent(f -> sb.append(t(lang,
								"Dự báo vượt FC+Inven nhiều nhất theo K$: ",
								"Largest forecast excess over FC+Inven in K$: "))
						.append(f.name()).append(' ')
						.append(CmText.signedK(f.a().estimateOver()))
						.append(" (").append(CmText.signedPct1(f.a().estimateOverPct())).append(")\n"));
	}

	// Khung dự báo (chính) vượt Fluct nhiều nhất theo K$ (số đã làm tròn); không khung nào vượt -> rỗng
	static Optional<Frame> topByAmount(List<Frame> frames) {
		return frames.stream()
				.filter(f -> positive(f.a().estimateOver()))
				.max(Comparator.comparing((Frame f) -> CmText.r1(f.a().estimateOver())));
	}

	// (b) khung Actual đã vượt Fluct (tháng đã kết thúc: kết quả tháng vượt Fluct). false = không có (không ghi)
	// currentRate: dự báo của khung ghi theo tốc độ chi hiện tại (câu "cứ chi như vậy"), không phải theo PL
	static boolean appendAlreadyOver(StringBuilder sb, List<Frame> frames, boolean closed, boolean currentRate, String lang,
									 boolean md) {

		List<Frame> over = frames.stream().filter(f -> f.a().alreadyOver()).toList();

		if (over.isEmpty()) {
			return false;
		}

		title(sb, closed
				? t(lang, "Kết quả tháng vượt FC+Inven", "Month result above FC+Inven")
				: md
				? t(lang, "Đã vượt FC+Inven (thực tế)", "Already above FC+Inven")
				: t(lang, "Actual ĐÃ vượt FC+Inven (thực tế)", "Actual ALREADY above FC+Inven"), over.size(), lang, md);

		for (Frame f : over) {
			sb.append("- ").append(f.name()).append(": Actual ").append(CmText.k1(f.a().act()))
					.append("; ").append(CmText.versus("FC+Inven", CmText.subR1(f.a().act(), f.a().fluct()), null, lang));
			if (!closed && (currentRate ? f.a().projectedEom() : f.a().estimateEom()) != null) {
				sb.append(t(lang, "; dự báo ", "; forecast "))
						.append(currentRate ? CmText.projectedBrief(f.a(), lang) : CmText.estimateBrief(f.a(), lang));
			}
			sb.append('\n');
		}

		return true;
	}

	// (c) khung chưa vượt nhưng gần hết FC+Inven (CostMonitoringAssessment.nearlyUsedUp; tháng đã kết thúc: không có).
	// false = không có (không ghi)
	static boolean appendNearlyUsedUp(StringBuilder sb, List<Frame> frames, String lang, boolean md) {

		List<Frame> nearly = frames.stream().filter(f -> f.a().nearlyUsedUp()).toList();

		if (nearly.isEmpty()) {
			return false;
		}

		title(sb, md
				? t(lang, "Gần hết FC+Inven (thực tế, chưa vượt)", "FC+Inven nearly used up (not over yet)")
				: t(lang, "Actual GẦN HẾT FC+Inven (chưa vượt)", "Actual NEARLY at FC+Inven (not over yet)"), nearly.size(), lang, md);

		for (Frame f : nearly) {
			sb.append("- ").append(f.name()).append(": Actual ").append(CmText.k1(f.a().act()))
					.append(" / FC+Inven ").append(CmText.k1(f.a().fluct())).append(" – ")
					.append(CmText.nearlyUsedUp(f.a(), lang)).append('\n');
		}

		return true;
	}

	// "; theo tốc độ chi hiện tại thì …" khi 2 cách trái chiều
	static String disagreeNote(CostMonitoringAssessment a, String lang) {
		return a.projectionsDisagree() ? "; " + CmText.projectedNote(a, lang) : "";
	}

	private static String instruction(
			List<Frame> frames, boolean closed, boolean ranking, boolean one, boolean currentRate, String lang) {

		boolean anyForecastOver = !closed && frames.stream().anyMatch(f -> currentRate
				? positive(f.a().projectedOver()) || positive(f.a().projectedOverFc())
				: f.a().estimateWillExceed() || f.a().alreadyOver() || positive(f.a().estimateOverFc()));

		StringBuilder sb = new StringBuilder(t(lang,
				"Chỉ thị: trả lời dựa ĐÚNG trên KẾT LUẬN này (khung, số, dấu, thứ tự); không tự suy luận, tự tính "
						+ "hay xếp hạng khác, không dùng tỷ trọng vật tư để xếp hạng. \"Hôm nay\" = tình hình tháng tính đến "
						+ "ngày có actual mới nhất (ngày ghi ở trên). % vượt ghi như \"(+25.3%)\" hoặc \"bằng 125.3% FC+Inven\", "
						+ "không ghi \"+125.3%\".",
				"Instruction: answer EXACTLY from this CONCLUSION (frames, numbers, signs, order); do not infer, "
						+ "compute or rank differently, do not rank by item share. \"Today\" = the month so far, up to the "
						+ "latest actual day (above). Write excess % as \"(+25.3%)\" or \"125.3% of FC+Inven\", never \"+125.3%\"."));

		sb.append(currentRate
				? t(lang,
				" Câu hỏi \"cứ chi như vậy\": dùng số theo tốc độ chi hiện tại và nói rõ \"theo tốc độ chi hiện tại\".",
				" \"At this rate\" question: use the current-rate numbers and say \"at the current spending rate\".")
				: t(lang,
				" \"Dự báo\" = dự báo chính (theo PL; chưa có PL thì theo nhịp FC+Inven); số \"theo tốc độ chi hiện tại\" chỉ nêu đúng như ghi chú, 1 câu ngắn.",
				" \"Forecast\" = the main forecast (based on PL; FC+Inven pace when no PL); mention \"at the current spending rate\" numbers only as "
						+ "noted, in 1 short sentence."));

		if (anyForecastOver) {
			sb.append(t(lang,
					" Có khung dự báo / đã vượt: KHÔNG được nói \"không có bất thường\" / \"không vượt\"; nêu các khung đó trước.",
					" Some frames are over / forecast over: do NOT say \"nothing unusual\" / \"not exceeding\"; list them first."));
		}

		if (frames.stream().anyMatch(f -> f.a().nearlyUsedUp())) {
			sb.append(t(lang,
					" Có khung gần hết FC+Inven: PHẢI cảnh báo (đã dùng bao nhiêu %, còn bao nhiêu K$), không chỉ nói \"chưa vượt\".",
					" Some frame has nearly used up FC+Inven: MUST warn (% used, K$ left), not just \"not over yet\"."));
		}

		if (ranking) {
			sb.append(t(lang,
					" Câu đầu nêu khung đứng đầu theo % FC+Inven; nếu khung vượt nhiều nhất theo K$ khác thì nêu thêm 1 câu; "
							+ "rồi mỗi khung 1 dòng theo đúng thứ tự.",
					" First sentence: the top frame by % of FC+Inven; if the largest excess in K$ is a different frame, add 1 "
							+ "sentence; then one line per frame in this order."));
		} else if (one) {
			sb.append(t(lang,
					" Câu đầu: kết luận vượt / không vượt, BẮT BUỘC nêu CẢ 2 mốc FC+Inven và FC (kể cả khi chỉ hỏi 1 mốc), "
							+ "chép nguyên văn: ",
					" First sentence: above / not above, MUST state BOTH FC+Inven and FC (even if only one was asked), "
							+ "copy verbatim: "))
					.append(mandatoryPhrases(frames, closed, currentRate, lang))
					.append(t(lang, ". Tối đa 3 câu.", ". At most 3 sentences."));
		} else {
			sb.append(t(lang, " Câu mở đầu PHẢI là: \"", " The opening sentence MUST be: \""))
					.append(openingSentence(frames, closed, currentRate, lang))
					.append("\".")
					.append(t(lang,
							" Rồi mỗi khung 1 dòng (tên, cuối tháng, vượt FC+Inven K$ và %, vượt FC K$) chép từ KẾT LUẬN; tối đa "
									+ "1 câu kết. Không bảng, không nhắc lại số đã nêu, không nêu nhóm không có khung.",
							" Then one line per frame (name, month-end, over FC+Inven K$ and %, over FC K$) copied from the "
									+ "CONCLUSION; at most 1 closing sentence. No table, no repeated numbers, do not mention "
									+ "empty groups."));
		}

		return sb.append('\n').toString();
	}

	// Câu mở đầu cố định theo số khung (code đếm), vd
	// "Có 8/9 khung dự báo vượt FC+Inven (theo PL), trong đó 1 khung đã vượt thực tế (PRESS OT); 1 khung dự báo vượt FC nhưng trong FC+Inven:"
	static String openingSentence(List<Frame> frames, boolean closed, boolean currentRate, String lang) {

		if (closed) {
			long over = frames.stream().filter(f -> f.a().alreadyOver()).count();
			return over > 0
					? t(lang, "Tháng đã kết thúc, có " + over + " khung vượt FC+Inven:",
					"Month closed, " + over + " frame(s) above FC+Inven:")
					: t(lang, "Tháng đã kết thúc, mọi khung trong FC+Inven.", "Month closed, all frames within FC+Inven.");
		}

		// Khung đã vượt thực tế là một phần của "dự báo vượt" (overOrWillExceed), không đếm thành nhóm riêng
		// (eval 2026-12-22 #7: "7 khung dự báo vượt, 1 khung đã vượt" làm Claude ghi "7 khung, trong đó 1 đã vượt"; câu
		// "hôm nay có gì bất thường" lại ghi 8/9)
		List<Frame> forecastOver = frames.stream().filter(f -> isForecastOver(f, currentRate)).toList();
		long overFcOnly = frames.stream().filter(f -> !isForecastOver(f, currentRate)
				&& (currentRate ? positive(f.a().projectedOverFc())
				: CostMonitoringAssessment.WITHIN.equals(f.a().mainStatus()) && positive(f.a().estimateOverFc()))).count();
		List<String> already = frames.stream().filter(f -> f.a().alreadyOver()).map(Frame::name).toList();
		List<String> nearly = frames.stream().filter(f -> f.a().nearlyUsedUp()).map(Frame::name).toList();

		if (forecastOver.isEmpty() && overFcOnly == 0 && nearly.isEmpty()) {
			return currentRate
					? t(lang, "Theo tốc độ chi hiện tại, không khung nào dự báo cuối tháng vượt FC+Inven hay FC.",
					"At the current spending rate, no frame is projected above FC+Inven or FC at month-end.")
					: t(lang, "Không khung nào dự báo cuối tháng vượt FC+Inven hay FC.",
					"No frame is forecast above FC+Inven or FC at month-end.");
		}

		List<String> parts = new ArrayList<>();

		if (!forecastOver.isEmpty()) {
			// Mẫu số: khung có dự báo (thiếu Actual / FC+Inven thì không tính)
			long total = frames.stream().filter(f -> isForecastOver(f, currentRate)
					|| (currentRate ? f.a().projectedEom() : f.a().estimateEom()) != null).count();
			parts.add(t(lang, "Có ", "There are ") + CmText.forecastOverCount(forecastOver.size(), (int) total, already,
					currentRate ? t(lang, " theo tốc độ chi hiện tại", " at the current spending rate") : baseLabel(frames, lang), lang));
		}
		if (overFcOnly > 0) {
			parts.add((parts.isEmpty() ? t(lang, "Có ", "There are ") : "")
					+ t(lang, overFcOnly + " khung dự báo vượt FC nhưng trong FC+Inven",
					overFcOnly + " frame(s) forecast above FC but within FC+Inven"));
		}
		// Gần hết FC+Inven: nêu tên, không nêu số khung (khung này thường đã nằm trong số dự báo vượt ở trên)
		if (!nearly.isEmpty()) {
			if (parts.isEmpty()) {
				parts.add(t(lang, "Chưa khung nào dự báo vượt FC+Inven", "No frame is forecast above FC+Inven"));
			}
			parts.add(t(lang, "gần hết FC+Inven (chưa vượt): ", "FC+Inven nearly used up (not over yet): ") + String.join(", ", nearly));
		}

		return String.join("; ", parts) + ":";
	}

	// Khung tính vào "N khung dự báo vượt FC+Inven" (gồm khung đã vượt thực tế); currentRate: theo tốc độ chi hiện tại
	private static boolean isForecastOver(Frame f, boolean currentRate) {
		return currentRate ? f.a().alreadyOver() || positive(f.a().projectedOver()) : f.a().overOrWillExceed();
	}

	// " (theo PL)" nếu mọi khung có dự báo theo PL; " (theo FC, chưa có PL)" nếu mọi khung theo FC;
	// " (theo nhịp Fluct)" nếu mọi khung theo Fluct; trộn -> " (dự báo chính)"
	static String baseLabel(List<Frame> frames, String lang) {

		boolean anyPl = frames.stream().anyMatch(f -> "PL".equals(f.a().estimateBase()));
		boolean anyFc = frames.stream().anyMatch(f -> "FC".equals(f.a().estimateBase()));
		boolean anyFluct = frames.stream().anyMatch(f -> "Fluct".equals(f.a().estimateBase()));

		if (anyPl && !anyFc && !anyFluct) {
			return t(lang, " (theo PL)", " (based on PL)");
		}
		if (anyFc && !anyPl && !anyFluct) {
			return t(lang, " (theo FC, chưa có PL)", " (based on FC, no PL yet)");
		}
		if (anyFluct && !anyPl && !anyFc) {
			return t(lang, " (theo nhịp FC+Inven)", " (based on FC+Inven pace)");
		}
		return t(lang, " (dự báo chính)", " (main forecast)");
	}

	// Cụm bắt buộc cho câu dự báo 1 khung: «PRESS T&SL: vượt Fluct +23.5 K$ (+30.1%); vượt FC +18.3 K$»
	private static String mandatoryPhrases(List<Frame> frames, boolean closed, boolean currentRate, String lang) {

		List<String> parts = new ArrayList<>();

		for (Frame f : frames) {

			CostMonitoringAssessment a = f.a();

			String fluct;
			String fc;

			if (closed) {
				fluct = CmText.versus("FC+Inven", CmText.subR1(a.act(), a.fluct()), null, lang);
				fc = CmText.versus("FC", CmText.subR1(a.act(), a.fc()), null, lang);
			} else if (currentRate) {
				fluct = CmText.versus("FC+Inven", a.projectedOver(), a.projectedOverPct(), lang);
				fc = CmText.versus("FC", a.projectedOverFc(), null, lang);
			} else {
				fluct = CmText.versus("FC+Inven", a.estimateOver(), a.estimateOverPct(), lang);
				fc = CmText.versus("FC", a.estimateOverFc(), null, lang);
			}

			parts.add("«" + f.name() + ": " + fluct + "; " + fc + "»");
		}

		return String.join(", ", parts);
	}

	static boolean positive(Double value) {
		// Số đã làm tròn 1 chữ số (signedK) > 0
		return value != null && Math.round(value * 10) > 0;
	}
}
