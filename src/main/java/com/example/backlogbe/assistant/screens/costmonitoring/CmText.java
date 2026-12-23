package com.example.backlogbe.assistant.screens.costmonitoring;

import com.example.backlogbe.dto.costmonitoring.CostChartDto;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

// =========================================================
// NHÃN HIỂN THỊ CHO MODEL (Cost Monitoring), theo lang "vi" | "en"
//
// Context và tool chỉ gửi nhãn dễ đọc, không gửi mã nội bộ.
// Mã nội bộ (CostMonitoringAssessment, ExplainVarianceTool...) chỉ dùng trong code.
// Bảng mã -> nhãn cho bước hậu xử lý câu trả lời: resources/assistant/screens/cost-monitoring/codes.json.
// =========================================================
public final class CmText {

	private CmText() {
	}

	public static boolean isEn(String lang) {
		return "en".equals(lang);
	}

	// Chọn nhãn theo lang (mặc định tiếng Việt)
	public static String t(String lang, String vi, String en) {
		return isEn(lang) ? en : vi;
	}


	// =========================================================
	// TRẠNG THÁI -> NHÃN
	// =========================================================

	public static String badge(String code, String lang) {

		return switch (code) {
			case "OK" -> "OK";
			case "OVER" -> t(lang, "Vượt", "Over");
			case "NO_ACTUAL" -> t(lang, "Chưa có actual", "No actual yet");
			case "NO_TARGET" -> t(lang, "Chưa có target", "No target");
			default -> noData(lang);
		};
	}

	public static String pace(String code, String lang) {

		return switch (code) {
			case CostMonitoringAssessment.FASTER_THAN_PACE -> t(lang, "Chi nhanh hơn tiến độ", "Spending faster than pace");
			case CostMonitoringAssessment.ON_PACE -> t(lang, "Đúng tiến độ", "On pace");
			case CostMonitoringAssessment.SLOWER_THAN_PACE -> t(lang, "Chi chậm hơn tiến độ", "Spending slower than pace");
			default -> noData(lang);
		};
	}

	public static String risk(String code, String lang) {

		return switch (code) {
			case CostMonitoringAssessment.RISK_HIGH -> t(lang, "Rủi ro cao", "High risk");
			case CostMonitoringAssessment.RISK_WATCH -> t(lang, "Cần theo dõi", "Needs watching");
			case CostMonitoringAssessment.RISK_OK -> t(lang, "Ổn", "OK");
			case CostMonitoringAssessment.MONTH_CLOSED -> t(lang, "Tháng đã kết thúc", "Month closed");
			default -> noData(lang);
		};
	}

	// "Dự báo vượt Fluct +12.3 K$" / "Dự báo trong Fluct, còn dư 4.5 K$"
	public static String forecastOutlook(CostMonitoringAssessment a, String lang) {

		return switch (a.forecastStatus()) {
			case CostMonitoringAssessment.WILL_EXCEED -> t(lang, "Dự báo vượt FC+Inven ", "Forecast to exceed FC+Inven by ")
					+ signedK(a.forecastGap());
			case CostMonitoringAssessment.WITHIN -> t(lang, "Dự báo trong FC+Inven, còn dư ", "Forecast within FC+Inven, remaining ")
					+ k1(a.forecastGap());
			default -> noData(lang);
		};
	}


	// =========================================================
	// KỊCH BẢN CUỐI THÁNG (dùng chung context và explain_variance)
	//
	//   "Nếu từ nay chi đúng target: cuối tháng=205.3 K$; so với Fluct=+5.1 K$ (vượt Fluct); so với FC=-3.0 K$ (dưới FC)"
	//   "Nếu giữ tốc độ hiện tại: tốc độ=9.88 K$/ngày; cuối tháng=296.4 K$; so với Fluct=…; so với FC=…"
	//   "Ngân sách còn lại mỗi ngày=1.25 K$/ngày; Nhịp target mỗi ngày=6.45 K$/ngày (FC+Inven / số ngày làm việc); <so sánh>"
	//   "Mức cần giảm để không vượt FC+Inven=22.4 K$, bằng 37.1% phần dự kiến còn chi từ nay (60.3 K$); mức độ: kéo về được
	//    nhưng cần siết rõ" (chỉ khung dự báo vượt; recoverLevel)
	// Bên trong mỗi phần dùng "; " (không dùng "|") để ghép được vào dòng context.
	// =========================================================

