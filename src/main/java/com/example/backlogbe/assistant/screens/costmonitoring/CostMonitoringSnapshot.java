package com.example.backlogbe.assistant.screens.costmonitoring;

import com.example.backlogbe.assistant.screens.costmonitoring.repository.CostWorkingDateRepository.DailyRatio;
import com.example.backlogbe.dto.costmonitoring.CostChartDto;
import com.example.backlogbe.dto.costmonitoring.CostChartPointDto;
import com.example.backlogbe.dto.costmonitoring.CostMonitoringChartResponse;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;

// =========================================================
// Dữ liệu chart Cost Monitoring của 1 tháng + các giá trị dẫn xuất
// dùng chung cho context provider và tool.
//
// D: ngày (trong tháng) mới nhất có Actual ở bất kỳ khung nào.
//    Chưa có Actual nào -> số ngày đã qua theo lịch (dFromActual = false).
// N: số ngày trong tháng.
// nonWorkingDays: ngày nghỉ trong tháng (WD_Office = 0, cùng lịch với target theo ngày của màn hình chi tiết);
//    rỗng (không đọc được lịch) -> coi mọi ngày là ngày làm việc.
// ratios: Ratio Sale&Inven theo ngày (ngày 1 -> RatioTrendTool.lastRatioDay), đọc CÙNG LÚC với chart. Mọi nơi
//    lấy Ratio từ đây, không query riêng: FC+Inven = FC × (1 + Ratio) phải khớp nhau (test 2026-12-23: Ratio đổi lúc 08:30,
//    chart còn trong cache 3 phút -> câu trả lời ghi Ratio mới cạnh FC+Inven cũ). null = đọc Ratio bị lỗi.
// monthClosed(): tháng đang xem < tháng hiện tại, hoặc D = N.
// =========================================================
public record CostMonitoringSnapshot(
		CostMonitoringChartResponse response,
		YearMonth month,
		LocalDate today,
		int d,
		int n,
		boolean dFromActual,
		Set<LocalDate> nonWorkingDays,
		NavigableMap<LocalDate, DailyRatio> ratios
) {

	public static final List<String> DIVS = List.of("PRESS", "MOLD", "GUIDE");
	public static final List<String> COSTS = List.of("OT", "T&SL", "RM");

	// Tên bộ phận (dùng với model) <-> mã Div trong SP
	private static final Map<String, String> DIV_CODE = Map.of(
			"PRESS", "PR",
			"MOLD", "MO",
			"GUIDE", "GUIDE"
	);

	private static final Map<String, String> DIV_NAME = Map.of(
			"PR", "PRESS",
			"MO", "MOLD",
			"GUIDE", "GUIDE"
	);

	// Cost center trực tiếp của từng bộ phận (sql/02_fn_cost_actual_daily.sql)
	public static final Map<String, List<String>> DIV_COST_CENTERS = Map.of(
			"PRESS", List.of("614100"),
			"MOLD", List.of("614200"),
			"GUIDE", List.of("614600", "614700")
	);

	public static CostMonitoringSnapshot of(
			CostMonitoringChartResponse response,
			LocalDate today
	) {
		return of(response, today, Set.of());
	}

	public static CostMonitoringSnapshot of(
			CostMonitoringChartResponse response,
			LocalDate today,
			Set<LocalDate> nonWorkingDays
	) {
		return of(response, today, nonWorkingDays, Collections.emptyNavigableMap());
	}

	public static CostMonitoringSnapshot of(
			CostMonitoringChartResponse response,
			LocalDate today,
			Set<LocalDate> nonWorkingDays,
			NavigableMap<LocalDate, DailyRatio> ratios
	) {

		YearMonth month = YearMonth.parse(response.month());
		int n = month.lengthOfMonth();

		LocalDate latestActual = null;

		for (CostChartDto chart : response.charts()) {
			for (CostChartPointDto point : chart.points()) {
				if (point.actMtd() != null && point.date() != null
						&& (latestActual == null || point.date().isAfter(latestActual))) {
					latestActual = point.date();
				}
			}
		}

		if (latestActual != null && YearMonth.from(latestActual).equals(month)) {
			return new CostMonitoringSnapshot(response, month, today, latestActual.getDayOfMonth(), n, true, nonWorkingDays, ratios);
		}

		return new CostMonitoringSnapshot(response, month, today, elapsedDays(month, today), n, false, nonWorkingDays, ratios);
	}

	// Như ratios, đọc lỗi -> rỗng (nơi chỉ hiển thị thêm Ratio, thiếu thì bỏ qua)
	public NavigableMap<LocalDate, DailyRatio> ratiosOrEmpty() {
		return ratios == null ? Collections.emptyNavigableMap() : ratios;
	}

	// Tháng hiện tại -> ngày hôm nay; tháng đã qua -> N; tháng tương lai -> 0
	private static int elapsedDays(YearMonth month, LocalDate today) {

		YearMonth current = YearMonth.from(today);

		if (month.equals(current)) {
			return today.getDayOfMonth();
		}

		return month.isBefore(current) ? month.lengthOfMonth() : 0;
	}


	// Tháng đã kết thúc: tháng đang xem < tháng hiện tại, hoặc D = N
	public boolean monthClosed() {
		return month.isBefore(YearMonth.from(today)) || d >= n;
	}


	// =========================================================
	// NGÀY LÀM VIỆC (tiến độ) – cùng cách tính CostMonitoringDetailService.buildPace ("FC+Inven MTD" trên màn hình)
	// =========================================================

	// Số ngày làm việc cả tháng (≥ 1)
	public int workingDays() {
		return Math.max(1, workingDaysTo(n));
	}

	// Số ngày làm việc từ ngày 1 đến hết ngày day
	public int workingDaysTo(int day) {

		int count = 0;

		for (int i = 1; i <= Math.min(day, n); i++) {
			if (!nonWorkingDays.contains(month.atDay(i))) {
				count++;
			}
		}

		return count;
	}

	// Phần tháng đã qua theo ngày làm việc (0..1)
	public double elapsedShare(int day) {
		return (double) workingDaysTo(day) / workingDays();
	}


	// =========================================================
	// LOOKUP
	// =========================================================

	public CostChartDto find(String div, String cost) {

		String code = DIV_CODE.get(div);

		for (CostChartDto chart : response.charts()) {
			if (chart.div() != null
					&& chart.div().trim().toUpperCase(Locale.ROOT).equals(code)
					&& cost.equals(chart.chart())) {
				return chart;
			}
		}

		return null;
	}

	public static String divName(String divCode) {

		if (divCode == null) {
			return "";
		}

		String upper = divCode.trim().toUpperCase(Locale.ROOT);

		return DIV_NAME.getOrDefault(upper, upper);
	}


	// =========================================================
	// VALUE
	// =========================================================

	// Fluct của cả tháng = giá trị khác null cuối cùng (nhãn đỏ cuối đường trên chart)
	public static Double fluct(CostChartDto chart) {

		Double value = null;

		for (CostChartPointDto point : chart.points()) {
			if (point.fluctTgt() != null) {
				value = point.fluctTgt();
			}
		}

		return value;
	}

	// Act MTD tại ngày day (null nếu ngày đó chưa có actual)
	public Double actAt(CostChartDto chart, int day) {

		if (day < 1 || day > n) {
			return null;
		}

		LocalDate date = month.atDay(day);

		for (CostChartPointDto point : chart.points()) {
			if (date.equals(point.date())) {
				return point.actMtd();
			}
		}

		return null;
	}

	// Ngày (trong tháng) mới nhất khung này có Act MTD; chưa có -> 0
	public int lastActualDay(CostChartDto chart) {

		int day = 0;

		for (CostChartPointDto point : chart.points()) {
			if (point.actMtd() != null && point.date() != null
					&& YearMonth.from(point.date()).equals(month)) {
				day = Math.max(day, point.date().getDayOfMonth());
			}
		}

		return day;
	}

	// Estimate cuối tháng; Est null -> Actual cả tháng; cả hai null (vd OT) -> null
	public static Double estimate(CostChartDto chart) {
		return chart.estMonthEnd() != null ? chart.estMonthEnd() : chart.actMtdLatest();
	}

	// Est của SP tính theo FC (PL_TGT null nhưng có Est)
	public static boolean estimateByFc(CostChartDto chart) {
		return chart.plTgt() == null && chart.estMonthEnd() != null;
	}

	// Estimate (MTD) của SP tại 1 ngày (đường Estimate trên chart); không có -> null
	public static Double estimateAt(CostChartDto chart, LocalDate date) {

		for (CostChartPointDto point : chart.points()) {
			if (date.equals(point.date())) {
				return point.estMtd();
			}
		}

		return null;
	}

	// Fluct của chính 1 ngày (tooltip chart); không có -> null
	public static Double fluctAt(CostChartDto chart, LocalDate date) {

		for (CostChartPointDto point : chart.points()) {
			if (date.equals(point.date())) {
				return point.fluctTgt();
			}
		}

		return null;
	}

	/*
	 * Ngày dự kiến vượt Fluct theo đường Estimate: ngày đầu tiên SAU ngày có Actual cuối mà
	 *   Estimate (MTD) > Fluct của chính ngày đó (CostMonitoringAssessment.exceeds: số gốc, giống FE).
	 * null khi: chưa có Actual / Estimate (vd OT), Actual ngày cuối đã vượt Fluct (đã vượt thực tế),
	 *   hoặc Estimate không vượt Fluct đến hết tháng.
	 */
	public static LocalDate estimateCrossDay(CostChartDto chart) {

		LocalDate lastAct = null;
		Double lastActValue = null;
		Double lastActFluct = null;

		for (CostChartPointDto point : chart.points()) {
			if (point.actMtd() != null && point.date() != null
					&& (lastAct == null || point.date().isAfter(lastAct))) {
				lastAct = point.date();
				lastActValue = point.actMtd();
				lastActFluct = point.fluctTgt();
			}
		}

		if (lastAct == null || lastActFluct == null || CostMonitoringAssessment.exceeds(lastActValue, lastActFluct)) {
			return null;
		}

		LocalDate cross = null;

		for (CostChartPointDto point : chart.points()) {
			if (point.date() == null || !point.date().isAfter(lastAct)
					|| point.estMtd() == null || point.fluctTgt() == null) {
				continue;
			}
			if (CostMonitoringAssessment.exceeds(point.estMtd(), point.fluctTgt())
					&& (cross == null || point.date().isBefore(cross))) {
				cross = point.date();
			}
		}

		return cross;
	}

	// "24/11"
	public static String ddmm(LocalDate date) {
		return String.format(Locale.ROOT, "%02d/%02d", date.getDayOfMonth(), date.getMonthValue());
	}

	public static String fmt(Double value) {

		if (value == null || value.isNaN() || value.isInfinite()) {
			return "";
		}

		return String.format(Locale.ROOT, "%.1f", value);
	}
}
