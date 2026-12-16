package com.example.backlogbe.controller;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import com.example.backlogbe.auth.AuthProperties;
import com.example.backlogbe.auth.CurrentUser;
import com.example.backlogbe.auth.Perm;
import com.example.backlogbe.auth.RequirePerm;
import com.example.backlogbe.dto.PageResponse;
import com.example.backlogbe.dto.facconfirm.FacConfirmDailySummaryDto;
import com.example.backlogbe.dto.facconfirm.FacConfirmDto;
import com.example.backlogbe.dto.facconfirm.FacConfirmExcelExportRequest;
import com.example.backlogbe.dto.facconfirm.FacConfirmFilterOptionsRequest;
import com.example.backlogbe.dto.facconfirm.FacConfirmProcessGroupDto;
import com.example.backlogbe.dto.facconfirm.FacConfirmProcessGroupRequest;
import com.example.backlogbe.dto.facconfirm.FacConfirmProcessTimeRequest;
import com.example.backlogbe.dto.facconfirm.FacConfirmSearchRequest;
import com.example.backlogbe.service.facconfirm.ClientMachineService;
import com.example.backlogbe.service.facconfirm.FacConfirmExcelService;
import com.example.backlogbe.service.facconfirm.FacConfirmProcessTimeService;
import com.example.backlogbe.service.facconfirm.FacConfirmService;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;


// Quyền: FAC_CONFIRM – đọc (GET + POST search / filter-options / process-groups / confirmed-processes) = V,
// PATCH process-times = E, export = X.
@RestController
@RequestMapping("/api/fac-confirm")
@RequiredArgsConstructor
@RequirePerm(feature = Perm.FAC_CONFIRM, action = Perm.VIEW)
public class FacConfirmController {

	private final FacConfirmService service;

	private final FacConfirmProcessTimeService
			processTimeService;

	private final ClientMachineService clientMachineService;

	private final FacConfirmExcelService excelService;

	private final AuthProperties authProperties;


	private static final String EXCEL_CONTENT_TYPE =
			"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

	// =========================================================
	// DETAIL
	// =========================================================

	@GetMapping
	public PageResponse<FacConfirmDto> getFacConfirm(
			@RequestParam String div,

			@RequestParam
			@DateTimeFormat(
					iso = DateTimeFormat.ISO.DATE
			)
			LocalDate expD,

			@RequestParam String procGrp,

			@RequestParam(
					required = false
			)
			String classify,

			@RequestParam(
					defaultValue = "All"
			)
			String heatType,

			@RequestParam(
					defaultValue = "0"
			)
			int page,

			@RequestParam(
					defaultValue = "100"
			)
			int size
	) {

		return service.getFacConfirm(
				div,
				expD,
				procGrp,
				classify,
				heatType,
				page,
				size
		);
	}

	// =========================================================
	// PROCESS GROUPS
	// =========================================================


	@PostMapping("/process-groups")
	public ResponseEntity<
			List<FacConfirmProcessGroupDto>
			> getProcessGroups(

			@RequestBody
			FacConfirmProcessGroupRequest request

	) {

		return ResponseEntity.ok(
				service.getProcessGroups(
						request
				)
		);
	}


	// =========================================================
	// SEARCH
	// =========================================================

	@PostMapping("/search")
	public ResponseEntity<
			PageResponse<FacConfirmDto>
			> search(

			@RequestBody
			FacConfirmSearchRequest request

	) {

		return ResponseEntity.ok(
				service.search(request)
		);
	}


	// =========================================================
	// FILTER OPTIONS
	// =========================================================

	@PostMapping("/filter-options")
	public ResponseEntity<List<String>> getFilterOptions(

			@RequestBody
			FacConfirmFilterOptionsRequest request

	) {

		return ResponseEntity.ok(
				service.getFilterOptions(
						request
				)
		);
	}


	// =========================================================
	// DAILY SUMMARY
	//
	// GET /api/fac-confirm/daily-summary
	// =========================================================

	@GetMapping("/daily-summary")
	public ResponseEntity<FacConfirmDailySummaryDto> getDailySummary(

			// Không đánh dấu required để service trả lỗi tiếng Việt
			@RequestParam(required = false)
			String division,

			@RequestParam(required = false)
			@DateTimeFormat(
					iso = DateTimeFormat.ISO.DATE
			)
			LocalDate from,

			@RequestParam(required = false)
			@DateTimeFormat(
					iso = DateTimeFormat.ISO.DATE
			)
			LocalDate to,

			@RequestParam(
					defaultValue = "ALL"
			)
			String saleType,

			@RequestParam(
					defaultValue = "All"
			)
			String heatType,

			@RequestParam(
					defaultValue = "EXPORT"
			)
			String dateBy
	) {

		return ResponseEntity.ok(
				service.getDailySummary(
						division,
						from,
						to,
						saleType,
						heatType,
						dateBy
				)
		);
	}


