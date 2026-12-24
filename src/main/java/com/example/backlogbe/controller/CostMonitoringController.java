package com.example.backlogbe.controller;

import com.example.backlogbe.auth.CurrentUser;
import com.example.backlogbe.auth.Perm;
import com.example.backlogbe.auth.RequirePerm;
import com.example.backlogbe.assistant.screens.costmonitoring.CostChartForecasts;
import com.example.backlogbe.assistant.screens.costmonitoring.CostMonitoringSnapshotLoader;
import com.example.backlogbe.assistant.screens.costmonitoring.repository.CostTransactionFilter;
import com.example.backlogbe.dto.costmonitoring.CostDetailResponse;
import com.example.backlogbe.dto.costmonitoring.CostTransactionFacetsResponse;
import com.example.backlogbe.dto.costmonitoring.CostDetailResponse.TransactionPage;
import com.example.backlogbe.dto.costmonitoring.CostMonitoringChartResponse;
import com.example.backlogbe.dto.costmonitoring.CostOtHoursResponse;
import com.example.backlogbe.dto.costmonitoring.CostOtImportResult;
import com.example.backlogbe.dto.costmonitoring.CostOtStatusResponse;
import com.example.backlogbe.dto.costmonitoring.CostPlWeeksResponse;
import com.example.backlogbe.service.costmonitoring.CostMonitoringDetailService;
import com.example.backlogbe.service.costmonitoring.CostMonitoringDetailService.TransactionExport;
import com.example.backlogbe.service.costmonitoring.CostMonitoringDetailService.TransactionScope;
import com.example.backlogbe.service.costmonitoring.CostMonitoringService;
import com.example.backlogbe.service.costmonitoring.CostMonitoringTransactionExcelService;
import com.example.backlogbe.service.costmonitoring.CostOtHoursService;
import com.example.backlogbe.service.costmonitoring.CostOtImportService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;

// Quyền: COST_MONITORING – đọc (chart, detail, transactions, facets, pl-weeks, months, ot/status, ot/hours) = V;
// export transactions và /ot/import* = X. Mã NV ghi vào dữ liệu OT lấy từ phiên đăng nhập (CurrentUser).
@RestController
@RequestMapping("/api/cost-monitoring")
@RequiredArgsConstructor
@RequirePerm(feature = Perm.COST_MONITORING, action = Perm.VIEW)
public class CostMonitoringController {

	private final CostMonitoringService service;
	private final CostMonitoringDetailService detailService;
	private final CostMonitoringTransactionExcelService transactionExcelService;
	private final CostMonitoringSnapshotLoader snapshotLoader;
	private final CostOtImportService otImportService;
	private final CostOtHoursService otHoursService;

	private static final String EXCEL_CONTENT_TYPE =
			"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

	private static final DateTimeFormatter FILE_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");


	// =========================================================
	// CHART
	// =========================================================

	@GetMapping("/chart")
	public ResponseEntity<CostMonitoringChartResponse> getChart(
			// yyyy-MM; bỏ trống = tháng hiện tại
			@RequestParam(required = false) String month,
			// null hoặc Simu_W1..Simu_W5
			@RequestParam(required = false) String simuWeek,
			// true = bỏ qua cache snapshot, load lại từ DB và ghi đè cache
			@RequestParam(required = false, defaultValue = "false") boolean refresh
	) {

		// Dùng chung cache snapshot với trợ lý AI và /detail (cùng số ở 3 nơi trong TTL);
		// mỗi khung kèm "forecast" do BE tính (CostChartForecasts) để FE không tự tính banner / badge
		return ResponseEntity.ok(
				CostChartForecasts.withForecasts(
						snapshotLoader.load(
								CostMonitoringSnapshotLoader.normalizeMonth(month),
								simuWeek == null || simuWeek.isBlank() ? null : simuWeek.trim(),
								refresh
						)
				)
		);
	}


	// =========================================================
	// DETAIL 1 Ô (drawer): KPI + daily + transactions
	// =========================================================

	// vd /detail?div=PR&chart=T%26SL&month=2026-10&date=2026-10-05&page=0&size=50
	// div / chart cùng mã với /chart (CostChartDto.div / chart)
	@GetMapping("/detail")
	public ResponseEntity<CostDetailResponse> getDetail(
			// PR | MO | Guide (không phân biệt hoa thường); bắt buộc – thiếu / sai -> 400 từ service
			@RequestParam(required = false) String div,
			// OT | T&SL | RM; bắt buộc – thiếu / sai -> 400 từ service
			@RequestParam(required = false) String chart,
			// yyyy-MM hoặc yyyy.MM; bỏ trống = tháng hiện tại
			@RequestParam(required = false) String month,
			// null hoặc Simu_W1..Simu_W5 (ảnh hưởng PL / Estimate)
			@RequestParam(required = false) String simuWeek,
			// yyyy-MM-dd trong tháng: chỉ lọc transactions theo ngày này
			@RequestParam(required = false) String date,
			// 0-based
			@RequestParam(required = false) Integer page,
			// 1..200, mặc định 50
			@RequestParam(required = false) Integer size,
			// true = bỏ qua cache snapshot, load lại từ DB và ghi đè cache
			@RequestParam(required = false, defaultValue = "false") boolean refresh,
			// false = không truy vấn giao dịch (transactions = null), FE gọi /detail/transactions riêng
			@RequestParam(required = false, defaultValue = "true") boolean transactions
	) {

		return ResponseEntity.ok(
				detailService.getDetail(div, chart, month, simuWeek, date, page, size, refresh, transactions)
		);
	}


