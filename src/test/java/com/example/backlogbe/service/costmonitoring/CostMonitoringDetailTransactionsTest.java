package com.example.backlogbe.service.costmonitoring;

import com.example.backlogbe.assistant.screens.costmonitoring.CostMonitoringSnapshot;
import com.example.backlogbe.assistant.screens.costmonitoring.CostMonitoringSnapshotLoader;
import com.example.backlogbe.assistant.screens.costmonitoring.repository.CostTopItemsRepository;
import com.example.backlogbe.dto.costmonitoring.CostChartDto;
import com.example.backlogbe.dto.costmonitoring.CostChartPointDto;
import com.example.backlogbe.dto.costmonitoring.CostDetailResponse;
import com.example.backlogbe.dto.costmonitoring.CostMonitoringChartResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

// /detail?transactions=false không đụng bảng giao dịch; mặc định chỉ 1 truy vấn cho cả trang + tổng
class CostMonitoringDetailTransactionsTest {

	private final CostMonitoringSnapshotLoader loader = mock(CostMonitoringSnapshotLoader.class);
	private final CostTopItemsRepository items = mock(CostTopItemsRepository.class);
	private final CostMonitoringDetailService service = new CostMonitoringDetailService(loader, items);

	@BeforeEach
	void setUp() {
		List<CostChartPointDto> points = List.of(
				new CostChartPointDto(LocalDate.of(2026, 12, 1), 3.0, 4.0, 4.0, 80.0),
				new CostChartPointDto(LocalDate.of(2026, 12, 2), 6.0, 10.0, 10.0, 80.0)
		);
		CostMonitoringChartResponse response = new CostMonitoringChartResponse("2026-12", null, "K$", List.of(
				new CostChartDto("MO", "T&SL", 90.0, 86.0, 0.0, 10.0, 87.0, points, null),
				new CostChartDto("MO", "OT", 20.0, 19.0, 0.0, null, null, List.of(), null)
		));
		when(loader.load(any(), any(), anyBoolean())).thenReturn(CostMonitoringSnapshot.of(
				response, LocalDate.of(2026, 12, 3), Set.of(LocalDate.of(2026, 12, 13), LocalDate.of(2026, 12, 6))));
		when(items.findFilteredPage(any(), any(), any(), any(), any(), anyInt(), anyInt()))
				.thenReturn(new CostTopItemsRepository.FilteredPage(401, 7.5, List.of()));
	}

	private CostDetailResponse detail(String chart, boolean transactions) {
		return service.getDetail("MO", chart, "2026-12", null, null, 0, 200, false, transactions);
	}

	@Test
	void withoutTransactionsReturnsKpiAndDailyOnly() {
		CostDetailResponse detail = detail("T&SL", false);

		assertNull(detail.transactions());
		assertEquals(10.0, detail.kpi().actMtd());
		assertEquals(LocalDate.of(2026, 12, 2), detail.asOfDate());
		assertEquals(2, detail.daily().size());
		// lấy từ snapshot, tăng dần
		assertEquals(List.of(LocalDate.of(2026, 12, 6), LocalDate.of(2026, 12, 13)), detail.nonWorkingDays());
		verifyNoInteractions(items);
	}

	@Test
	void defaultLoadsPageAndTotalsInOneQuery() {
		CostDetailResponse.TransactionPage page = detail("T&SL", true).transactions();

		assertEquals(401, page.totalElements());
		assertEquals(3, page.totalPages());
		assertEquals(7.5, page.totalAmountK());
		assertEquals(2.5, page.allocationK());
		verify(items, times(1)).findFilteredPage(any(), any(), any(), any(), any(), anyInt(), anyInt());
		verifyNoMoreInteractions(items);
	}

	// OT không có giao dịch: trang rỗng (không phải null) để FE không gọi tiếp
	@Test
	void otReturnsEmptyPageNotNull() {
		CostDetailResponse.TransactionPage page = detail("OT", false).transactions();

		assertNotNull(page);
		assertTrue(page.items().isEmpty());
		verifyNoInteractions(items);
	}
}