	public static List<String> scenarioParts(CostMonitoringAssessment a, String lang) {

		List<String> parts = new ArrayList<>();

		// Nếu từ nay chi đúng target
		StringBuilder target = new StringBuilder(
				t(lang, "Nếu từ nay chi đúng target: ", "If spending follows target from now: "));
		if (a.targetScenario() == null) {
			target.append(noData(lang));
		} else {
			target.append(t(lang, "cuối tháng=", "month-end=")).append(k1(a.targetScenario()));
			appendVs(target, a.targetScenarioVsFluct(), "FC+Inven", lang);
			appendVs(target, a.targetScenarioVsFc(), "FC", lang);
		}
		parts.add(target.toString());

		// Nếu giữ tốc độ hiện tại
		StringBuilder linear = new StringBuilder(
				t(lang, "Nếu giữ tốc độ hiện tại (dự báo theo tốc độ chi hiện tại): ",
						"If current rate continues (projection at current spending rate): "));
		if (a.linearForecast() == null) {
			linear.append(noData(lang));
		} else {
			linear.append(t(lang, "tốc độ=", "rate=")).append(rate(a.currentRate(), lang))
					.append(t(lang, "; cuối tháng=", "; month-end=")).append(k1(a.linearForecast()));
			appendVs(linear, a.linearVsFluct(), "FC+Inven", lang);
			appendVs(linear, a.linearVsFc(), "FC", lang);
		}
		parts.add(linear.toString());

		// Ngân sách còn lại mỗi ngày vs Nhịp target mỗi ngày
		StringBuilder budget = new StringBuilder(t(lang, "Ngân sách còn lại mỗi ngày=", "Remaining budget per day="));
		budget.append(a.remainingPerDay() == null ? noData(lang) : signedRate(a.remainingPerDay(), lang))
				.append(t(lang, "; Nhịp target mỗi ngày=", "; Target daily rate="))
				.append(a.fluctDailyRate() == null ? noData(lang) : rate(a.fluctDailyRate(), lang) + t(lang, " (FC+Inven / số ngày làm việc)", " (FC+Inven / working days)"));

		String compare = budgetVsRate(a.remainingPerDay(), a.fluctDailyRate(), lang);
		if (!compare.isEmpty()) {
			budget.append("; ").append(compare);
		}
		parts.add(budget.toString());

		String cut = cutNeeded(a, lang);
		if (cut != null) {
			parts.add(cut);
		}

		return parts;
	}

	// Mức cần giảm so với dự báo chính (model không tự tính); null = không dự báo vượt / thiếu số
	private static String cutNeeded(CostMonitoringAssessment a, String lang) {

		Double remaining = a.estimateRemaining();
		if (remaining == null || remaining <= 0) {
			return null;
		}

		String label = t(lang, "Mức cần giảm để không vượt FC+Inven=", "Cut needed to stay within FC+Inven=");

		if (a.alreadyOver()) {
			return label + t(lang, "không còn kéo về được vì Actual đã vượt; phần dự kiến còn chi từ nay ",
					"no longer recoverable, Actual is already above; expected spending from now ") + k1(remaining)
					+ t(lang, ", giảm phần này chỉ làm mức vượt nhỏ lại", ", cutting it only makes the excess smaller");
		}

		Double pct = a.cutNeededPct();
		return pct == null ? null
				: label + k1(a.estimateOver()) + t(lang, ", bằng ", ", equal to ") + pct1(pct)
				+ t(lang, " phần dự kiến còn chi từ nay (", " of the expected spending from now (") + k1(remaining) + ")"
				+ t(lang, "; mức độ: ", "; difficulty: ") + recoverLevel(pct, lang);
	}

	// Khó hay dễ kéo về theo % cần giảm của phần dự kiến còn chi (CostMonitoringAssessment.cutNeededPct).
	// Mốc 20 / 40 / 60 tự đặt, chưa phải quy định của nghiệp vụ (cần xác nhận).
	static String recoverLevel(Double cutPct, String lang) {

		Double pct = r1(cutPct);

		if (pct == null) {
			return noData(lang);
		}
		if (pct < 20) {
			return t(lang, "kéo về được", "can be pulled back");
		}
		if (pct <= 40) {
			return t(lang, "kéo về được nhưng cần siết rõ", "can be pulled back with clear tightening");
		}
		if (pct <= 60) {
			return t(lang, "còn kéo về được nhưng khó", "can still be pulled back, but hard");
		}
		return t(lang, "rất khó, gần như không kịp", "very hard, almost out of reach");
	}