	// =========================================================
	// CONFIRMED PROCESSES
	// =========================================================
	@PostMapping("/confirmed-processes")
	public ResponseEntity<List<Map<String, Object>>> getConfirmedProcesses(
			@RequestBody List<String> aufnrs
	) {

		return ResponseEntity.ok(
				processTimeService.getConfirmedProcesses(
						aufnrs
				)
		);
	}
	// =========================================================
	// SAVE PROCESS TIMES
	// =========================================================

	@PatchMapping("/process-times")
	@RequirePerm(feature = Perm.FAC_CONFIRM, action = Perm.EDIT)
	public ResponseEntity<Map<String, Object>> saveProcessTimes(
			@RequestBody FacConfirmProcessTimeRequest request,
			HttpServletRequest httpRequest
	) {

		String clientIp =
				getClientIp(httpRequest);

		String machineName =
				clientMachineService.resolveMachineName(
						clientIp
				);

		// Mã NV từ phiên đăng nhập; employeeId trong body chỉ dùng tạm khi auth.enforce=false và không có token
		String employeeId =
				CurrentUser.empCodeOrNull(httpRequest);

		if (employeeId == null && !authProperties.enforce() && request != null) {
			employeeId = request.employeeId();
		}

		int updated =
				processTimeService.save(
						request,
						machineName,
						employeeId
				);

		return ResponseEntity.ok(
				Map.of(
						"updated", updated,
						"clientIp", clientIp,
						"machineName", machineName
				)
		);
	}


	// =========================================================
	// EXPORT EXCEL
	//
	// POST /api/fac-confirm/export/excel
	// =========================================================

	@PostMapping(
        value = "/export/excel",
        consumes = MediaType.APPLICATION_JSON_VALUE
)
@RequirePerm(feature = Perm.FAC_CONFIRM, action = Perm.EXPORT_IMPORT)
public ResponseEntity<StreamingResponseBody> exportExcel(

        @RequestBody(required = false)
        FacConfirmExcelExportRequest request
) {

    // Validate + đếm dòng trước khi ghi file: mọi lỗi trả 400 JSON.
    FacConfirmExcelService.ExportPlan plan =
            excelService.validateExportRequest(
                    request
            );


    String timestamp =
            LocalDateTime.now()
                    .format(
                            DateTimeFormatter.ofPattern(
                                    "yyyyMMdd_HHmmss"
                            )
                    );


    String fileName =
            "fac_confirm_"
                    + timestamp
                    + ".xlsx";


    String encodedFileName =
            URLEncoder.encode(
                            fileName,
                            StandardCharsets.UTF_8
                    )
                    .replace(
                            "+",
                            "%20"
                    );


    StreamingResponseBody body =
            outputStream ->
                    excelService.export(
                            outputStream,
                            plan
                    );


    return ResponseEntity
            .ok()

            .header(
                    HttpHeaders.CONTENT_DISPOSITION,

                    "attachment; filename=\""
                            + fileName
                            + "\"; filename*=UTF-8''"
                            + encodedFileName
            )

            .header(
                    HttpHeaders.CACHE_CONTROL,
                    "no-store, no-cache, must-revalidate"
            )

            .contentType(
                    MediaType.parseMediaType(
                            EXCEL_CONTENT_TYPE
                    )
            )

            .body(
                    body
            );
	}


	// =========================================================
	// GET CLIENT IP
	// =========================================================

	private String getClientIp(
			HttpServletRequest request
	) {

		String forwardedFor =
				request.getHeader(
						"X-Forwarded-For"
				);

		if (isValidHeader(forwardedFor)) {

			return forwardedFor
					.split(",")[0]
					.trim();
		}


		String realIp =
				request.getHeader(
						"X-Real-IP"
				);

		if (isValidHeader(realIp)) {
			return realIp.trim();
		}


		return request.getRemoteAddr();
	}


	// =========================================================
	// VALID IP HEADER
	// =========================================================

	private boolean isValidHeader(
			String value
	) {

		return value != null
				&& !value.isBlank()
				&& !"unknown".equalsIgnoreCase(
				value
		);
	}
}
