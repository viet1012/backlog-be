package com.example.backlogbe.service.costmonitoring;

import com.example.backlogbe.dto.costmonitoring.CostOtHoursResponse;
import com.example.backlogbe.dto.costmonitoring.CostOtHoursResponse.Day;
import com.example.backlogbe.repository.costmonitoring.CostOtHoursRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;

// =========================================================
// GIỜ OT THEO NGÀY (chart dưới "Chi tiết theo ngày" của khung OT)
//
// Nguồn: view HR vw_HR_OT_Daily (CostOtHoursRepository) – độc lập với Actual OT (K$) trong CostOtDaily.
// Chỉ lấy tới hôm qua (như Actual OT): view trả 0 cho hôm nay khi chưa có số.
// =========================================================
@Service
@RequiredArgsConstructor
public class CostOtHoursService {

	// Mã chuẩn của API -> giá trị cột div trong view
	private static final Map<String, String> VIEW_DIV = Map.of(
			"PR", "Press",
			"MO", "Mold",
			"Guide", "Guide"
	);

	private final CostOtHoursRepository repository;


	public CostOtHoursResponse getHours(String div, String month) {

		String safeDiv = requireDiv(div);
		YearMonth ym = parseMonth(month);

		LocalDate from = ym.atDay(1);
		LocalDate yesterday = LocalDate.now().minusDays(1);
		LocalDate to = ym.atEndOfMonth().isAfter(yesterday) ? yesterday : ym.atEndOfMonth();

		// Tháng tương lai / ngày 1 của tháng hiện tại: chưa có ngày nào
		List<Day> days = from.isAfter(to)
				? List.of()
				: repository.findDaily(VIEW_DIV.get(safeDiv), from, to).stream()
						.map(d -> new Day(d.date(), r2(d.hours())))
						.toList();

		double total = days.stream().mapToDouble(Day::hours).sum();
		long otDays = days.stream().filter(d -> d.hours() > 0).count();

		return new CostOtHoursResponse(
				ym.toString(),
				safeDiv,
				CostOtHoursResponse.UNIT,
				days.isEmpty() ? null : days.get(0).date(),
				days.isEmpty() ? null : days.get(days.size() - 1).date(),
				days.isEmpty() ? null : r2(total),
				otDays == 0 ? null : r2(total / otDays),
				days
		);
	}


	// =========================================================
	// PARAM
	// =========================================================

	private static String requireDiv(String value) {

		String trimmed = value == null ? "" : value.trim();

		return CostMonitoringService.DIVS.stream()
				.filter(code -> code.equalsIgnoreCase(trimmed))
				.findFirst()
				.orElseThrow(() -> new IllegalArgumentException(
						"div must be one of " + String.join(", ", CostMonitoringService.DIVS) + "."));
	}

	// null / rỗng -> tháng hiện tại; nhận cả yyyy.MM như /detail
	private static YearMonth parseMonth(String value) {

		if (value == null || value.isBlank()) {
			return YearMonth.now();
		}

		try {
			return YearMonth.parse(value.trim().replace('.', '-'));
		} catch (DateTimeParseException e) {
			throw new IllegalArgumentException("month must be yyyy-MM.");
		}
	}

	private static double r2(double value) {
		return Math.round(value * 100.0) / 100.0;
	}
}