	/*
	 * Dự báo cuối tháng theo tốc độ chi hiện tại (projectedEom / projectedOver / projectedOverFc của
	 * CostMonitoringAssessment), 2 dòng cho explain_variance, kết luận do code so sánh (model không tự so):
	 *   "Kết luận nếu cứ chi như hiện tại=Dự báo VƯỢT Fluct +86.0 K$; dự báo VƯỢT FC +98.8 K$"
	 *   "Dự báo cuối tháng theo tốc độ chi hiện tại=274.0 K$|Tốc độ chi hiện tại=10.96 K$/ngày (× 25 ngày làm việc)
	 *    |Dự báo so với Fluct=+86.0 K$ (dự báo vượt Fluct)|Dự báo so với FC=+98.8 K$ (dự báo vượt FC)"
	 * Không có số (thiếu Actual / tháng đã kết thúc) -> "".
	 */
	/*
	 * Dự báo CHÍNH (PL Estimate; không PL thì theo nhịp Fluct) – 1 dòng, đặt trước dòng tốc độ chi hiện tại:
	 *   "Dự báo cuối tháng (CHÍNH, theo PL)=231.0 K$|Dự báo bằng % Fluct=125.3%|Vượt Fluct %=+25.3%
	 *    |Dự báo so với Fluct=+46.7 K$ (dự báo vượt Fluct)|Dự báo so với FC=+55.8 K$ (dự báo vượt FC)"
	 * Không có dự báo (thiếu Actual / tháng đã kết thúc) -> "".
	 */
	public static String estimateLine(CostMonitoringAssessment a, String lang) {

		if (a.estimateEom() == null) {
			return "";
		}

		String base = forecastBase(a.estimateBase(), lang);

		return t(lang, "Dự báo cuối tháng (CHÍNH", "Month-end forecast (MAIN")
				+ (base.isEmpty() ? "" : ", " + base) + ")=" + k1(a.estimateEom())
				+ t(lang, "|Dự báo bằng % FC+Inven=", "|Forecast as % of FC+Inven=") + pct1(a.estimatePctOfFluct())
				+ t(lang, "|Vượt FC+Inven %=", "|Over FC+Inven %=") + signedPct1(a.estimateOverPct())
				+ t(lang, "|Dự báo so với FC+Inven=", "|Forecast vs FC+Inven=")
				+ signedK(a.estimateOver(),
				t(lang, "dự báo vượt FC+Inven", "forecast above FC+Inven"),
				t(lang, "dự báo dưới FC+Inven, còn dư", "forecast below FC+Inven, headroom"))
				+ t(lang, "|Dự báo so với FC=", "|Forecast vs FC=")
				+ signedK(a.estimateOverFc(),
				t(lang, "dự báo vượt FC", "forecast above FC"),
				t(lang, "dự báo dưới FC, còn dư", "forecast below FC, headroom"));
	}

	// =========================================================
	// NGUYÊN NHÂN PHẦN VƯỢT FC+Inven (1 cách tính cho context, explain_variance và khối KẾT LUẬN)
	//
	//   Phần vượt = target bị hạ (FC − FC+Inven) + phần vượt chính FC (số so − FC); cộng đúng trên số đã làm tròn.
	//   Số so: Actual khi đã vượt thực tế / tháng đã kết thúc, dự báo chính khi chưa vượt.
	// Test 2026-12-23: cùng PRESS T&SL, câu thì nói "do chi nhanh", câu thì nói "do target bị hạ" vì model tự suy ra.
	// =========================================================

	//   "target bị hạ +22.5 K$ (toàn bộ; so với FC là -0.5 K$, không vượt)"
	//   "target bị hạ +41.0 K$ (70.3%) + dự báo vượt FC +17.3 K$ (29.7%)"
	//   "dự báo vượt FC +5.0 K$ (toàn bộ; target không bị hạ)"
	// Không vượt / thiếu số -> null
	public static String overCause(CostMonitoringAssessment a, String lang) {

		boolean actual = a.closed() || a.alreadyOver();
		Double value = actual ? a.act() : a.estimateEom();
		Double total = subR1(value, a.fluct());
		Double targetCut = subR1(a.fc(), a.fluct());
		Double overFc = subR1(value, a.fc());

		if (total == null || targetCut == null || overFc == null || total <= 0) {
			return null;
		}

		String cut = t(lang, "target bị hạ ", "target cut ") + signedK(targetCut);
		String spend = (actual ? t(lang, "chi vượt FC ", "spending above FC ") : t(lang, "dự báo vượt FC ", "forecast above FC "))
				+ signedK(overFc);

		if (overFc <= 0) {
			return cut + t(lang, " (toàn bộ; so với FC là ", " (all of it; vs FC ") + signedK(overFc)
					+ t(lang, ", không vượt)", ", not above)");
		}
		if (targetCut <= 0) {
			return spend + (targetCut < 0
					? t(lang, " (toàn bộ; target được nâng ", " (all of it; target raised ") + k1(-targetCut) + ")"
					: t(lang, " (toàn bộ; target không bị hạ)", " (all of it; target not cut)"));
		}

		return cut + " (" + pct1(targetCut / total * 100) + ") + " + spend + " (" + pct1(overFc / total * 100) + ")";
	}

