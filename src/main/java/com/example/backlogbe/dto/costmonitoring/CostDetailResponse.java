package com.example.backlogbe.dto.costmonitoring;

import java.time.LocalDate;
import java.util.List;

/*
 * GET /api/cost-monitoring/detail – chi tiết 1 ô (div × chart × tháng) cho drawer.
 *
 * div: PR | MO | Guide        chart: OT | T&SL | RM   (cùng mã với /chart – CostChartDto)
 * asOfDate: ngày có actual mới nhất của ô (T&SL ~ hôm qua, RM ~ ngày cuối có dữ liệu); null = chưa có actual
 * kpi     : số K$ làm tròn 1 chữ số; chênh lệch tính từ số đã làm tròn
 * daily   : ngày 1 -> asOfDate; Σ daily = kpi.actMtd (cùng số làm tròn)
 * transactions: dòng xuất kho trực tiếp; T&SL thêm dòng chi phí chung F2 / HT2 / HT-G × tỷ lệ (share). OT luôn rỗng
 * nonWorkingDays: ngày nghỉ trong cả tháng (F2_Working_Date.WD_Office = 0, vd Chủ nhật; ngày không có dòng
 *                 = làm việc). Target ngày = FC+Inven / số ngày làm việc, ngày nghỉ target = 0
 *                 (giống sheet MO_Asakai).
 *                 Lỗi đọc lịch -> rỗng (coi mọi ngày là ngày làm việc).
 */
