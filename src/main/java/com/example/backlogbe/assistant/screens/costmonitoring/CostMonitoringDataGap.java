package com.example.backlogbe.assistant.screens.costmonitoring;

import com.example.backlogbe.dto.costmonitoring.CostChartDto;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;

import static com.example.backlogbe.assistant.screens.costmonitoring.CmText.t;

// =========================================================
// CẢNH BÁO THIẾU SỐ HÔM QUA (suy từ Actual theo ngày của snapshot, không truy vấn thêm)
//
// Dòng xuất kho của hôm qua có thể chưa về đủ vào buổi sáng. sp_CostMonitoringChart coi phần thiếu là chi 0 nên
// Actual và Estimate thấp đi (eval 2026-12-23 07:03: 8/9 -> 6/9 khung dự báo vượt).
//
// Chỉ xét khi: tháng đang xem = tháng hiện tại, hôm qua thuộc tháng này và là ngày làm việc (WD_Office).
// T&SL / RM: tổng chi hôm qua của 3 bộ phận so với trung bình các ngày làm việc trước đó có chi (cần ≥ 3 ngày):
//   làm tròn = 0.0 K$ -> NONE (chưa có khoản nào); < 30% trung bình -> LOW (thấp bất thường); còn lại -> không cảnh báo.
// RM chưa có dòng nào của hôm qua: SP đã dừng ở ngày cuối có số -> không cảnh báo.
// OT: nạp theo file, SP dừng ở ngày cuối có số -> không xét.
// Ngày chi thấp thật cũng có thể bị báo -> câu chữ luôn là "có thể".
// =========================================================
record CostMonitoringDataGap(LocalDate day, State tsl, State rm) {

	enum State {
		NONE, LOW
	}

	private static final double LOW_SHARE = 0.3;
	private static final int MIN_BASE_DAYS = 3;
	private static final double ZERO_K = 0.05;

	// null = không có dấu hiệu thiếu số
	static CostMonitoringDataGap of(CostMonitoringSnapshot snapshot) {

		LocalDate yesterday = snapshot.today().minusDays(1);

		// nonWorkingDays rỗng = không đọc được lịch: không phân biệt được ngày nghỉ -> không cảnh báo
		if (!YearMonth.from(snapshot.today()).equals(snapshot.month())
				|| !YearMonth.from(yesterday).equals(snapshot.month())
				|| snapshot.nonWorkingDays().isEmpty()
				|| snapshot.nonWorkingDays().contains(yesterday)) {
			return null;
		}

		State tsl = state(snapshot, "T&SL", yesterday.getDayOfMonth());
		State rm = state(snapshot, "RM", yesterday.getDayOfMonth());

		return tsl == null && rm == null ? null : new CostMonitoringDataGap(yesterday, tsl, rm);
	}

	private static State state(CostMonitoringSnapshot snapshot, String cost, int day) {

		List<CostChartDto> charts = snapshot.response().charts().stream()
				.filter(c -> cost.equals(c.chart()) && snapshot.actAt(c, day) != null)
				.toList();

		if (charts.isEmpty()) {
			return null;
		}

		double sum = 0;
		int count = 0;

		for (int i = 1; i < day; i++) {
			double amount = spent(snapshot, charts, i);
			if (amount >= ZERO_K && !snapshot.nonWorkingDays().contains(snapshot.month().atDay(i))) {
				sum += amount;
				count++;
			}
		}

		if (count < MIN_BASE_DAYS) {
			return null;
		}

		double last = spent(snapshot, charts, day);

		return last < ZERO_K ? State.NONE : last < sum / count * LOW_SHARE ? State.LOW : null;
	}

	// Tổng chi trong ngày của các khung = hiệu Act MTD
	private static double spent(CostMonitoringSnapshot snapshot, List<CostChartDto> charts, int day) {

		double total = 0;

		for (CostChartDto chart : charts) {
			Double act = snapshot.actAt(chart, day);
			if (act != null) {
				Double before = snapshot.actAt(chart, day - 1);
				total += act - (before == null ? 0 : before);
			}
		}

		return total;
	}

	State state(String cost) {
		return "T&SL".equals(cost) ? tsl : "RM".equals(cost) ? rm : null;
	}

	// "số ngày 22/12 có thể chưa đủ (T&SL chưa có khoản chi nào, RM thấp bất thường) nên Actual và dự báo T&SL, RM …"
	String text(String lang) {

		List<String> details = new ArrayList<>();
		List<String> costs = new ArrayList<>();

		for (String cost : List.of("T&SL", "RM")) {
			State state = state(cost);
			if (state != null) {
				costs.add(cost);
				details.add(cost + (state == State.NONE
						? t(lang, " chưa có khoản chi nào", " has no spending recorded")
						: t(lang, " thấp bất thường so với các ngày trước", " is unusually low versus earlier days")));
			}
		}

		String date = CostMonitoringSnapshot.ddmm(day);
		String names = String.join(", ", costs);

		return t(lang, "số ngày " + date + " có thể chưa đủ (" + String.join("; ", details) + "), nên Actual và dự báo "
						+ names + " có thể thấp hơn thực tế. Nên xem lại khi số của ngày này đã về đủ.",
				"data for " + date + " may be incomplete (" + String.join("; ", details) + "), so Actual and forecast for "
						+ names + " may be lower than reality. Check again once that day's data is complete.");
	}
}