	// Phần của dòng 1 khung: "|Nguyên nhân dự báo vượt=…" / "|Nguyên nhân đã vượt=…"; không vượt -> ""
	public static String overCausePart(CostMonitoringAssessment a, String lang) {

		String cause = overCause(a, lang);

		if (cause == null) {
			return "";
		}

		return (a.closed() || a.alreadyOver()
				? t(lang, "|Nguyên nhân đã vượt=", "|Cause of excess=")
				: t(lang, "|Nguyên nhân dự báo vượt=", "|Cause of forecast excess=")) + cause;
	}

	public static String projectedLine(CostMonitoringAssessment a, int workDays, String lang) {

		if (a.projectedEom() == null) {
			return "";
		}

		return t(lang, "Kết luận nếu cứ chi như hiện tại (PHỤ – chỉ dùng cho câu \"cứ chi như vậy / giữ tốc độ\")=",
				"Outlook if spending continues at current rate (SECONDARY – only for \"at this rate\" questions)=")
				+ projectedVerdict(a.projectedOver(), "FC+Inven", lang)
				+ "; " + projectedVerdict(a.projectedOverFc(), "FC", lang)
				+ '\n'
				+ t(lang, "Dự báo cuối tháng theo tốc độ chi hiện tại=", "Month-end projection at current spending rate=")
				+ k1(a.projectedEom())
				+ t(lang, "|Tốc độ chi hiện tại=", "|Current spending rate=") + rate(a.currentRate(), lang)
				+ " (× " + workDays + t(lang, " ngày làm việc)", " working days)")
				+ t(lang, "|Dự báo so với FC+Inven=", "|Projection vs FC+Inven=")
				+ signedK(a.projectedOver(),
				t(lang, "dự báo vượt FC+Inven", "projected above FC+Inven"),
				t(lang, "dự báo dưới FC+Inven, còn dư", "projected below FC+Inven, headroom"))
				+ t(lang, "|Dự báo bằng % FC+Inven=", "|Projection as % of FC+Inven=") + pct1(a.projectedPctOfFluct())
				+ t(lang, "|Vượt FC+Inven %=", "|Over FC+Inven %=") + signedPct1(a.projectedOverPct())
				+ t(lang, "|Dự báo so với FC=", "|Projection vs FC=")
				+ signedK(a.projectedOverFc(),
				t(lang, "dự báo vượt FC", "projected above FC"),
				t(lang, "dự báo dưới FC, còn dư", "projected below FC, headroom"));
	}

	/*
	 * Tóm tắt dự báo theo tốc độ chi hiện tại của 1 khung (dòng tổng hợp trong context):
	 *   "cuối tháng khoảng 274.0 K$; so với Fluct=+86.0 K$ (bằng 146.0% Fluct, Vượt Fluct % +46.0%); so với FC=+98.8 K$;
	 *    tốc độ=9.13 K$/ngày"
	 * Không có dự báo -> "".
	 */
	public static String projectedSummary(CostMonitoringAssessment a, String lang) {

		if (a.projectedEom() == null) {
			return "";
		}

		return t(lang, "cuối tháng khoảng ", "month-end about ") + k1(a.projectedEom())
				+ t(lang, "; so với FC+Inven=", "; vs FC+Inven=") + signedK(a.projectedOver())
				+ (a.projectedPctOfFluct() == null ? ""
				: t(lang, " (bằng ", " (") + pct1(a.projectedPctOfFluct()) + t(lang, " FC+Inven, Vượt FC+Inven % ", " of FC+Inven, Over FC+Inven % ")
				+ signedPct1(a.projectedOverPct()) + ")")
				+ t(lang, "; so với FC=", "; vs FC=") + signedK(a.projectedOverFc())
				+ t(lang, "; tốc độ=", "; rate=") + rate(a.currentRate(), lang);
	}

	// diff = projectedEom − mốc (số đã làm tròn): "Dự báo VƯỢT Fluct +86.0 K$" / "Dự báo KHÔNG vượt Fluct, còn dư 4.5 K$"
	private static String projectedVerdict(Double diff, String name, String lang) {

		String text = signedK(diff);

		if (text.isEmpty()) {
			return t(lang, "so với " + name + ": ", "vs " + name + ": ") + noData(lang);
		}

		if (text.startsWith("0.0")) {
			return t(lang, "Dự báo BẰNG " + name, "Projected EQUAL to " + name);
		}

		return diff > 0
				? t(lang, "Dự báo VƯỢT " + name + " ", "Projected ABOVE " + name + " by ") + text
				: t(lang, "Dự báo KHÔNG vượt " + name + ", còn dư ", "Projected NOT above " + name + ", headroom ")
				+ k1(-diff);
	}

