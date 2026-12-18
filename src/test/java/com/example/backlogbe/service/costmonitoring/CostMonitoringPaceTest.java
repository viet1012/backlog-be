package com.example.backlogbe.service.costmonitoring;

import com.example.backlogbe.dto.costmonitoring.CostDetailResponse;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

// Target theo ngày làm việc – số đối chiếu chart "Tools Cost By Day" (Morning Report):
// FC_Adjust 143.7, tháng 12/2026 nghỉ Chủ nhật (6, 13, 20, 27) -> 27 ngày làm việc,
// tới ngày 9: 8 ngày làm việc -> FC_Adjust_MTD 42.6; Act 58.0 -> Ratio 136.1%.
class CostMonitoringPaceTest {

	private static final YearMonth DEC = YearMonth.of(2026, 12);
	private static final List<LocalDate> SUNDAYS = List.of(DEC.atDay(6), DEC.atDay(13), DEC.atDay(20), DEC.atDay(27));

	private static CostDetailResponse.Kpi kpi(Double fc, Double fluct, Double act) {
		return new CostDetailResponse.Kpi(fc, fluct, null, act, null, null, null, null, null, null, null, null);
	}

	@Test
	void spreadsTargetOverWorkingDays() {

		CostDetailResponse.Pace pace = CostMonitoringDetailService.buildPace(DEC, DEC.atDay(9), SUNDAYS, kpi(160.3, 143.7, 58.0));

		assertEquals(27, pace.workingDays());
		assertEquals(8, pace.workingDaysElapsed());
		assertEquals(42.58, pace.fluctMtd());
		assertEquals(136.2, pace.actVsFluctMtdPct());
		assertEquals(31, pace.days().size());

		CostDetailResponse.PaceDay day6 = pace.days().get(5);
		assertFalse(day6.working());
		assertEquals(0.0, day6.dayTarget());
		// ngày nghỉ không cộng thêm: lũy kế ngày 6 = ngày 5
		assertEquals(pace.days().get(4).fluctCum(), day6.fluctCum());

		assertEquals(5.32, pace.days().get(0).dayTarget());
		assertEquals(143.7, pace.days().get(30).fluctCum());
		assertEquals(160.3, pace.days().get(30).fcCum());
	}

	// Ratio đổi từng ngày (như sheet MO_Asakai): TGT/day ngày đã qua = chênh lệch New TGT lũy kế,
	// ngày nghỉ có Ratio giảm -> âm; ngày còn lại = phần FC+Inven chưa dùng / ngày làm việc còn lại
	@Test
	void pastDaysFollowDailyRatio() {

		java.util.Map<LocalDate, Double> fluct = new java.util.HashMap<>();
		for (int d = 1; d <= 31; d++) {
			fluct.put(DEC.atDay(d), d < 13 ? 81.0 : 77.0);
		}

		CostDetailResponse.Pace pace = CostMonitoringDetailService.buildPace(
				DEC, DEC.atDay(15), SUNDAYS, kpi(90.0, 77.0, 43.6), fluct);

		assertEquals(27, pace.workingDays());
		assertEquals(13, pace.workingDaysElapsed());
		// ngày 1: 81 × 1/27
		assertEquals(3.0, pace.days().get(0).dayTarget());
		// ngày 12 (11 ngày làm việc): 81 × 11/27 = 33.0
		assertEquals(33.0, pace.days().get(11).fluctCum());
		// ngày 13 (CN, Ratio giảm): 77 × 11/27 − 33.0 = −1.63
		assertEquals(-1.63, pace.days().get(12).dayTarget());
		// MTD tới ngày 15: 77 × 13/27 = 37.07; Ratio = 43.6 / 37.07
		assertEquals(37.07, pace.fluctMtd());
		assertEquals(117.6, pace.actVsFluctMtdPct());
		// ngày còn lại (16 → 31 trừ CN 20, 27 = 14 ngày): (77 − 43.6) / 14 = 2.39 -> chi đúng mức này cuối tháng = 77
		assertEquals(2.39, pace.days().get(20).dayTarget());
		assertEquals(0.0, pace.days().get(19).dayTarget());
		// đường FC+Inven lũy kế giữ nguyên, cuối tháng = 77
		assertEquals(77.0, pace.days().get(30).fluctCum());
	}

	// Đã chi quá cả FC+Inven tháng -> ngày còn lại không còn ngân sách
	@Test
	void remainingTargetIsZeroWhenAlreadyOver() {

		CostDetailResponse.Pace pace = CostMonitoringDetailService.buildPace(DEC, DEC.atDay(15), SUNDAYS, kpi(90.0, 77.0, 80.0));

		assertEquals(0.0, pace.days().get(20).dayTarget());
		// ngày đã qua vẫn theo FC+Inven: 77 / 27
		assertEquals(2.85, pace.days().get(0).dayTarget());
	}

	@Test
	void noActualYet() {

		CostDetailResponse.Pace pace = CostMonitoringDetailService.buildPace(DEC, null, List.of(), kpi(100.0, null, null));

		assertEquals(31, pace.workingDays());
		assertEquals(0, pace.workingDaysElapsed());
		assertEquals(0.0, pace.fcMtd());
		assertNull(pace.fluctMtd());
		assertNull(pace.actVsFluctMtdPct());
		assertNull(pace.days().get(0).dayTarget());
	}
}
