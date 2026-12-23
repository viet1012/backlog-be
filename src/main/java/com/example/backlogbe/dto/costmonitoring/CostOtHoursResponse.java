package com.example.backlogbe.dto.costmonitoring;

import java.time.LocalDate;
import java.util.List;

/*
 * GET /api/cost-monitoring/ot/hours?div=PR&month=yyyy-MM
 *
 * Giờ OT theo ngày của 1 bộ phận (view HR), khác Actual OT (K$) nạp từ Excel.
 * days      : tăng dần, chỉ ngày có dòng trong view và trước hôm nay; ngày không có dòng thì không trả.
 * firstDate / lastDate : ngày đầu / cuối có dòng; null = tháng này không có số.
 *             firstDate sau ngày 1 = nguồn chỉ có 1 phần tháng -> totalHours không phải cả tháng.
 * avgHours  : totalHours / số ngày có OT > 0; null khi không có ngày nào.
 */
public record CostOtHoursResponse(
		String month,
		String div,
		String unit,
		LocalDate firstDate,
		LocalDate lastDate,
		Double totalHours,
		Double avgHours,
		List<Day> days
) {

	public static final String UNIT = "h";

	public record Day(
			LocalDate date,
			double hours
	) {
	}
}