	// "; so với Fluct=+5.1 K$ (vượt Fluct)" / "; so với FC=-3.0 K$ (dưới FC, còn dư)"
	private static void appendVs(StringBuilder sb, Double diff, String name, String lang) {

		String text = signedK(diff,
				t(lang, "vượt ", "above ") + name,
				t(lang, "dưới " + name + ", còn dư", "below " + name + ", headroom"));

		if (text.isEmpty()) {
			return;
		}

		if (text.startsWith("0.0")) {
			text = text + t(lang, " (bằng " + name + ")", " (equal to " + name + ")");
		}

		sb.append(t(lang, "; so với ", "; vs ")).append(name).append('=').append(text);
	}

	// So ngân sách còn lại mỗi ngày với nhịp target (code tự so sánh, model không tự tính)
	private static String budgetVsRate(Double remainingPerDay, Double dailyRate, String lang) {

		if (remainingPerDay == null || dailyRate == null) {
			return "";
		}

		if (remainingPerDay < 0) {
			return t(lang, "đã hết ngân sách (Actual đã vượt FC+Inven)", "budget used up (Actual already above FC+Inven)");
		}

		String diff = String.format(Locale.ROOT, "%.2f", remainingPerDay - dailyRate);

		if (diff.equals("0.00") || diff.equals("-0.00")) {
			return t(lang, "bằng nhịp target", "equal to target daily rate");
		}

		return remainingPerDay < dailyRate
				? t(lang,
				"thấp hơn nhịp target: phải chi chậm hơn nhịp target mới không vượt FC+Inven",
				"below target daily rate: spending must be slower than target rate to stay within FC+Inven")
				: t(lang,
				"cao hơn nhịp target: chi đúng nhịp target vẫn không vượt FC+Inven",
				"above target daily rate: spending at target rate stays within FC+Inven");
	}

	// "+1.25 K$/ngày" / "-0.50 K$/ngày"; null -> trống
	private static String signedRate(Double value, String lang) {

		String text = rate(value, lang);

		return !text.isEmpty() && value > 0 ? "+" + text : text;
	}

	// Tháng đã kết thúc: "Vượt Fluct +12.3 K$" / "Trong Fluct, còn dư 4.5 K$" / "Bằng Fluct"; thiếu số -> chưa đủ dữ liệu
	public static String monthResult(CostMonitoringAssessment a, String lang) {

		Double gap = a.monthResultGap();

		if (gap == null || gap.isNaN() || gap.isInfinite()) {
			return noData(lang);
		}

		String text = signedK(gap);

		if (text.startsWith("0.0")) {
			return t(lang, "Bằng FC+Inven", "Equal to FC+Inven");
		}

		return gap > 0
				? t(lang, "Vượt FC+Inven ", "Over FC+Inven by ") + text
				: t(lang, "Trong FC+Inven, còn dư ", "Within FC+Inven, remaining ") + k1(-gap);
	}

	public static String monthStatus(boolean closed, String lang) {
		return closed
				? t(lang, "đã kết thúc", "closed")
				: t(lang, "đang diễn ra", "in progress");
	}

	/*
	 * Ngày dự kiến vượt Fluct theo đường Estimate (CostMonitoringSnapshot.estimateCrossDay):
	 *   có ngày            -> "24/11 (Thứ Ba)"
	 *   Estimate không vượt -> "không vượt đến cuối tháng"
	 *   không có Estimate / Actual đã vượt Fluct -> null (không ghi nhãn)
	 */
	public static String estimateCrossText(CostChartDto chart, String lang) {

		LocalDate cross = CostMonitoringSnapshot.estimateCrossDay(chart);

		if (cross != null) {
			return CostMonitoringSnapshot.ddmm(cross) + " (" + DailySeriesTool.weekday(cross.getDayOfWeek(), lang) + ")"
					+ staleCrossNote(chart, cross, lang);
		}

		Double act = chart.actMtdLatest();
		Double fluct = CostMonitoringSnapshot.fluct(chart);

		if (chart.estMonthEnd() == null || act == null || fluct == null
				|| CostMonitoringAssessment.exceeds(act, fluct)) {
			return null;
		}

		return t(lang, "không vượt đến cuối tháng", "does not exceed by month-end");
	}

	/*
	 * Ngày dự kiến vượt đã qua (hôm nay trở về trước) vì Actual của khung trễ (vd OT nạp từ file, mới đến 10/11):
	 *   " – theo Estimate, Actual mới đến 10/11 nên chưa xác nhận". Ngày còn ở tương lai -> "".
	 */
	public static String staleCrossNote(CostChartDto chart, LocalDate cross, String lang) {

		if (chart == null || cross == null || cross.isAfter(LocalDate.now())) {
			return "";
		}

		LocalDate lastAct = null;
		for (var point : chart.points()) {
			if (point.actMtd() != null && point.date() != null && (lastAct == null || point.date().isAfter(lastAct))) {
				lastAct = point.date();
			}
		}

		if (lastAct == null) {
			return "";
		}

		return t(lang, " – theo Estimate, Actual mới đến " + CostMonitoringSnapshot.ddmm(lastAct) + " nên chưa xác nhận",
				" – by the Estimate, Actual only up to " + CostMonitoringSnapshot.ddmm(lastAct) + ", not confirmed");
	}