public record CostDetailResponse(
		String month,
		String div,
		String chart,
		String simuWeek,
		String unit,
		int daysInMonth,
		LocalDate asOfDate,
		boolean monthClosed,
		Kpi kpi,
		List<Daily> daily,
		TransactionPage transactions,
		List<LocalDate> nonWorkingDays,
		Pace pace
) {

	/*
	 * Target phân bổ theo ngày làm việc (giống chart "Cost By Day" của Morning Report / Asakai):
	 *   workingDays        : số ngày làm việc cả tháng (trừ nonWorkingDays)
	 *   workingDaysElapsed : số ngày làm việc từ ngày 1 -> asOfDate (0 khi chưa có actual)
	 *   fcMtd / fluctMtd   : FC / FC+Inven × workingDaysElapsed / workingDays (target đến asOfDate)
	 *   actVsFluctMtdPct   : Act MTD / fluctMtd × 100 (>100 = chi nhanh hơn target tới nay); null khi thiếu số
	 *   days               : đủ mọi ngày trong tháng (kể cả tương lai), xem PaceDay
	 * FC+Inven dùng giá trị mới nhất (kpi.fluct) cho cả tháng.
	 */
	public record Pace(
			int workingDays,
			int workingDaysElapsed,
			Double fcMtd,
			Double fluctMtd,
			Double actVsFluctMtdPct,
			List<PaceDay> days
	) {
	}

	/*
	 * 1 ngày của tháng:
	 *   working    : ngày làm việc (false = nhà máy nghỉ)
	 *   dayTarget  : FC+Inven / workingDays; ngày nghỉ = 0 (null khi không có FC+Inven)
	 *   fcCum      : FC lũy kế tới hết ngày đó = FC × (số ngày làm việc tới ngày đó) / workingDays
	 *   fluctCum   : FC+Inven lũy kế tương tự (ngày cuối tháng = FC+Inven cả tháng)
	 */
	public record PaceDay(
			LocalDate date,
			boolean working,
			Double dayTarget,
			Double fcCum,
			Double fluctCum
	) {
	}

	public static final String STATUS_OVER = "OVER";
	public static final String STATUS_OK = "OK";

	/*
	 * fc, fluct           : FC TGT, Fluct cả tháng (giá trị Fluct mới nhất, giống nhãn cuối đường chart)
	 * ratioPct            : Ratio Sale&Inven mới nhất của bộ phận, % (Fluct = FC × (1 + Ratio))
	 * actMtd              : Actual lũy kế đến asOfDate (null = chưa có actual, vd OT)
	 * estimateEom         : Estimate cuối tháng (đường Estimate theo PL, PL null thì theo FC; tháng đã qua = Actual);
	 *                       null = chưa có (vd OT) -> FE hiển thị "-"
	 * estimateNote        : "(theo FC)" khi PL_TGT null mà có Estimate (tháng đang diễn ra); còn lại null
	 * pctOfFluct          : Actual / Fluct × 100 (1 chữ số, như badge)
	 * currentRate         : tốc độ chi hiện tại = Actual / số ngày làm việc (WD_Office) đến asOfDate (K$/ngày làm việc, 2 chữ số)
	 * projectedEom        : dự báo cuối tháng theo tốc độ chi hiện tại = currentRate × số ngày làm việc cả tháng
	 *                       (tháng đã kết thúc = Actual cả tháng)
	 * projectedOver       : projectedEom − Fluct (dương = dự báo vượt Fluct)
	 * projectedOverFc     : projectedEom − FC
	 * status              : OVER (Actual > Fluct) | OK; null khi chưa có Actual hoặc Fluct
	 */
	public record Kpi(
			Double fc,
			Double fluct,
			Double ratioPct,
			Double actMtd,
			Double estimateEom,
			String estimateNote,
			Double pctOfFluct,
			Double currentRate,
			Double projectedEom,
			Double projectedOver,
			Double projectedOverFc,
			String status
	) {
	}

	/*
	 * 1 ngày:
	 *   daily      = cumulative hôm nay − cumulative hôm trước (âm = trả hàng / điều chỉnh)
	 *   cumulative = Actual lũy kế (K$, 1 chữ số)
	 *   ratioPct   = Ratio của bộ phận ngày đó, % (null = không có trong F2_Working_Date)
	 *   fluct      = Fluct tính tại ngày đó (giống tooltip chart)
	 *   diff       = cumulative − fluct (dương = vượt Fluct, âm = còn dư)
	 */
	public record Daily(
			LocalDate date,
			Double daily,
			Double cumulative,
			Double ratioPct,
			Double fluct,
			Double diff
	) {
	}

	/*
	 * from / to   : khoảng ngày đã lọc (to = asOfDate, cùng mốc với Actual; date filter -> from = to = date)
	 * totalAmountK: tổng thành tiền mọi dòng thỏa bộ lọc (không chỉ trang hiện tại), K$ 2 chữ số
	 * Cả object null: /detail?transactions=false (chưa tải, FE gọi /detail/transactions)
	 * allocationK : actMtd − totalAmountK cả kỳ = phần Actual không có trong bảng (bình thường chỉ lệch làm tròn < 0.1);
	 *               null khi lọc theo ngày
	 */
	public record TransactionPage(
			LocalDate from,
			LocalDate to,
			int page,
			int size,
			long totalElements,
			int totalPages,
			Double totalAmountK,
			Double allocationK,
			List<Transaction> items
	) {

		public static TransactionPage empty(int page, int size) {
			return new TransactionPage(null, null, page, size, 0, 0, null, null, List.of());
		}

		public TransactionPage withAllocationK(Double value) {
			return new TransactionPage(from, to, page, size, totalElements, totalPages, totalAmountK, value, items);
		}
	}

	/*
	 * 1 dòng xuất kho (KVH.dbo.CostTool / CostRm):
	 *   code / name = mã vật tư (part) / tên ([Text]); qty, qtyUnit; unitPrice (đơn giá);
	 *   amount = thành tiền ($, như bảng nguồn), amountK = amount / 1000;
	 *   costCenter / costCenterName = PLcostcenter / PLcostcentername; machine.
	 *   returns = vật tư này (cùng Code + cost center) có trả kho trong kỳ; null = không có.
	 *             Bảng xếp các dòng của nhóm liền nhau (xuất trước, trả sau) theo tiền ròng của nhóm.
	 *   share = dòng chi phí chung (T&SL): tỷ lệ bộ phận chịu (0..1), amount / amountK / returns đã nhân tỷ lệ,
	 *           qty / unitPrice giữ như nguồn; null = dòng trực tiếp.
	 */
	public record Transaction(
			LocalDate date,
			String code,
			String name,
			String category,
			Double qty,
			String qtyUnit,
			Double unitPrice,
			Double amount,
			Double amountK,
			String costCenter,
			String costCenterName,
			String machine,
			Returns returns,
			Double share
	) {
	}

	/*
	 * Tổng cả kỳ của nhóm cùng Code + cost center (không theo bộ lọc của bảng):
	 *   issuedQty / returnedQty : SL xuất / SL trả kho (số dương)
	 *   issuedK / returnedK     : thành tiền xuất / trả, K$ 3 chữ số
	 *   netK                    : issuedK − returnedK (còn dùng; 0 = trả hết)
	 *   fullyReturned           : returnedK ≥ issuedK (trả hết)
	 */
	public record Returns(
			Double issuedQty,
			Double returnedQty,
			Double issuedK,
			Double returnedK,
			Double netK,
			boolean fullyReturned
	) {
	}
}