	// =========================================================
	// TRANSACTIONS THEO KHOẢNG NGÀY (nhẹ: không chạy snapshot / SP)
	// =========================================================

	// vd /detail/transactions?div=PR&chart=T%26SL&from=2026-10-01&to=2026-10-15&page=0&size=50
	//      &q=steel m2&sort=amountK,desc&date=2026-10-05&date=2026-10-06&category=PR CT CT1&costCenter=Press ALL&machine=
	// Cùng shape với /detail.transactions; allocationK luôn null; OT -> rỗng.
	// Tìm / lọc / sắp xếp (không bắt buộc, không truyền = như trước) – xem CostMonitoringDetailService.parseFilter:
	//   q (từ khóa, AND, không phân biệt dấu), sort=date|qty|unitPrice|amountK,asc|desc,
	//   date / code / name / category / costCenter / machine lặp lại được ("" = ô trống); totalElements / totalAmountK theo bộ lọc.
	// POST (form-urlencoded, cùng tham số): bộ lọc dài quá giới hạn độ dài URL, vd chọn nhiều mã vật tư. Chỉ đọc như GET.
	@RequestMapping(path = "/detail/transactions", method = {RequestMethod.GET, RequestMethod.POST})
	public ResponseEntity<TransactionPage> getTransactions(
			// PR | MO | Guide; bắt buộc
			@RequestParam(required = false) String div,
			// OT | T&SL | RM; bắt buộc
			@RequestParam(required = false) String chart,
			// yyyy-MM-dd; bắt buộc, from <= to, cùng 1 tháng
			@RequestParam(required = false) String from,
			@RequestParam(required = false) String to,
			// 0-based
			@RequestParam(required = false) Integer page,
			// 1..1000, mặc định 50
			@RequestParam(required = false) Integer size,
			@RequestParam(required = false) String q,
			@RequestParam(required = false) String sort,
			// true: bỏ trang đầu (không lọc) đang nhớ ~5 phút, đọc lại từ DB
			@RequestParam(defaultValue = "false") boolean refresh,
			HttpServletRequest request
	) {

		return ResponseEntity.ok(
				detailService.getTransactions(div, chart, from, to, page, size, filterOf(q, sort, request), refresh)
		);
	}

	// Giá trị cho dropdown lọc 1 cột (kiểu Excel): cùng bộ lọc như /detail/transactions (bỏ bộ lọc của chính cột),
	// column = date | code | name | category | costCenter | machine; facetQ: tìm trong danh sách giá trị; limit 1..3000 (mặc định 500)
	@RequestMapping(path = "/detail/transactions/facets", method = {RequestMethod.GET, RequestMethod.POST})
	public ResponseEntity<CostTransactionFacetsResponse> getTransactionFacets(
			@RequestParam(required = false) String div,
			@RequestParam(required = false) String chart,
			@RequestParam(required = false) String from,
			@RequestParam(required = false) String to,
			@RequestParam(required = false) String column,
			@RequestParam(required = false) String facetQ,
			@RequestParam(required = false) Integer limit,
			@RequestParam(required = false) String q,
			HttpServletRequest request
	) {

		return ResponseEntity.ok(
				detailService.getTransactionFacets(div, chart, from, to, column, facetQ, limit, filterOf(q, null, request))
		);
	}

	// Cùng params (không page / size) -> .xlsx theo bộ lọc / thứ tự của bảng (mặc định thành tiền giảm dần),
	// tối đa MAX_EXPORT_ROWS dòng
	@RequestMapping(path = "/detail/transactions/export", method = {RequestMethod.GET, RequestMethod.POST})
	@RequirePerm(feature = Perm.COST_MONITORING, action = Perm.EXPORT_IMPORT)
	public ResponseEntity<StreamingResponseBody> exportTransactions(
			@RequestParam(required = false) String div,
			@RequestParam(required = false) String chart,
			@RequestParam(required = false) String from,
			@RequestParam(required = false) String to,
			@RequestParam(required = false) String q,
			@RequestParam(required = false) String sort,
			HttpServletRequest request
	) {

		// Validate + đếm dòng trước khi ghi file: mọi lỗi trả 400 JSON
		TransactionExport plan = detailService.prepareTransactionExport(div, chart, from, to, filterOf(q, sort, request));
		TransactionScope scope = plan.scope();

		String fileName = "cost_transactions_"
				+ safeFilePart(scope.divCode()) + "_"
				+ safeFilePart(scope.cost()) + "_"
				+ scope.from().format(FILE_DATE) + "-"
				+ scope.to().format(FILE_DATE)
				+ ".xlsx";

		String encodedFileName = URLEncoder.encode(fileName, StandardCharsets.UTF_8)
				.replace("+", "%20");

		StreamingResponseBody body = outputStream -> transactionExcelService.export(outputStream, plan);

		return ResponseEntity.ok()
				.header(
						HttpHeaders.CONTENT_DISPOSITION,
						"attachment; filename=\"" + fileName + "\"; filename*=UTF-8''" + encodedFileName
				)
				.header(HttpHeaders.CACHE_CONTROL, "no-store, no-cache, must-revalidate")
				.contentType(MediaType.parseMediaType(EXCEL_CONTENT_TYPE))
				.body(body);
	}