	public static String forecastBase(String base, String lang) {

		if ("PL".equals(base)) {
			return t(lang, "theo PL", "based on PL");
		}

		if ("FC".equals(base)) {
			return t(lang, "theo FC", "based on FC");
		}

		if ("Fluct".equals(base)) {
			return t(lang, "theo FC+Inven", "based on FC+Inven");
		}

		return "";
	}

	public static String mode(String code, String lang) {

		return switch (code) {
			case CostMonitoringAssessment.MODE_IN_PROGRESS ->
					t(lang, "Chưa vượt FC+Inven, phân tích so với tiến độ", "Not over FC+Inven yet, analysed against pace");
			case CostMonitoringAssessment.MODE_OVER ->
					t(lang, "Đã vượt FC+Inven, tách phần target bị hạ và phần chi vượt FC",
							"Over FC+Inven, split into target cut and spending above FC");
			case CostMonitoringAssessment.MODE_CLOSED_WITHIN ->
					t(lang, "Tháng đã kết thúc, trong FC+Inven", "Month closed, within FC+Inven");
			default -> noData(lang);
		};
	}

	public static String mainCause(String code, String lang) {

		return switch (code) {
			case ExplainVarianceTool.CAUSE_EARLY_OVERSPEND ->
					t(lang, "Chưa vượt nhưng đang chi nhiều hơn tiến độ", "Not over yet but spending ahead of pace");
			case ExplainVarianceTool.CAUSE_ON_TRACK -> t(lang, "Chi trong tiến độ", "Spending within pace");
			case ExplainVarianceTool.CAUSE_TARGET_CUT ->
					t(lang, "Vượt chủ yếu do target bị hạ theo Ratio",
							"Over mainly because the target was cut by the Ratio");
			case ExplainVarianceTool.CAUSE_OVER_SPEND ->
					t(lang, "Vượt chủ yếu do chi nhiều hơn FC", "Over mainly because spending exceeded FC");
			case ExplainVarianceTool.CAUSE_BOTH ->
					t(lang, "Vượt do cả target bị hạ và chi nhiều hơn FC",
							"Over because of both target cut and spending above FC");
			case ExplainVarianceTool.CAUSE_NONE -> t(lang, "Actual gần bằng FC+Inven", "Actual is close to FC+Inven");
			default -> noData(lang);
		};
	}

	public static String noData(String lang) {
		return t(lang, "Chưa đủ dữ liệu", "Not enough data");
	}

	// Khung chưa có Actual trong tháng (actMtdLatest null). OT: số nạp từ file Daily Cost monitoring,
	// tháng chưa nạp thì chưa có – nói rõ, không coi là chi 0.
	public static String noActualNote(String cost, String lang) {
		return "OT".equals(cost)
				? t(lang, "OT tháng này chưa có Actual (chưa nạp số OT); chỉ có FC / FC+Inven.",
						"OT has no Actual this month (OT figures not loaded yet); FC / FC+Inven only.")
				: t(lang, "Khung này chưa có Actual trong tháng; chỉ có FC / FC+Inven.",
						"This chart has no Actual this month; FC / FC+Inven only.");
	}

	public static String none(String lang) {
		return t(lang, "(không có)", "(none)");
	}


	// =========================================================
	// VẬT TƯ
	// =========================================================

	private static final int ITEM_NAME_MAX = 40;

	// "Tên (Code)"; tên lấy từ [Text], cắt tối đa 40 ký tự (+ "…").
	// "*" trong tên (kích thước "455*150*228.60MM") -> "×": FE hiển thị markdown, "*…*" thành in nghiêng và mất dấu
	// (2026-12-16 hiện "455150228.60MM").
	// Thiếu tên -> chỉ Code; thiếu Code -> chỉ tên; thiếu cả 2 -> "(trống)" / "(blank)".
	public static String itemLabel(String code, String name, String lang) {

		String c = clean(code);
		String n = clean(name).replace('*', '×');

		if (n.length() > ITEM_NAME_MAX) {
			n = n.substring(0, ITEM_NAME_MAX).trim() + "…";
		}

		if (n.isEmpty() && c.isEmpty()) {
			return t(lang, "(trống)", "(blank)");
		}

		if (n.isEmpty()) {
			return c;
		}

		return c.isEmpty() ? n : n + " (" + c + ")";
	}

	// "|" / xuống dòng trong dữ liệu sẽ làm lệch cột; nhiều khoảng trắng liền nhau ("PR   CT   CT2") -> 1
	public static String clean(String value) {
		return value == null ? "" : value.replace('|', '/').replaceAll("\\s+", " ").trim();
	}


