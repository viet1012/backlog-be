package com.example.backlogbe.service.facconfirm;

import com.example.backlogbe.dto.PageResponse;
import com.example.backlogbe.dto.facconfirm.*;
import com.example.backlogbe.repository.facconfirm.FacConfirmEditRules;
import com.example.backlogbe.repository.facconfirm.FacConfirmFilterField;
import com.example.backlogbe.repository.facconfirm.FacConfirmRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;


@Service
@RequiredArgsConstructor
public class FacConfirmService {


	// =========================================================
	// CONFIG
	// =========================================================

	private static final Set<String> VALID_PROCESS_GROUPS =
			Set.of(
					"Fine",
					"Heat",
					"Rough"
			);


	private static final int DEFAULT_PAGE_SIZE = 20;

	private static final int MAX_PAGE_SIZE = 200;

	private static final int MAX_FILTERS = 50;


	private final FacConfirmRepository repository;


	// =========================================================
	// DETAIL - OLD GET API
	// =========================================================

	@Transactional(readOnly = true)
	public PageResponse<FacConfirmDto> getFacConfirm(
			String div,
			LocalDate expD,
			String procGrp,
			String classify,
			String heatType,
			int page,
			int size
	) {

		String safeDiv =
				normalizeDiv(div);

		validateExportDate(expD);

		String safeProcGrp =
				normalizeProcessGroup(procGrp);

		String safeClassify =
				normalizeClassify(classify);

		String safeHeatType =
				normalizeHeatType(heatType);

		int safePage =
				normalizePage(page);

		int safeSize =
				normalizeSize(size);


		long total =
				repository.count(
						safeDiv,
						expD,
						safeProcGrp,
						safeClassify,
						safeHeatType
				);


		List<FacConfirmDto> content =
				repository.findPage(
						safeDiv,
						expD,
						safeProcGrp,
						safeClassify,
						safeHeatType,
						safePage,
						safeSize
				);


		return PageResponse.of(
				content,
				safePage,
				safeSize,
				total
		);
	}

	// =========================================================
	// SEARCH
	// =========================================================

	private String normalizeSearch(
			String search
	) {

		if (
				search == null
						|| search.isBlank()
		) {
			return null;
		}

		return search.trim();
	}


	private String normalizeHeatType(
			String heatType
	) {

		if (
				heatType == null
						|| heatType.isBlank()
		) {
			return "All";
		}

		String value =
				heatType.trim();

		if (value.equalsIgnoreCase("All")) {
			return "All";
		}

		if (value.equalsIgnoreCase("Normal")) {
			return "Normal";
		}

		if (value.equalsIgnoreCase("DC53")) {
			return "DC53";
		}

		if (value.equalsIgnoreCase("TD")) {
			return "TD";
		}

		if (value.equalsIgnoreCase("Molypden")) {
			return "Molypden";
		}

		throw new IllegalArgumentException(
				"heatType must be All, Normal, DC53, TD or Molypden"
		);
	}

	private String normalizeClassify(
			String classify
	) {

		if (
				classify == null
						|| classify.isBlank()
		) {
			return null;
		}


		String value =
				classify.trim();


		if (
				value.equalsIgnoreCase("Sale")
		) {
			return "Sale";
		}


		if (
				value.equalsIgnoreCase("Stock")
		) {
			return "Stock";
		}


		throw new IllegalArgumentException(
				"classify must be Sale or Stock"
		);
	}

	// =========================================================
	// SEARCH - SERVER SIDE EXCEL FILTER
	// =========================================================

	@Transactional(readOnly = true)
	public PageResponse<FacConfirmDto> search(
			FacConfirmSearchRequest request
	) {

		// =====================================================
		// REQUEST
		// =====================================================

		if (request == null) {
			throw new IllegalArgumentException(
					"request is required"
			);
		}


		// =====================================================
		// BASE FILTER + EXCEL FILTER + SEARCH
		// (dùng chung với export Excel)
		// =====================================================

		SearchQuery query =
				normalizeQuery(
						request.div(),
						request.expD(),
						request.procGrp(),
						request.classify(),
						request.heatType(),
						request.search(),
						request.filters(),
						request.logicOperator()
				);


		// =====================================================
		// PAGINATION
		// =====================================================

		int safePage =
				normalizePage(
						request.page()
				);


		int safeSize =
				normalizeSize(
						request.size()
				);


		// =====================================================
		// COUNT
		// =====================================================

		long total =
				repository.countSearch(
						query.div(),
						query.expD(),
						query.procGrp(),
						query.classify(),
						query.heatType(),
						query.search(),
						query.filters(),
						query.logicOperator()
				);


		// =====================================================
		// DATA
		// =====================================================

		List<FacConfirmDto> content =
				repository.search(
						query.div(),
						query.expD(),
						query.procGrp(),
						query.classify(),
						query.heatType(),
						query.search(),
						safePage,
						safeSize,
						query.filters(),
						query.logicOperator()
				);


		// =====================================================
		// RESPONSE
		// =====================================================

		return PageResponse.of(
				content,
				safePage,
				safeSize,
				total
		);
	}