	// "T&SL" -> "TSL" (chỉ giữ chữ / số)
	private static String safeFilePart(String value) {
		return value.replaceAll("[^A-Za-z0-9]", "");
	}

	// Tham số lọc nhiều giá trị đọc thẳng getParameterValues: @RequestParam List<String> tách "A,B" thành 2 giá trị
	// khi chỉ có 1 tham số -> sai với tên cost center / máy có dấu phẩy
	private static CostTransactionFilter filterOf(String q, String sort, HttpServletRequest request) {
		return CostMonitoringDetailService.parseFilter(
				q,
				sort,
				multi(request, "date"),
				multi(request, "code"),
				multi(request, "name"),
				multi(request, "category"),
				multi(request, "costCenter"),
				multi(request, "machine")
		);
	}

	private static List<String> multi(HttpServletRequest request, String name) {
		String[] values = request.getParameterValues(name);
		return values == null ? List.of() : Arrays.asList(values);
	}


	// =========================================================
	// PL SIMULATION WEEK
	// =========================================================

	// Tuần Simulation có số trong F2_PL_TGT của tháng + tuần "Mới nhất" đang dùng
	@GetMapping("/pl-weeks")
	public ResponseEntity<CostPlWeeksResponse> getPlWeeks(
			// yyyy-MM; bỏ trống = tháng hiện tại
			@RequestParam(required = false) String month
	) {

		return ResponseEntity.ok(
				service.getPlWeeks(month)
		);
	}


	// =========================================================
	// MONTH
	// =========================================================

	// Các tháng có target trong F2_PL_TGT, dạng "2026.10", mới nhất trước
	@GetMapping("/months")
	public ResponseEntity<List<String>> getMonths() {

		return ResponseEntity.ok(
				service.getAvailableMonths()
		);
	}


	// =========================================================
	// ACTUAL OT (nạp từ file "FY.. Daily Cost monitoning.xlsx")
	// Ghi dữ liệu: COST_MONITORING / X (kể cả dryRun)
	// =========================================================

	// multipart/form-data: file=<.xlsx>; month=yyyy-MM (bỏ trống = mọi tháng trong file); dryRun=true chỉ xem trước
	@PostMapping(value = "/ot/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
	@RequirePerm(feature = Perm.COST_MONITORING, action = Perm.EXPORT_IMPORT)
	public ResponseEntity<CostOtImportResult> importOt(
			@RequestPart(value = "file", required = false) MultipartFile file,
			@RequestParam(required = false) String month,
			@RequestParam(required = false, defaultValue = "false") boolean dryRun,
			HttpServletRequest httpRequest
	) {

		return ResponseEntity.ok(
				otImportService.importUpload(file, month, dryRun, CurrentUser.empCodeOrNull(httpRequest))
		);
	}

	// BE tự đọc file trên share (cost-monitoring.ot.share-path); cùng params / kết quả với /ot/import
	@PostMapping("/ot/import-from-share")
	@RequirePerm(feature = Perm.COST_MONITORING, action = Perm.EXPORT_IMPORT)
	public ResponseEntity<CostOtImportResult> importOtFromShare(
			@RequestParam(required = false) String month,
			@RequestParam(required = false, defaultValue = "false") boolean dryRun,
			HttpServletRequest httpRequest
	) {

		return ResponseEntity.ok(
				otImportService.importFromShare(month, dryRun, CurrentUser.empCodeOrNull(httpRequest))
		);
	}

	// Tình trạng OT đã nạp trong tháng (4 dòng PR / MO / PG / MG); month yyyy-MM, bỏ trống = tháng hiện tại
	@GetMapping("/ot/status")
	public ResponseEntity<CostOtStatusResponse> getOtStatus(
			@RequestParam(required = false) String month
	) {

		return ResponseEntity.ok(
				otImportService.status(month)
		);
	}

	// Giờ OT theo ngày của 1 bộ phận (view HR vw_HR_OT_Daily), tới hôm qua; month yyyy-MM, bỏ trống = tháng hiện tại
	@GetMapping("/ot/hours")
	public ResponseEntity<CostOtHoursResponse> getOtHours(
			// PR | MO | Guide; bắt buộc – thiếu / sai -> 400 từ service
			@RequestParam(required = false) String div,
			@RequestParam(required = false) String month
	) {

		return ResponseEntity.ok(
				otHoursService.getHours(div, month)
		);
	}
}