	// =========================================================
	// SỐ
	// =========================================================

	// Làm tròn đúng như số hiển thị (String.format %.1f / %.2f, HALF_UP), để mọi phép cộng / trừ
	// hiển thị tính từ số người dùng nhìn thấy: người dùng tự trừ 2 số trên màn hình ra đúng kết quả.
	// null / NaN / vô cực -> null
	public static Double r1(Double value) {
		return round(value, "%.1f");
	}

	public static Double r2(Double value) {
		return round(value, "%.2f");
	}

	// r1(a) − r1(b), làm tròn lại 1 chữ số (bỏ sai số dấu phẩy động); thiếu số -> null
	public static Double subR1(Double a, Double b) {

		Double ra = r1(a);
		Double rb = r1(b);

		return ra == null || rb == null ? null : r1(ra - rb);
	}

	private static Double round(Double value, String format) {

		if (value == null || value.isNaN() || value.isInfinite()) {
			return null;
		}

		return Double.valueOf(String.format(Locale.ROOT, format, value));
	}

	// "175.2 K$"; null -> trống
	public static String k1(Double value) {

		if (value == null || value.isNaN() || value.isInfinite()) {
			return "";
		}

		return String.format(Locale.ROOT, "%.1f K$", value);
	}

	// "+18.6 K$" / "-5.2 K$" / "0.0 K$"; null -> trống
	public static String signedK(Double value) {

		if (value == null || value.isNaN() || value.isInfinite()) {
			return "";
		}

		String number = String.format(Locale.ROOT, "%.1f", value);

		if (number.equals("0.0") || number.equals("-0.0")) {
			return "0.0 K$";
		}

		return (value > 0 ? "+" : "") + number + " K$";
	}

	// "+18.6 K$ (chi nhiều hơn tiến độ)"; = 0 -> "0.0 K$"; null -> trống
	public static String signedK(Double value, String positiveLabel, String negativeLabel) {

		String text = signedK(value);

		if (text.isEmpty() || text.startsWith("0.0")) {
			return text;
		}

		return text + " (" + (value > 0 ? positiveLabel : negativeLabel) + ")";
	}

	// "1.3 K$/ngày"; null -> trống
	public static String rate(Double value, String lang) {

		if (value == null || value.isNaN() || value.isInfinite()) {
			return "";
		}

		return String.format(Locale.ROOT, "%.2f", value) + t(lang, " K$/ngày", " K$/day");
	}

	// "19%" (số nguyên); null -> trống
	public static String pct0(Double value) {
		return value == null || value.isNaN() || value.isInfinite() ? "" : Math.round(value) + "%";
	}

	// "125.3%" (1 chữ số thập phân); null -> trống
	public static String pct1(Double value) {
		return value == null || value.isNaN() || value.isInfinite()
				? ""
				: String.format(Locale.ROOT, "%.1f%%", value);
	}

	// "+25.3%" / "-4.0%" / "0.0%" (có dấu, 1 chữ số); null -> trống
	public static String signedPct1(Double value) {

		if (value == null || value.isNaN() || value.isInfinite()) {
			return "";
		}

		String number = String.format(Locale.ROOT, "%.1f", value);

		if (number.equals("0.0") || number.equals("-0.0")) {
			return "0.0%";
		}

		return (value > 0 ? "+" : "") + number + "%";
	}

	/*
	 * So sánh dự báo cuối tháng với 1 mốc, chữ theo dấu (số đã làm tròn 1 chữ số):
	 *   "vượt Fluct +46.7 K$ (+25.3%)" / "dưới Fluct -2.0 K$ (-1.5%)" / "bằng Fluct"
	 * overPct null -> không ghi phần %.
	 */
	public static String versus(String name, Double diff, Double overPct, String lang) {

		String k = signedK(diff);

		if (k.isEmpty()) {
			return t(lang, "so với " + name + ": ", "vs " + name + ": ") + noData(lang);
		}

		if (k.startsWith("0.0")) {
			return t(lang, "bằng " + name, "equal to " + name);
		}

		String pct = overPct == null ? "" : " (" + signedPct1(overPct) + ")";

		return (diff > 0 ? t(lang, "vượt ", "above ") : t(lang, "dưới ", "below ")) + name + " " + k + pct;
	}