	// =========================================================
	// NORMALIZE QUERY
	//
	// Validate + chuẩn hóa tham số lọc dùng chung cho
	// /search (search, countSearch) và export Excel.
	// =========================================================

	public record SearchQuery(
			String div,
			LocalDate expD,
			String procGrp,
			String classify,
			String heatType,
			String search,
			List<FacConfirmFilterItem> filters,
			String logicOperator
	) {
	}

	public SearchQuery normalizeQuery(
			String div,
			LocalDate expD,
			String procGrp,
			String classify,
			String heatType,
			String search,
			List<FacConfirmFilterItem> filters,
			String logicOperator
	) {

		String safeDiv =
				normalizeDiv(div);

		validateExportDate(expD);

		return new SearchQuery(
				safeDiv,
				expD,
				normalizeProcessGroup(procGrp),
				normalizeClassify(classify),
				normalizeHeatType(heatType),
				normalizeSearch(search),
				normalizeFilters(filters),
				normalizeLogicOperator(logicOperator)
		);
	}


	// =========================================================
	// FILTER OPTIONS
	// =========================================================

	@Transactional(readOnly = true)
	public List<String> getFilterOptions(
			FacConfirmFilterOptionsRequest request
	) {

		// =====================================================
		// REQUEST
		// =====================================================

		if (request == null) {
			throw new IllegalArgumentException(
					"request is required"
			);
		}


		// =====================================================
		// FIELD
		// =====================================================

		String field =
				normalizeFilterField(
						request.field()
				);


		// =====================================================
		// BASE FILTERS
		// =====================================================

		String safeDiv =
				normalizeDiv(
						request.div()
				);


		validateExportDate(
				request.expD()
		);


		String safeProcGrp =
				normalizeProcessGroup(
						request.procGrp()
				);

		String safeClassify =
				normalizeClassify(
						request.classify()
				);

		// =====================================================
		// ACTIVE FILTERS
		// =====================================================

		List<FacConfirmFilterItem> safeFilters =
				normalizeFilters(
						request.filters()
				);


		// =====================================================
		// SEARCH TEXT
		// =====================================================

		String safeSearch =
				request.search() == null
						? ""
						: request.search().trim();

		String safeHeatType =
				normalizeHeatType(
						request.heatType()
				);
		// =====================================================
		// DATA
		// =====================================================

		return repository.findFilterOptions(
				field,
				safeSearch,
				safeDiv,
				request.expD(),
				safeProcGrp,
				safeClassify,
				safeHeatType,
				safeFilters
		);
	}


	// =========================================================
	// PROCESS GROUP SUMMARY
	// =========================================================

// =========================================================
// PROCESS GROUP SUMMARY
// =========================================================

	@Transactional(readOnly = true)
	public List<FacConfirmProcessGroupDto> getProcessGroups(
			FacConfirmProcessGroupRequest request
	) {

		// =====================================================
		// REQUEST
		// =====================================================

		if (request == null) {
			throw new IllegalArgumentException(
					"request is required"
			);
		}


		// =====================================================
		// DIV
		// =====================================================

		String safeDiv =
				normalizeDiv(
						request.div()
				);


		// =====================================================
		// EXPORT DATE
		// =====================================================

		validateExportDate(
				request.expD()
		);


		// =====================================================
		// CLASSIFY
		// =====================================================

		String safeClassify =
				normalizeClassify(
						request.classify()
				);


		// =====================================================
		// HEAT TYPE
		// =====================================================

		String safeHeatType =
				normalizeHeatType(
						request.heatType()
				);


		// =====================================================
		// EXCEL FILTER
		// =====================================================

		List<FacConfirmFilterItem> safeFilters =
				normalizeFilters(
						request.filters()
				);


		// =====================================================
		// LOGIC OPERATOR
		// =====================================================

		String safeLogicOperator =
				normalizeLogicOperator(
						request.logicOperator()
				);


		// =====================================================
		// REPOSITORY
		// =====================================================

		return repository.findProcessGroups(
				safeDiv,
				request.expD(),
				safeClassify,
				safeHeatType,
				safeFilters,
				safeLogicOperator
		);
	}


