package com.example.backlogbe.assistant.screens.costmonitoring;

import com.example.backlogbe.dto.costmonitoring.CostChartDto;

// =========================================================
// KẾT LUẬN CỦA 1 KHUNG (tính bằng code, model chỉ diễn đạt lại)
//
// Pct      = Act / Fluct × 100            Pace = ngày làm việc đã qua / ngày làm việc cả tháng × 100 (share bên dưới)
//   (WD_Office, cùng cách tính "FC+Inven MTD" của màn hình chi tiết – trước 2026-12-16: D / N theo ngày lịch)
// PaceStatus:
//   FASTER_THAN_PACE  Pct > Pace + 3
//   SLOWER_THAN_PACE  Pct < Pace − 3
//   ON_PACE           còn lại
// Forecast:
//   có Est : Est_MTD ngày cuối tháng của sp_CostMonitoringChart
//            (= Act cuối + COALESCE(PL, FC) × WD_All còn lại / tổng WD_All tháng; ngày nghỉ nhà máy không cộng)
//            cơ sở "PL" (PL có giá trị) hoặc "FC" (PL null)
//   không Est: Act + Fluct × (1 − share)
//   Fluct = Fluct TGT ngày cuối tháng (CostMonitoringSnapshot.fluct)
// ForecastStatus:
//   WILL_EXCEED  Forecast > Fluct (ForecastGap = Forecast − Fluct, phần vượt)
//   WITHIN       Forecast ≤ Fluct (ForecastGap = Fluct − Forecast, phần còn dư)
// Risk:
//   HIGH   đã vượt (Act > Fluct) hoặc WILL_EXCEED
//   WATCH  FASTER_THAN_PACE nhưng WITHIN
//   OK     còn lại
// Kịch bản cuối tháng (luôn theo Fluct, so sánh có dấu: dương = vượt, âm = còn dư):
//   "Nếu từ nay chi đúng target": targetScenario = Act + Fluct × (1 − share)
//       targetScenarioVsFluct = targetScenario − Fluct, targetScenarioVsFc = targetScenario − FC
//   "Nếu giữ tốc độ hiện tại"   : currentRate = Act / WDk; linearForecast = currentRate × WD
//       Dk = ngày có actual mới nhất của CHÍNH khung (RM thường trễ hơn T&SL 1 ngày); chưa có -> D
//       linearVsFluct = linearForecast − Fluct, linearVsFc = linearForecast − FC
//       projectedEom() = linearForecast, projectedOver() = linearVsFluct, projectedOverFc() = linearVsFc
//       (dự báo cuối tháng theo tốc độ chi hiện tại; dùng cho câu hỏi "cứ chi như vậy / cuối tháng")
//   "Ngân sách còn lại mỗi ngày": remainingPerDay = (Fluct − Act) / (WD − WDk)  (âm = đã hết ngân sách)
//   "Nhịp target mỗi ngày"      : fluctDailyRate = Fluct / WD
//   WD / WDk = số ngày làm việc (WD_Office, như tiến độ và target ngày của màn hình chi tiết) cả tháng / đến ngày Dk;
//   không đọc được lịch -> ngày lịch. Trước 2026-12-17: ngày lịch (người dùng yêu cầu đổi, cả trợ lý và màn hình)
// targetRate = Fluct / WD khi Forecast theo Fluct; null khi theo Est (PL / FC).
// Mode (chế độ phân tích của explain_variance):
//   IN_PROGRESS  Act ≤ Fluct: dùng ExcessVsPace = Act − Fluct × share
//                (= phần dự báo vượt khi Forecast tính theo Fluct)
//   OVER         Act > Fluct: tách Gap thành TargetCut / OverFC
// Thiếu Act / Fluct -> các status tương ứng là NO_DATA.
// Mọi phần chênh hiển thị (forecastGap, excessVsPace, so sánh kịch bản với Fluct / FC, monthResultGap,
//   Fluct − Act trong ngân sách còn lại) tính từ số đã làm tròn 1 chữ số
//   (CmText.r1 / subR1) để khớp phép trừ người dùng tự làm trên màn hình.
//   Vượt / không vượt (badge, mode, dự báo vượt, ngày dự kiến vượt) dùng exceeds(): số gốc, giống FE.
// Tháng đã kết thúc (closed: tháng đang xem < tháng hiện tại, hoặc D = N):
//   không tính tiến độ, dự báo, kịch bản, ngân sách còn lại (NO_DATA / null);
//   risk = MONTH_CLOSED, thay bằng Kết quả tháng: monthResultGap = Act − Fluct
//   ("Vượt Fluct +x K$" / "Trong Fluct, còn dư x K$");
//   mode = OVER (Act > Fluct) hoặc CLOSED_WITHIN.
// =========================================================
public record CostMonitoringAssessment(
		Double act,
		Double fluct,
		Double pct,
		Double pace,
		String paceStatus,
		Double forecast,
		String forecastBase,
		String forecastStatus,
		Double forecastGap,
		String risk,
		String mode,
		Double excessVsPace,
		Double currentRate,
		Double targetRate,
		Double linearForecast,
		Double remainingPerDay,
		Double fc,
		Double targetScenario,
		Double targetScenarioVsFluct,
		Double targetScenarioVsFc,
		Double linearVsFluct,
		Double linearVsFc,
		Double fluctDailyRate,
		boolean closed,
		Double monthResultGap
) {

	public static final String MODE_IN_PROGRESS = "IN_PROGRESS";
	public static final String MODE_OVER = "OVER";
	public static final String MODE_CLOSED_WITHIN = "CLOSED_WITHIN";

	// Rủi ro khi tháng đã kết thúc: thay bằng "Kết quả tháng"
	public static final String MONTH_CLOSED = "MONTH_CLOSED";

	public static final String FASTER_THAN_PACE = "FASTER_THAN_PACE";
	public static final String ON_PACE = "ON_PACE";
	public static final String SLOWER_THAN_PACE = "SLOWER_THAN_PACE";

	public static final String WILL_EXCEED = "WILL_EXCEED";
	public static final String WITHIN = "WITHIN";

	public static final String RISK_HIGH = "HIGH";
	public static final String RISK_WATCH = "WATCH";
	public static final String RISK_OK = "OK";

	public static final String NO_DATA = "NO_DATA";

	// Ngưỡng lệch tiến độ (điểm %)
	private static final double PACE_TOLERANCE = 3.0;

	// "Gần hết FC+Inven": đã dùng từ mức này (%) trở lên, chưa vượt và đang chi nhanh hơn tiến độ
	// (người dùng xác nhận 90% ngày 2026-12-16)
	private static final double NEARLY_USED_UP_PCT = 90.0;

	public static CostMonitoringAssessment of(CostChartDto chart, int d, int n) {
		return of(chart, d, n, false, d);
	}

	public static CostMonitoringAssessment of(CostMonitoringSnapshot snapshot, CostChartDto chart) {

		int actDay = snapshot.lastActualDay(chart);

		int day = actDay > 0 ? actDay : snapshot.d();

		return of(chart, snapshot.monthClosed(), day,
				snapshot.workingDaysTo(Math.min(day, snapshot.d())), snapshot.workingDays());
	}

	public static CostMonitoringAssessment of(CostChartDto chart, int d, int n, boolean closed) {
		return of(chart, d, n, closed, d);
	}

	// closed = tháng đã kết thúc: chỉ có Kết quả tháng (Act − Fluct), không tiến độ / dự báo / kịch bản / ngân sách
	// actDay = ngày có actual mới nhất của khung (mẫu số tốc độ chi hiện tại)
	// Không có lịch làm việc: tiến độ theo ngày lịch
	public static CostMonitoringAssessment of(CostChartDto chart, int d, int n, boolean closed, int actDay) {
		return of(chart, closed, actDay, actDay > 0 && actDay < d ? actDay : d, n);
	}

	// workElapsed / workTotal = số ngày làm việc đến ngày actual của khung / cả tháng
	private static CostMonitoringAssessment of(CostChartDto chart, boolean closed, int actDay,
											   int workElapsed, int workTotal) {

		// Phần tháng đã qua (0..1)
		Double share = workTotal > 0 ? (double) workElapsed / workTotal : null;

		Double act = chart.actMtdLatest();
		Double fluct = CostMonitoringSnapshot.fluct(chart);
		Double pl = chart.plTgt();
		Double fc = chart.fcTgt();

		Double pct = act != null && fluct != null && fluct != 0 ? act / fluct * 100 : null;

		if (closed) {
			return closedMonth(act, fluct, fc, pct);
		}

		// Ngày actual của CHÍNH khung (RM trễ T&SL 1 ngày): tiến độ, ngày còn lại, dự báo theo Fluct, ngân sách/ngày
		// tính theo ngày này (workElapsed). Trước đây dùng D chung -> RM bị coi như ngày D chi 0 (audit 2026-11-10: PRESS RM "đã dùng
		// 29.3% Fluct sau 26.7% thời gian → chi chậm hơn tiến độ -3.7 K$"; dự báo thiếu 1 ngày Fluct ≈ 17.6 K$).

		Double pace = share != null ? share * 100 : null;

		String paceStatus = paceStatus(pct, pace);

		// Forecast = Est_MTD ngày cuối tháng của SP khi có (pace COALESCE(PL, FC) phân bổ theo WD_All,
		//   không tự tính PL / N); so với Fluct TGT ngày cuối tháng (giống điều kiện "vượt" trên FE).
		//   Cơ sở: PL có giá trị -> "PL", PL null -> "FC".
		// Không có Est (chưa có Actual, vd OT) -> theo Fluct: Act + Fluct × (1 − share)
		int remaining = Math.max(0, workTotal - workElapsed);
		Double estMonthEnd = chart.estMonthEnd();
		boolean byEst = estMonthEnd != null;
		String forecastBase = byEst ? (pl != null ? "PL" : "FC") : fluct != null ? "Fluct" : null;
		Double forecast;
		if (act == null) {
			forecast = null;
		} else if (byEst) {
			forecast = estMonthEnd;
		} else {
			forecast = fluct != null && share != null ? act + fluct * (1 - share) : null;
		}

		// Vượt / không vượt: exceeds() (số gốc, giống FE); phần chênh hiển thị tính từ số đã làm tròn 1 chữ số
		String forecastStatus;
		Double forecastGap;
		if (forecast == null || fluct == null) {
			forecastStatus = NO_DATA;
			forecastGap = null;
		} else if (exceeds(forecast, fluct)) {
			forecastStatus = WILL_EXCEED;
			forecastGap = CmText.subR1(forecast, fluct);
		} else {
			forecastStatus = WITHIN;
			forecastGap = CmText.subR1(fluct, forecast);
		}

		String risk;
		if (act == null || fluct == null) {
			risk = NO_DATA;
		} else if (exceeds(act, fluct) || WILL_EXCEED.equals(forecastStatus)) {
			risk = RISK_HIGH;
		} else if (FASTER_THAN_PACE.equals(paceStatus) && WITHIN.equals(forecastStatus)) {
			risk = RISK_WATCH;
		} else {
			risk = RISK_OK;
		}

		String mode;
		Double excessVsPace = null;
		if (act == null || fluct == null) {
			mode = NO_DATA;
		} else if (exceeds(act, fluct)) {
			mode = MODE_OVER;
		} else {
			mode = MODE_IN_PROGRESS;
			// Act so với phần Fluct "đáng lẽ đã dùng" đến ngày D; > 0 = chi nhiều hơn tiến độ
			// (r1(Act) − r1(Theo tiến độ nên chi), giống 2 số hiển thị)
			excessVsPace = CmText.subR1(act, paceTarget(fluct, pace));
		}

		// Mọi số / ngày theo ngày làm việc, từ số đã làm tròn 1 chữ số (103.1 / 14 × 27 = 198.8 như người đọc bấm máy).
		// Mới chỉ có actual ở ngày nghỉ (workElapsed = 0) -> chưa có tốc độ
		Double currentRate = act != null && actDay > 0 && workElapsed > 0 ? CmText.r1(act) / workElapsed : null;
		Double targetRate = !byEst && fluct != null && workTotal > 0 ? CmText.r1(fluct) / workTotal : null;

		// "Nếu giữ tốc độ hiện tại" = Act / ngày làm việc đã qua × ngày làm việc cả tháng
		Double linearForecast = currentRate != null ? currentRate * workTotal : null;

		// "Nếu từ nay chi đúng target" = Act + (Fluct − Theo tiến độ nên chi), từ số hiển thị -> vượt Fluct đúng bằng
		// "Chi vượt tiến độ"
		Double fluctDailyRate = fluct != null && workTotal > 0 ? CmText.r1(fluct) / workTotal : null;
		Double targetScenario = act != null && fluct != null && share != null
				? CmText.r1(act) + CmText.r1(fluct) - paceTarget(fluct, pace)
				: null;

		// "Ngân sách còn lại mỗi ngày" = (Fluct − Act) / ngày làm việc còn lại, Fluct − Act từ số đã làm tròn; hết ngày làm việc thì không tính
		Double remainingPerDay = act != null && fluct != null && remaining > 0
				? CmText.subR1(fluct, act) / remaining
				: null;

		return new CostMonitoringAssessment(
				act, fluct, pct, pace, paceStatus,
				forecast, forecastBase, forecastStatus, forecastGap, risk,
				mode, excessVsPace,
				currentRate, targetRate, linearForecast,
				remainingPerDay,
				fc,
				targetScenario, CmText.subR1(targetScenario, fluct), CmText.subR1(targetScenario, fc),
				CmText.subR1(linearForecast, fluct), CmText.subR1(linearForecast, fc),
				fluctDailyRate,
				false, CmText.subR1(act, fluct)
		);
	}

	// Tháng đã kết thúc: mode OVER (Act > Fluct) hoặc CLOSED_WITHIN; risk = MONTH_CLOSED;
	// tiến độ / dự báo = NO_DATA, kịch bản / ngân sách = null
	private static CostMonitoringAssessment closedMonth(Double act, Double fluct, Double fc, Double pct) {

		String mode = act == null || fluct == null ? NO_DATA
				: exceeds(act, fluct) ? MODE_OVER
				: MODE_CLOSED_WITHIN;

		return new CostMonitoringAssessment(
				act, fluct, pct, null, NO_DATA,
				null, null, NO_DATA, null,
				act == null || fluct == null ? NO_DATA : MONTH_CLOSED,
				mode, null,
				null, null, null,
				null,
				fc,
				null, null, null,
				null, null,
				null,
				true, CmText.subR1(act, fluct)
		);
	}

	/*
	 * QUY TẮC "VƯỢT" DUY NHẤT (giống FE): value > target trên số gốc từ SP, KHÔNG làm tròn; thiếu số -> false.
	 * Dùng cho: badge / mode (Actual > Fluct), dự báo vượt (Forecast > Fluct, banner / mainStatus),
	 *   ngày dự kiến vượt (Estimate (MTD) > Fluct của ngày đó), status KPI /detail.
	 * Phần chênh hiển thị vẫn tính từ số làm tròn 1 chữ số (subR1) -> sát ngưỡng có thể "vượt +0.0 K$".
	 */
	public static boolean exceeds(Double value, Double target) {
		return value != null && target != null && value > target;
	}

	// "Theo tiến độ nên chi" = Fluct × Pace; tháng đã kết thúc / thiếu số -> null
	public Double paceTarget() {
		return paceTarget(fluct, pace);
	}

	// Từ số đã làm tròn 1 chữ số, để phép tính ghi ra đúng với số người đọc thấy (161.7 × 13/27 = 77.9; số gốc ra 77.8)
	static Double paceTarget(Double value, Double pace) {
		return value == null || pace == null ? null : CmText.r1(CmText.r1(value) * pace / 100);
	}

	// Pct so với Pace (± 3 điểm %); thiếu số -> NO_DATA
	public static String paceStatus(Double pct, Double pace) {

		if (pct == null || pace == null) {
			return NO_DATA;
		}

		if (pct > pace + PACE_TOLERANCE) {
			return FASTER_THAN_PACE;
		}

		if (pct < pace - PACE_TOLERANCE) {
			return SLOWER_THAN_PACE;
		}

		return ON_PACE;
	}

	// =========================================================
	// DỰ BÁO CUỐI THÁNG – 2 CÁCH (thống nhất trợ lý / /chart / /suggestions)
	//
	// CHÍNH  estimate*  = PL Estimate (estMonthEnd của SP); không có PL thì theo FC, không có Est thì theo nhịp Fluct
	//                     (= forecast, cùng cách /suggestions đếm "N khung dự báo vượt"); status chính = forecastStatus
	// PHỤ    projected* = tốc độ chi hiện tại (Act / ngày làm việc đã qua × ngày làm việc cả tháng); chỉ dùng cho câu "cứ chi như vậy…",
	//                     luôn ghi "theo tốc độ chi hiện tại"
	// Mọi phần chênh / % tính từ số đã làm tròn 1 chữ số. Tháng đã kết thúc: null.
	// =========================================================

	// Dự báo cuối tháng theo định nghĩa chính
	public Double estimateEom() {
		return forecast;
	}

	// "PL" | "FC" (Est theo FC, PL null) | "Fluct" (không có Est) | null
	public String estimateBase() {
		return forecastBase;
	}

	// estimateEom − Fluct, có dấu (dương = dự báo vượt Fluct)
	public Double estimateOver() {
		return CmText.subR1(forecast, fluct);
	}

	// estimateEom − FC, có dấu
	public Double estimateOverFc() {
		return CmText.subR1(forecast, fc);
	}

	// Phần dự kiến còn chi từ nay đến cuối tháng = estimateEom − Actual
	public Double estimateRemaining() {
		return CmText.subR1(forecast, act);
	}

	// % phải giảm trong phần dự kiến còn chi để cuối tháng không vượt Fluct = estimateOver / estimateRemaining × 100.
	// Không dự báo vượt / đã vượt thực tế / không còn khoản dự kiến chi -> null
	public Double cutNeededPct() {
		return alreadyOver() || !estimateWillExceed() ? null : pctOf(estimateOver(), estimateRemaining());
	}

	// estimateEom / Fluct × 100 (số đã làm tròn 1 chữ số); thiếu / Fluct ≤ 0 -> null
	public Double estimatePctOfFluct() {
		return pctOf(forecast, fluct);
	}

	// % Fluct (làm tròn 1 chữ số) − 100
	public Double estimateOverPct() {
		return overPct(estimatePctOfFluct());
	}

	// "Vượt FC %" của dự báo chính = (estimateEom / FC × 100, làm tròn 1 chữ số) − 100; thiếu / FC ≤ 0 -> null
	public Double estimateOverFcPct() {
		return overPct(pctOf(forecast, fc));
	}

	// "Vượt FC %" của Actual (tháng đã kết thúc) = (Actual / FC × 100, làm tròn 1 chữ số) − 100
	public Double actOverFcPct() {
		return overPct(pctOf(act, fc));
	}

	// "Vượt Fluct %" của Actual (tháng đã kết thúc) = (Actual / Fluct × 100, làm tròn 1 chữ số) − 100
	public Double actOverPct() {
		return overPct(pctOf(act, fluct));
	}

	// Dự báo chính vượt Fluct (= forecastStatus WILL_EXCEED)
	public boolean estimateWillExceed() {
		return WILL_EXCEED.equals(forecastStatus);
	}

	// Trạng thái chính – HÀM DUY NHẤT cho /chart (forecast.status), /suggestions (over / forecast_over),
	// dòng tổng hợp context và khối KẾT LUẬN của trợ lý:
	//   NO_DATA     thiếu Actual / Fluct
	//   OVER        Actual > Fluct (đã vượt thực tế)
	//   WITHIN      tháng đã kết thúc và không vượt
	//   WILL_EXCEED dự báo chính (Estimate theo PL / FC; không có -> Act + Fluct × (1 − share)) > Fluct (exceeds, số gốc)
	//   WITHIN      còn lại
	// PL trống KHÔNG làm dự báo null: forecast luôn có fallback theo Fluct khi có Actual và Fluct.
	public String mainStatus() {

		if (act == null || fluct == null) {
			return NO_DATA;
		}
		if (MODE_OVER.equals(mode)) {
			return STATUS_OVER;
		}
		if (closed) {
			return WITHIN;
		}

		return WILL_EXCEED.equals(forecastStatus) ? WILL_EXCEED : WITHIN;
	}

	public static final String STATUS_OVER = "OVER";

	// Actual đã vượt Fluct (chế độ OVER)
	public boolean alreadyOver() {
		return MODE_OVER.equals(mode);
	}

	// QUY TẮC ĐẾM DUY NHẤT "N khung dự báo vượt FC+Inven": dự báo vượt HOẶC đã vượt thực tế (khung đã vượt là một phần của N,
	// không cộng thêm). Mọi câu có số khung dự báo vượt đều đếm bằng hàm này, ghi bằng CmText.forecastOverCount / alreadyPart.
	public boolean overOrWillExceed() {
		return alreadyOver() || estimateWillExceed();
	}

	// 2 cách dự báo trái chiều so với Fluct (1 cách vượt, cách kia không); thiếu số -> false
	public boolean projectionsDisagree() {

		Double e = estimateOver();
		Double p = projectedOver();

		if (e == null || p == null) {
			return false;
		}

		return (Math.round(e * 10) > 0) != (Math.round(p * 10) > 0);
	}

	// % FC+Inven đã dùng để HIỂN THỊ (1 chữ số): từ Actual và Fluct đã làm tròn như trên màn hình, để 43.6 / 77.0 = 56.6%
	// (pct() trên số gốc ra 56.5%). Vượt / không vượt, tiến độ và badge vẫn dùng pct() (số gốc, giống FE).
	public Double usedPct() {
		return pctOf(act, fluct);
	}

	// Chưa vượt nhưng gần hết FC+Inven (≥ NEARLY_USED_UP_PCT) và chi nhanh hơn tiến độ (cuối tháng dùng 95% là bình thường
	// nên không cảnh báo). Test 2026-12-16: PRESS OT 37.2 / 37.5 K$ mà câu trả lời chỉ nói "chưa khung nào vượt".
	public boolean nearlyUsedUp() {

		Double used = CmText.r1(usedPct());

		return !closed && !alreadyOver() && used != null && used >= NEARLY_USED_UP_PCT
				&& FASTER_THAN_PACE.equals(paceStatus);
	}

	// value / base × 100 từ số đã làm tròn 1 chữ số; thiếu / base ≤ 0 -> null
	static Double pctOf(Double value, Double base) {

		Double v = CmText.r1(value);
		Double b = CmText.r1(base);

		if (v == null || b == null || b <= 0) {
			return null;
		}

		return v / b * 100;
	}

	private static Double overPct(Double pctOfFluct) {

		Double pct = CmText.r1(pctOfFluct);

		return pct == null ? null : CmText.r1(pct - 100);
	}

	// Dự báo cuối tháng theo tốc độ chi hiện tại (= "Nếu giữ tốc độ hiện tại"); tháng đã kết thúc -> null
	public Double projectedEom() {
		return linearForecast;
	}

	// projectedEom − Fluct (từ số đã làm tròn 1 chữ số); dương = dự báo vượt Fluct
	public Double projectedOver() {
		return linearVsFluct;
	}

	// projectedEom − FC (từ số đã làm tròn 1 chữ số); dương = dự báo vượt FC
	public Double projectedOverFc() {
		return linearVsFc;
	}

	// projectedEom / Fluct × 100 (từ số đã làm tròn 1 chữ số, khớp số K$ hiển thị); dùng để xếp hạng
	// "khung / bộ phận nào … nhất". Thiếu dự báo hoặc Fluct ≤ 0 -> null
	public Double projectedPctOfFluct() {
		return pctOf(linearForecast, fluct);
	}

	// Xếp hạng theo dự báo (tốc độ chi hiện tại) bằng % Fluct (làm tròn 1 chữ số như hiển thị) giảm dần;
	// bằng nhau -> vượt Fluct (K$) lớn hơn trước; thiếu số ở cuối
	public static final java.util.Comparator<CostMonitoringAssessment> BY_PROJECTED_PCT_DESC =
			java.util.Comparator.comparing((CostMonitoringAssessment a) -> CmText.r1(a.projectedPctOfFluct()),
							java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder()))
					.thenComparing(CostMonitoringAssessment::projectedOver,
							java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder()));

	// Như trên theo định nghĩa chính (estimate)
	public static final java.util.Comparator<CostMonitoringAssessment> BY_ESTIMATE_PCT_DESC =
			java.util.Comparator.comparing((CostMonitoringAssessment a) -> CmText.r1(a.estimatePctOfFluct()),
							java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder()))
					.thenComparing(CostMonitoringAssessment::estimateOver,
							java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder()));

	// "Vượt Fluct %" = (% Fluct đã làm tròn 1 chữ số) − 100, để "bằng 125.3% Fluct" khớp "+25.3%". Thiếu -> null
	public Double projectedOverPct() {
		return overPct(projectedPctOfFluct());
	}

	// Nhãn hiển thị cho model: xem CmText (không gửi các mã ở đây ra ngoài)
}