	// Dòng 1 khung theo dự báo CHÍNH (PL Estimate; không PL thì theo nhịp Fluct):
	//   "cuối tháng khoảng 231.0 K$ (theo PL, bằng 125.3% Fluct); vượt Fluct +46.7 K$ (+25.3%); vượt FC +55.8 K$"
	public static String estimateBrief(CostMonitoringAssessment a, String lang) {

		if (a.estimateEom() == null) {
			return t(lang, "chưa có dự báo", "no forecast");
		}

		String base = forecastBase(a.estimateBase(), lang);
		String pct = a.estimatePctOfFluct() == null ? ""
				: t(lang, "bằng ", "") + pct1(a.estimatePctOfFluct()) + t(lang, " FC+Inven", " of FC+Inven");
		String paren = base.isEmpty() && pct.isEmpty() ? ""
				: " (" + base + (base.isEmpty() || pct.isEmpty() ? "" : ", ") + pct + ")";

		return t(lang, "cuối tháng khoảng ", "month-end about ") + k1(a.estimateEom()) + paren
				+ "; " + versus("FC+Inven", a.estimateOver(), a.estimateOverPct(), lang)
				+ "; " + versus("FC", a.estimateOverFc(), null, lang);
	}

	// "đã dùng 99.2% FC+Inven, chỉ còn 0.3 K$" (CostMonitoringAssessment.nearlyUsedUp); không phải -> null
	public static String nearlyUsedUp(CostMonitoringAssessment a, String lang) {

		if (!a.nearlyUsedUp()) {
			return null;
		}

		return t(lang, "đã dùng ", "") + pct1(a.usedPct())
				+ t(lang, " FC+Inven, chỉ còn ", " of FC+Inven used, only ") + k1(subR1(a.fluct(), a.act()))
				+ t(lang, "", " left");
	}

	// "**Gần hết FC+Inven (chưa vượt):** PRESS OT (đã dùng 99.2% FC+Inven, chỉ còn 0.3 K$)."; không khung nào -> ""
	public static String nearlyUsedUpWarning(List<String> frames, String lang) {
		return frames.isEmpty() ? ""
				: t(lang, "**Gần hết FC+Inven (chưa vượt):** ", "**FC+Inven nearly used up (not over yet):** ")
				+ String.join(", ", frames) + ".";
	}

	// Ghi chú khi 2 cách dự báo trái chiều (CostMonitoringAssessment.projectionsDisagree):
	//   "theo tốc độ chi hiện tại thì cuối tháng khoảng 150.2 K$, dưới Fluct -4.0 K$ (-2.6%)"
	public static String projectedNote(CostMonitoringAssessment a, String lang) {

		if (a.projectedEom() == null) {
			return "";
		}

		return t(lang, "theo tốc độ chi hiện tại thì cuối tháng khoảng ", "at the current spending rate, month-end about ")
				+ k1(a.projectedEom()) + ", " + versus("FC+Inven", a.projectedOver(), a.projectedOverPct(), lang);
	}

	// Dòng 1 khung cho bản tóm tắt / khối KẾT LUẬN (dự báo PHỤ – tốc độ chi hiện tại):
	//   "cuối tháng khoảng 231.0 K$ (bằng 125.3% Fluct); vượt Fluct +46.7 K$ (+25.3%); vượt FC +55.8 K$"
	public static String projectedBrief(CostMonitoringAssessment a, String lang) {

		if (a.projectedEom() == null) {
			return t(lang, "chưa có dự báo", "no projection");
		}

		return t(lang, "cuối tháng khoảng ", "month-end about ") + k1(a.projectedEom())
				+ (a.projectedPctOfFluct() == null ? ""
				: t(lang, " (bằng ", " (") + pct1(a.projectedPctOfFluct()) + t(lang, " FC+Inven)", " of FC+Inven)"))
				+ "; " + versus("FC+Inven", a.projectedOver(), a.projectedOverPct(), lang)
				+ "; " + versus("FC", a.projectedOverFc(), null, lang);
	}


	// Tối đa số tên khung nêu trong ngoặc của alreadyPart
	private static final int ALREADY_NAMES = 3;

	// "8/9 khung dự báo vượt FC+Inven (theo PL), trong đó 1 khung đã vượt thực tế (PRESS OT)"
	//   over: số khung theo CostMonitoringAssessment.overOrWillExceed (đã gồm khung đã vượt thực tế); basis: " (theo PL)"…
	static String forecastOverCount(int over, int total, java.util.List<String> already, String basis, String lang) {
		return over + "/" + total + t(lang, " khung dự báo vượt FC+Inven", " frame(s) forecast above FC+Inven") + basis
				+ alreadyPart(already, lang);
	}

	// ", trong đó 1 khung đã vượt thực tế (PRESS OT)"; không có khung nào -> ""
	static String alreadyPart(java.util.List<String> already, String lang) {

		if (already.isEmpty()) {
			return "";
		}

		return t(lang, ", trong đó " + already.size() + " khung đã vượt thực tế", ", " + already.size() + " of them already above")
				+ (already.size() <= ALREADY_NAMES ? " (" + String.join(", ", already) + ")" : "");
	}


	// Bảng mã nội bộ -> nhãn (hậu xử lý câu trả lời): resources/assistant/screens/cost-monitoring/codes.json
}