	// =========================================================
	// DAILY SUMMARY
	//
	// Thống kê Cần / Đã xác nhận theo ngày cho Rough / Heat / Fine.
	// Trả đủ mọi ngày trong [from, to], ngày không có dữ liệu = 0.
	// =========================================================

	private static final int MAX_DAILY_RANGE_DAYS = 92;

	private static final String DATE_BY_EXPORT = "EXPORT";

	private static final String DATE_BY_CONFIRM = "CONFIRM";


	@Transactional(readOnly = true)
	public FacConfirmDailySummaryDto getDailySummary(
			String division,
			LocalDate from,
			LocalDate to,
			String saleType,
			String heatType,
			String dateBy
	) {

		// =====================================================
		// VALIDATE
		// =====================================================

		if (
				division == null
						|| division.isBlank()
		) {
			throw new IllegalArgumentException(
					"division là bắt buộc"
			);
		}

		if (from == null || to == null) {
			throw new IllegalArgumentException(
					"from và to là bắt buộc (định dạng yyyy-MM-dd)"
			);
		}

		if (from.isAfter(to)) {
			throw new IllegalArgumentException(
					"from phải nhỏ hơn hoặc bằng to"
			);
		}

		long rangeDays =
				ChronoUnit.DAYS.between(from, to) + 1;

		if (rangeDays > MAX_DAILY_RANGE_DAYS) {
			throw new IllegalArgumentException(
					"Khoảng ngày tối đa "
							+ MAX_DAILY_RANGE_DAYS
							+ " ngày (đang chọn "
							+ rangeDays
							+ " ngày)"
			);
		}

		String safeClassify =
				normalizeSaleType(saleType);

		String safeDateBy =
				normalizeDateBy(dateBy);

		String safeHeatType =
				normalizeHeatType(heatType);


		// =====================================================
		// DATA
		// =====================================================

		List<FacConfirmRepository.DailySummaryRow> rows =
				repository.findDailySummary(
						division.trim(),
						from,
						to,
						DATE_BY_CONFIRM.equals(safeDateBy),
						safeClassify,
						safeHeatType
				);


		// =====================================================
		// GOM THEO NGÀY / CÔNG ĐOẠN
		// =====================================================

		Map<LocalDate, Map<String, FacConfirmDailyCountDto>> byDay =
				new HashMap<>();

		Map<String, FacConfirmDailyCountDto> totals =
				new HashMap<>();

		for (FacConfirmRepository.DailySummaryRow row : rows) {

			FacConfirmDailyCountDto count =
					new FacConfirmDailyCountDto(
							row.needPo(),
							row.needPcs(),
							row.donePo(),
							row.donePcs()
					);

			if (row.day() == null) {
				totals.put(row.processGroup(), count);
			} else {
				byDay
						.computeIfAbsent(row.day(), d -> new HashMap<>())
						.put(row.processGroup(), count);
			}
		}


		List<FacConfirmDailySummaryDto.Day> days =
				new ArrayList<>((int) rangeDays);

		for (
				LocalDate day = from;
				!day.isAfter(to);
				day = day.plusDays(1)
		) {

			Map<String, FacConfirmDailyCountDto> counts =
					byDay.getOrDefault(day, Map.of());

			days.add(
					new FacConfirmDailySummaryDto.Day(
							day,
							countOf(counts, FacConfirmEditRules.ROUGH),
							countOf(counts, FacConfirmEditRules.HEAT),
							countOf(counts, FacConfirmEditRules.FINE)
					)
			);
		}


		return new FacConfirmDailySummaryDto(
				from,
				to,
				safeDateBy,
				days,
				new FacConfirmDailySummaryDto.Total(
						countOf(totals, FacConfirmEditRules.ROUGH),
						countOf(totals, FacConfirmEditRules.HEAT),
						countOf(totals, FacConfirmEditRules.FINE)
				)
		);
	}


	private FacConfirmDailyCountDto countOf(
			Map<String, FacConfirmDailyCountDto> counts,
			String processGroup
	) {
		return counts.getOrDefault(
				processGroup,
				FacConfirmDailyCountDto.ZERO
		);
	}


	// ALL -> null (không lọc), SALE -> Sale, STOCK -> Stock
	private String normalizeSaleType(
			String saleType
	) {

		if (
				saleType == null
						|| saleType.isBlank()
						|| saleType.trim().equalsIgnoreCase("ALL")
		) {
			return null;
		}

		String value =
				saleType.trim();

		if (value.equalsIgnoreCase("SALE")) {
			return "Sale";
		}

		if (value.equalsIgnoreCase("STOCK")) {
			return "Stock";
		}

		throw new IllegalArgumentException(
				"saleType không hợp lệ: "
						+ saleType
						+ ". Giá trị cho phép: ALL, SALE, STOCK"
		);
	}


	private String normalizeDateBy(
			String dateBy
	) {

		if (
				dateBy == null
						|| dateBy.isBlank()
		) {
			return DATE_BY_EXPORT;
		}

		String value =
				dateBy.trim();

		if (value.equalsIgnoreCase(DATE_BY_EXPORT)) {
			return DATE_BY_EXPORT;
		}

		if (value.equalsIgnoreCase(DATE_BY_CONFIRM)) {
			return DATE_BY_CONFIRM;
		}

		throw new IllegalArgumentException(
				"dateBy không hợp lệ: "
						+ dateBy
						+ ". Giá trị cho phép: EXPORT, CONFIRM"
		);
	}


	// =========================================================
	// NORMALIZE DIV
	// =========================================================

	private String normalizeDiv(
			String div
	) {

		if (
				div == null
						|| div.isBlank()
		) {

			throw new IllegalArgumentException(
					"div is required"
			);
		}


		return div.trim();
	}


	// =========================================================
	// VALIDATE DATE
	// =========================================================

	private void validateExportDate(
			LocalDate expD
	) {

		if (expD == null) {

			throw new IllegalArgumentException(
					"expD is required"
			);
		}
	}


	// =========================================================
	// NORMALIZE PROCESS GROUP
	// =========================================================

	private String normalizeProcessGroup(
			String value
	) {

		if (
				value == null
						|| value.isBlank()
		) {

			throw new IllegalArgumentException(
					"procGrp is required"
			);
		}


		String input =
				value.trim();


		return VALID_PROCESS_GROUPS
				.stream()

				.filter(
						item ->
								item.equalsIgnoreCase(
										input
								)
				)

				.findFirst()

				.orElseThrow(
						() ->
								new IllegalArgumentException(
										"Invalid procGrp: "
												+ value
												+ ". Allowed values: Fine, Heat, Rough"
								)
				);
	}


	// =========================================================
	// NORMALIZE PAGE
	// =========================================================

	private int normalizePage(
			Integer page
	) {

		return Math.max(
				page == null
						? 0
						: page,
				0
		);
	}


	// =========================================================
	// NORMALIZE SIZE
	// =========================================================

	private int normalizeSize(
			Integer size
	) {

		int value =
				size == null
						? DEFAULT_PAGE_SIZE
						: size;


		return Math.min(
				Math.max(
						value,
						1
				),
				MAX_PAGE_SIZE
		);
	}


	// =========================================================
	// NORMALIZE LOGIC OPERATOR
	// =========================================================

	private String normalizeLogicOperator(
			String value
	) {

		if (
				value != null
						&& value.equalsIgnoreCase(
						"or"
				)
		) {

			return "or";
		}


		return "and";
	}


	// =========================================================
	// NORMALIZE FILTER FIELD
	// =========================================================

	private String normalizeFilterField(
			String field
	) {

		if (
				field == null
						|| field.isBlank()
		) {

			throw new IllegalArgumentException(
					"field is required"
			);
		}


		String safeField =
				field.trim();


		if (
				!FacConfirmFilterField.supports(
						safeField
				)
		) {

			throw new IllegalArgumentException(
					"Unsupported Fac Confirm filter field: "
							+ safeField
			);
		}


		return safeField;
	}


	// =========================================================
	// NORMALIZE FILTERS
	// =========================================================

	private List<FacConfirmFilterItem> normalizeFilters(
			List<FacConfirmFilterItem> filters
	) {

		if (
				filters == null
						|| filters.isEmpty()
		) {

			return List.of();
		}


		if (
				filters.size()
						> MAX_FILTERS
		) {

			throw new IllegalArgumentException(
					"Too many filters. Maximum allowed: "
							+ MAX_FILTERS
			);
		}


		for (
				FacConfirmFilterItem filter
				: filters
		) {

			if (filter == null) {
				throw new IllegalArgumentException(
						"Filter item cannot be null"
				);
			}


			String field =
					filter.field();


			if (
					field == null
							|| field.isBlank()
			) {

				throw new IllegalArgumentException(
						"Filter field is required"
				);
			}


			if (
					!FacConfirmFilterField.supports(
							field.trim()
					)
			) {

				throw new IllegalArgumentException(
						"Unsupported Fac Confirm filter field: "
								+ field
				);
			}


			String operator =
					filter.operator();


			if (
					operator == null
							|| operator.isBlank()
			) {

				throw new IllegalArgumentException(
						"Filter operator is required for field: "
								+ field
				);
			}
		}


		return List.copyOf(
				filters
		);
	}
}