package com.example.backlogbe.assistant.screens.costmonitoring.repository;

import com.example.backlogbe.assistant.screens.costmonitoring.CostMonitoringSnapshot;
import com.example.backlogbe.assistant.screens.costmonitoring.dto.CostItemAmountDto;
import com.example.backlogbe.assistant.screens.costmonitoring.dto.CostItemCenterDto;
import com.example.backlogbe.assistant.screens.costmonitoring.dto.CostItemStatDto;
import com.example.backlogbe.assistant.screens.costmonitoring.dto.CostLineDto;
import com.example.backlogbe.assistant.screens.costmonitoring.dto.CostTopCostCenterDto;
import com.example.backlogbe.assistant.screens.costmonitoring.dto.CostTopItemDto;
import com.example.backlogbe.assistant.screens.costmonitoring.dto.CostTopMachineDto;
import com.example.backlogbe.assistant.screens.costmonitoring.dto.CostTransactionLineDto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

// =========================================================
// COST MONITORING - TOP VẬT TƯ / COST CENTER / MÁY (dùng cho tool của trợ lý AI)
//
// Lọc giống [KVH].dbo.fn_CostActualDaily (sql/02_fn_cost_actual_daily.sql):
//   T&SL: CostTool, Factory 612*, GL 570300 / 570400
//   RM  : CostRm, Factory 612K, bỏ GL 580000 và Movingtype 551 / 552
// Cost center suy ra như function, nhưng CHỈ lấy cost center trực tiếp của bộ phận
// (không gồm chi phí chung F2 / HT2 / HT-G được phân bổ theo tỷ lệ).
// Riêng bảng giao dịch T&SL (tableBase) có thêm dòng chi phí chung × tỷ lệ -> tổng bảng = Actual.
// Amount âm (trả hàng / điều chỉnh) vẫn cộng vào tổng.
// Amount trả về đã chia 1000 -> K$.
// =========================================================
@Slf4j
@Repository
@RequiredArgsConstructor
public class CostTopItemsRepository {

	// ---------- Cột dùng chung CostTool / CostRm ----------
	private static final String CODE_COL = "[Code]";
	private static final String NAME_COL = "[Text]";
	private static final String QTY_COL = "[Qty]";
	private static final String QTY_UNIT_COL = "[QtyUnit]";
	private static final String AMOUNT_COL = "[Amount]";
	private static final String DATE_COL = "[UsedDate]";
	private static final String CC_CODE_COL = "[PLcostcenter]";
	private static final String CC_NAME_COL = "[PLcostcentername]";
	private static final String CATEGORY_COL = "[Category]";
	private static final String MACHINE_COL = "[Machine]";

	// ---------- Đơn giá: tên cột khác nhau giữa 2 bảng ----------
	private static final String TOOL_UNIT_PRICE_COL = "[EnddingUnitPrice]";
	private static final String RM_UNIT_PRICE_COL = "[EndingUnitPrice]";

	// Cột chung của CTE B (alias bảng: x). Ký tự % trong LIKE phải viết %% vì dùng formatted().
	// Số: thử convert trực tiếp (cột số), không được thì bỏ dấu phẩy (cột chuỗi "1,234.5").
	// UnitPrice dùng cho danh sách giao dịch của drawer (findLines).
	private static final String COMMON_SELECT = """
			    SELECT NULLIF(LTRIM(RTRIM(CONVERT(NVARCHAR(100), x.%1$s))), '')  AS Code,
			           NULLIF(LTRIM(RTRIM(CONVERT(NVARCHAR(400), x.%2$s))), '')  AS Name,
			           NULLIF(LTRIM(RTRIM(CONVERT(NVARCHAR(200), x.%3$s))), '')  AS Category,
			           NULLIF(LTRIM(RTRIM(CONVERT(NVARCHAR(50),  x.%4$s))), '')  AS QtyUnit,
			           COALESCE(TRY_CONVERT(FLOAT, x.%5$s),
			                    TRY_CONVERT(FLOAT, REPLACE(CONVERT(NVARCHAR(50), x.%5$s), ',', ''))) AS Qty,
			           ISNULL(COALESCE(TRY_CONVERT(FLOAT, x.%6$s),
			                           TRY_CONVERT(FLOAT, REPLACE(CONVERT(NVARCHAR(50), x.%6$s), ',', ''))), 0) AS Amt,
			           NULLIF(LTRIM(RTRIM(CONVERT(NVARCHAR(50),  x.%7$s))), '')  AS CcCode,
			           ISNULL(NULLIF(LTRIM(RTRIM(x.%8$s)), ''), N'(trống)')       AS CcName,
			           NULLIF(LTRIM(RTRIM(CONVERT(NVARCHAR(100), x.%9$s))), '')  AS Machine,
			           COALESCE(TRY_CONVERT(FLOAT, x.%10$s),
			                    TRY_CONVERT(FLOAT, REPLACE(CONVERT(NVARCHAR(50), x.%10$s), ',', ''))) AS UnitPrice,
			           CAST(NULL AS FLOAT)                                           AS Share,
			           u.UD                                                          AS UsedDate,
			""";

	private static final String TSL_BASE = ("""
			WITH B AS (
			""" + COMMON_SELECT + """
			           CASE WHEN NULLIF(LTRIM(RTRIM(x.%8$s)), '') IS NULL THEN N'F2'
			                ELSE ISNULL(m.CostCenter, N'No master') END AS CC
			    FROM [KVH].[dbo].[CostTool] x
			    CROSS APPLY (SELECT TRY_CONVERT(DATE, CONVERT(VARCHAR(8), x.%11$s), 112) AS UD) u
			    LEFT JOIN [KVH].[dbo].[CostCenterMaster] m
			           ON m.PLCostCenterName = LTRIM(RTRIM(x.%8$s))
			    WHERE x.Factory LIKE '612%%'
			      AND TRY_CONVERT(INT, x.GLAccount) IN (570300, 570400)
			      AND x.%11$s >= CONVERT(CHAR(8), CAST(:fromDate AS DATE), 112)
			      AND x.%11$s <  CONVERT(CHAR(8), DATEADD(DAY, 1, CAST(:toDate AS DATE)), 112)
			      AND u.UD BETWEEN :fromDate AND :toDate
			)
			""").formatted(
			CODE_COL, NAME_COL, CATEGORY_COL, QTY_UNIT_COL, QTY_COL, AMOUNT_COL,
			CC_CODE_COL, CC_NAME_COL, MACHINE_COL, TOOL_UNIT_PRICE_COL, DATE_COL
	);

	// Cost center dùng chung của T&SL, chia cho các bộ phận theo tỷ lệ
	private static final List<String> TSL_SHARED_CENTERS = List.of("F2", "HT2", "HT-G");

	/*
	 * T&SL cho bảng giao dịch: như TSL_BASE, thêm dòng của cost center dùng chung với Amt × tỷ lệ của bộ phận :shareDiv
	 * (cùng cách tính TslDiv của fn_CostActualDaily -> tổng bảng = Actual).
	 *   Share: tỷ lệ bộ phận chịu (0..1); null = dòng trực tiếp. Tỷ lệ 0 -> bỏ dòng.
	 *   Qty, UnitPrice giữ nguyên như nguồn.
	 * TỶ LỆ PHẢI GIỐNG CTE R trong sql/02_fn_cost_actual_daily.sql: đổi bên đó thì sửa cả ở đây, không thì tổng bảng lệch Actual.
	 */
	private static final String TSL_SHARED_BASE = TSL_BASE.replace("WITH B AS (", "WITH B0 AS (") + """
			, ShareR AS (
			    SELECT x.FromD, x.ToD, x.HT2_PR, x.HT2_GU, x.F2_PR, x.F2_GU, x.HTG_PR, x.HTG_GU
			    FROM (VALUES
			        (CAST('19000101' AS DATE), CAST('20261130' AS DATE), 0.761231348566323E0 + 0.00141591062565421E0, 0.0E0, 0.472609520853777E0,   0.283E0,              0.0E0, 1.0E0),
			        (CAST('20261201' AS DATE), CAST('99991231' AS DATE), 0.6297886920915379E0,                        0.0E0, 0.44239887611249773E0, 0.3203699858926441E0, 0.0E0, 1.0E0)
			    ) x (FromD, ToD, HT2_PR, HT2_GU, F2_PR, F2_GU, HTG_PR, HTG_GU)
			), B AS (
			    SELECT b.Code, b.Name, b.Category, b.QtyUnit, b.Qty,
			           b.Amt * ISNULL(s.Share, 1) AS Amt,
			           b.CcCode, b.CcName, b.Machine, b.UnitPrice, s.Share, b.UsedDate, b.CC
			    FROM B0 b
			    JOIN ShareR r ON b.UsedDate BETWEEN r.FromD AND r.ToD
			    CROSS APPLY (VALUES
			        (N'PRESS', r.HT2_PR,                r.F2_PR,               r.HTG_PR),
			        (N'MOLD',  1 - r.HT2_PR - r.HT2_GU, 1 - r.F2_PR - r.F2_GU, 1 - r.HTG_PR - r.HTG_GU),
			        (N'GUIDE', r.HT2_GU,                r.F2_GU,               r.HTG_GU)
			    ) d (Div, HT2, F2, HTG)
			    CROSS APPLY (SELECT CASE b.CC WHEN N'HT2'  THEN d.HT2
			                                  WHEN N'F2'   THEN d.F2
			                                  WHEN N'HT-G' THEN d.HTG END AS Share) s
			    WHERE d.Div = :shareDiv
			      AND (s.Share IS NULL OR s.Share > 0)
			)
			""";

	private static final String RM_BASE = ("""
			WITH B AS (
			""" + COMMON_SELECT + """
			           CASE WHEN x.%2$s LIKE N'%%CAC%%' AND x.%3$s LIKE N'%%MO%%' THEN N'614200'
			                WHEN NULLIF(LTRIM(RTRIM(x.%8$s)), '') IS NULL THEN N'F2'
			                ELSE COALESCE(m.CostCenter, c.CostCenter, N'614100') END AS CC
			    FROM [KVH].[dbo].[CostRm] x
			    CROSS APPLY (SELECT TRY_CONVERT(DATE, CONVERT(VARCHAR(8), x.%11$s), 112) AS UD) u
			    LEFT JOIN [KVH].[dbo].[CostCenterMaster] m
			           ON m.PLCostCenterName = LTRIM(RTRIM(x.%8$s))
			    LEFT JOIN [KVH].[dbo].[CostCodeMaster] c
			           ON c.Code = LTRIM(RTRIM(x.%1$s))
			    WHERE x.Factory = '612K'
			      AND x.%11$s >= CONVERT(CHAR(8), CAST(:fromDate AS DATE), 112)
			      AND x.%11$s <  CONVERT(CHAR(8), DATEADD(DAY, 1, CAST(:toDate AS DATE)), 112)
			      AND u.UD BETWEEN :fromDate AND :toDate
			      AND ISNULL(TRY_CONVERT(INT, x.GLAccount), 0) <> 580000
			      AND ISNULL(TRY_CONVERT(INT, x.Movingtype), 0) NOT IN (551, 552)
			)
			""").formatted(
			CODE_COL, NAME_COL, CATEGORY_COL, QTY_UNIT_COL, QTY_COL, AMOUNT_COL,
			CC_CODE_COL, CC_NAME_COL, MACHINE_COL, RM_UNIT_PRICE_COL, DATE_COL
	);

	// TotalK = tổng cả khung (mọi nhóm, tính trước TOP) -> nạp sẵn cache findTotal, không cần truy vấn TOTAL riêng
	private static final String TOP_ITEMS = """
			SELECT TOP (:limit)
			       Code,
			       MAX(Name)          AS Name,
			       MAX(Category)      AS Category,
			       QtyUnit,
			       SUM(Qty)           AS Qty,
			       SUM(Amt) / 1000.0  AS AmtK,
			       SUM(SUM(Amt)) OVER () / 1000.0 AS TotalK
			FROM B
			WHERE CC IN (:costCenters)
			GROUP BY Code, QtyUnit
			ORDER BY SUM(Amt) DESC
			""";

	private static final String TOP_COST_CENTERS = """
			SELECT TOP (:limit)
			       CcName,
			       MAX(CcCode)        AS CcCode,
			       SUM(Amt) / 1000.0  AS AmtK,
			       SUM(SUM(Amt)) OVER () / 1000.0 AS TotalK
			FROM B
			WHERE CC IN (:costCenters)
			GROUP BY CcName
			ORDER BY SUM(Amt) DESC
			""";

	// Vật tư × cost center: các vật tư trong top (codes) + mọi vật tư của cost center lớn nhất (ccName)
	private static final String ITEM_BY_COST_CENTER = """
			SELECT Code,
			       MAX(Name)          AS Name,
			       CcName,
			       SUM(Amt) / 1000.0  AS AmtK
			FROM B
			WHERE CC IN (:costCenters)
			  AND Code IS NOT NULL
			  AND (Code IN (:codes) OR CcName = :ccName)
			GROUP BY Code, CcName
			HAVING SUM(Amt) > 0
			ORDER BY SUM(Amt) DESC
			""";

	private static final String TOP_MACHINES = """
			SELECT TOP (:limit)
			       Machine,
			       SUM(Amt) / 1000.0  AS AmtK
			FROM B
			WHERE CC IN (:costCenters)
			  AND Machine IS NOT NULL
			GROUP BY Machine
			ORDER BY SUM(Amt) DESC
			""";

	// Tổng theo Category (mọi dòng, gồm âm) — dùng cho explain_variance
	private static final String SUM_BY_CATEGORY = """
			SELECT ISNULL(Category, N'(trống)') AS Label,
			       SUM(Amt) / 1000.0           AS AmtK
			FROM B
			WHERE CC IN (:costCenters)
			GROUP BY ISNULL(Category, N'(trống)')
			""";

	// Tổng theo vật tư (Code + Text)
	private static final String SUM_BY_ITEM = """
			SELECT Code,
			       Name,
			       SUM(Amt) / 1000.0 AS AmtK
			FROM B
			WHERE CC IN (:costCenters)
			GROUP BY Code, Name
			""";

	// Số dòng xuất kho thỏa bộ lọc (vd số dòng vật tư xuất trong 1 ngày)
	private static final String COUNT_ROWS = """
			SELECT COUNT(*) AS Cnt
			FROM B
			WHERE CC IN (:costCenters)
			""";

	private static final String TOTAL = """
			SELECT SUM(Amt) / 1000.0 AS AmtK
			FROM B
			WHERE CC IN (:costCenters)
			""";

	/*
	 * Ghép TỪNG dòng trả kho với 1 dòng xuất (bảng giao dịch drawer), tính trên cả kỳ của các cost center
	 * trực tiếp, TRƯỚC bộ lọc của bảng (lọc theo ngày vẫn biết dòng đã trả):
	 *   dòng trả (Amt < 0, có Code) -> dòng xuất cùng Code + tên cost center, ngày ≤ ngày trả, gần nhất;
	 *   ưu tiên cùng máy, không có thì máy bất kỳ. Không tìm thấy (vd xuất từ tháng trước) -> đứng riêng.
	 *   PairRid   : dòng xuất -> chính nó; dòng trả -> dòng xuất được ghép (đứng riêng -> chính nó)
	 *   G*        : số của cặp (dòng xuất + các dòng trả ghép vào nó) – FE hiện "Đã trả 1/2 ST"
	 *   HasReturn : cặp có trả kho (Code NULL không ghép)
	 *   SortAmt   : cặp có trả kho -> tiền ròng của cặp (xuất − trả); còn lại -> Amt của dòng.
	 * Sắp theo SortAmt rồi PairRid -> dòng trả nằm ngay dưới dòng xuất của nó; dòng xuất khác của cùng
	 * vật tư không bị kéo theo, cặp trả hết (ròng 0) xuống cuối.
	 * Chỉ dùng window function trên 1 lần đọc B (không self-join). Rid xếp theo ngày nên
	 * MAX(Rid dòng xuất) tới dòng hiện tại = dòng xuất gần nhất trước nó (cùng ngày: xuất trước trả).
	 * Nối sau base(cost) (WITH B AS (...)) -> ", N AS ..., R AS ...".
	 */
	private static final String RETURN_GROUPS = """
			, N AS (
			    SELECT B.*,
			           CASE WHEN Amt < 0 THEN 1 ELSE 0 END AS IsRet,
			           ROW_NUMBER() OVER (ORDER BY Code, CcName, UsedDate, CASE WHEN Amt < 0 THEN 1 ELSE 0 END,
			                                       Machine, Amt DESC, Qty, Name, UnitPrice, Category, CcCode, QtyUnit) AS Rid
			    FROM B
			    WHERE CC IN (:costCenters)
			), P AS (
			    SELECT N.*,
			           CASE WHEN IsRet = 1 AND Code IS NOT NULL
			                THEN COALESCE(
			                    MAX(CASE WHEN Amt > 0 THEN Rid END) OVER (PARTITION BY Code, CcName, Machine
			                        ORDER BY Rid ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW),
			                    MAX(CASE WHEN Amt > 0 THEN Rid END) OVER (PARTITION BY Code, CcName
			                        ORDER BY Rid ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW),
			                    Rid)
			                ELSE Rid END AS PairRid
			    FROM N
			), G AS (
			    SELECT P.*,
			           SUM(CASE WHEN Amt > 0 THEN Amt ELSE 0 END)      OVER (PARTITION BY PairRid) AS GIssueAmt,
			           SUM(CASE WHEN Amt < 0 THEN -Amt ELSE 0 END)     OVER (PARTITION BY PairRid) AS GReturnAmt,
			           SUM(CASE WHEN Amt > 0 THEN ABS(Qty) ELSE 0 END) OVER (PARTITION BY PairRid) AS GIssueQty,
			           SUM(CASE WHEN Amt < 0 THEN ABS(Qty) ELSE 0 END) OVER (PARTITION BY PairRid) AS GReturnQty
			    FROM P
			), R AS (
			    SELECT G.*,
			           CASE WHEN Code IS NOT NULL AND GReturnAmt > 0 THEN 1 ELSE 0 END AS HasReturn,
			           -- làm tròn cent: 179.74 − 89.87 (FLOAT) phải bằng đúng 89.87 để hòa với các dòng cùng tiền
			           ROUND(CASE WHEN Code IS NOT NULL AND GReturnAmt > 0 AND GIssueAmt > 0
			                      THEN GIssueAmt - GReturnAmt ELSE Amt END, 2) AS SortAmt
			    FROM G
			)
			""";

	private static final String LINE_COLUMNS = """
			SELECT UsedDate,
			       Code,
			       Name,
			       Category,
			       Qty,
			       QtyUnit,
			       UnitPrice,
			       Amt,
			       CcCode,
			       CcName,
			       Machine,
			       Share,
			       HasReturn,
			       GIssueAmt,
			       GReturnAmt,
			       GIssueQty,
			       GReturnQty
			""";

	// Thứ tự "thành tiền" theo cặp xuất / trả kho (%s = ASC | DESC); dòng trả nằm ngay dưới dòng xuất của nó
	private static final String GROUPED_AMOUNT_ORDER =
			"SortAmt %s, PairRid, IsRet, UsedDate, Rid";

	// Từng dòng xuất kho (drawer chi tiết 1 ô), thành tiền (ròng theo nhóm trả kho) giảm dần, phân trang
	private static final String LINES_PAGE = RETURN_GROUPS + LINE_COLUMNS + """
			FROM R
			ORDER BY %s
			OFFSET :offset ROWS FETCH NEXT :limit ROWS ONLY
			""".formatted(GROUPED_AMOUNT_ORDER.formatted("DESC"));

	// Thống kê theo vật tư (Code + QtyUnit) – câu hỏi chi tiết vật tư (CostMonitoringItemAnswers).
	// %1$s = cột Period, %2$s = điều kiện thêm, %3$s = GROUP BY; bản gộp nhiều bộ phận: %4$s = cột Grp, %5$s = CROSS APPLY
	// tính Grp (groupApply). Đơn giá dòng = Amt / Qty (chỉ dòng Qty > 0, Amt > 0).
	private static final String ITEM_AGG = """
			SELECT %4$s
			       %1$s                    AS Period,
			       Code,
			       MAX(Name)               AS Name,
			       MAX(Category)           AS Category,
			       QtyUnit,
			       SUM(Qty)                AS Qty,
			       SUM(Amt) / 1000.0       AS AmtK,
			       COUNT(*)                AS Lines,
			       COUNT(DISTINCT UsedDate) AS Days,
			       SUM(CASE WHEN Qty > 0 AND Amt > 0 THEN Qty END) AS PosQty,
			       SUM(CASE WHEN Qty > 0 AND Amt > 0 THEN Amt END) AS PosAmt,
			       MIN(CASE WHEN Qty > 0 AND Amt > 0 THEN Amt / Qty END) AS MinPrice,
			       MAX(CASE WHEN Qty > 0 AND Amt > 0 THEN Amt / Qty END) AS MaxPrice,
			       MAX(UsedDate)           AS LastDate
			FROM B
			%5$s
			WHERE CC IN (:costCenters)
			  AND Code IS NOT NULL
			  %2$s
			GROUP BY %3$s
			""";

	private static final String ITEM_STATS = ITEM_AGG.formatted(
			"CAST(NULL AS VARCHAR(10))", "", "Code, QtyUnit", "", "");

	private static final String ITEM_MONTHLY = ITEM_AGG.formatted(
			"CONVERT(VARCHAR(7), UsedDate, 23)", "", "Code, QtyUnit, CONVERT(VARCHAR(7), UsedDate, 23)", "", "");

	private static final String ITEM_DAILY = ITEM_AGG.formatted(
			"CONVERT(VARCHAR(10), UsedDate, 23)", "AND Code = :code",
			"Code, QtyUnit, CONVERT(VARCHAR(10), UsedDate, 23)", "", "") + "ORDER BY Period\n";

	// Từ khóa nhận diện khoản đặc biệt (bản quyền / phần mềm), so khớp trên Text và Category (lowercase)
	private static final List<String> UNUSUAL_KEYWORDS = List.of(
			"license", "licence", "renewal", "software",
			"bản quyền", "phần mềm", "ban quyen", "phan mem"
	);

	// Dòng xuất kho đơn lẻ, còn > 0 sau khi trừ hàng trả kho (NetAmt), và: NetAmt ≥ :minAmt (USD; null = bỏ điều kiện này)
	// hoặc khớp từ khóa.
	//   NetAmt = tiền ròng của cặp xuất / trả (SortAmt của RETURN_GROUPS), nhưng không quá tổng ròng của mã trong kỳ (CodeNet):
	//   hàng trả ghi ở cost center khác hoặc ngày trước ngày xuất không ghép cặp được.
	// Test câu mở 2026-12-23: PROBE BODY báo "xuất một lần 3.36 K$" trong khi top vật tư (tổng ròng) không có mã này.
	private static final String UNUSUAL_NET = """
			CASE WHEN Code IS NULL OR SortAmt <= CodeNet THEN SortAmt ELSE CodeNet END AS NetAmt
			""";

	private static final String UNUSUAL_LINES = RETURN_GROUPS + """
			SELECT TOP (:limit)
			       Code,
			       Name,
			       Category,
			       UsedDate,
			       NetAmt / 1000.0 AS AmtK
			FROM (
			    SELECT s.*,
			""" + UNUSUAL_NET + """
			    FROM (SELECT R.*, SUM(Amt) OVER (PARTITION BY Code) AS CodeNet FROM R) s
			) z
			WHERE Amt > 0
			  AND NetAmt > 0
			  AND ((:minAmt IS NOT NULL AND NetAmt >= :minAmt)
			""" + keywordConditions() + """
			      )
			ORDER BY NetAmt DESC
			""";

	// Như UNUSUAL_LINES nhưng :limit dòng lớn nhất của TỪNG nhóm; {groupApply} = CROSS APPLY tính Grp
	private static final String UNUSUAL_LINES_GROUPED = RETURN_GROUPS + """
			SELECT Grp, Code, Name, Category, UsedDate, AmtK
			FROM (
			    SELECT Grp,
			           Code,
			           Name,
			           Category,
			           UsedDate,
			           NetAmt / 1000.0 AS AmtK,
			           ROW_NUMBER() OVER (PARTITION BY Grp ORDER BY NetAmt DESC) AS Rn
			    FROM (
			        SELECT s.*,
			""" + UNUSUAL_NET + """
			        FROM (
			            SELECT R.*, g.Grp, SUM(Amt) OVER (PARTITION BY g.Grp, Code) AS CodeNet
			            FROM R
			            {groupApply}
			        ) s
			    ) y
			    WHERE Amt > 0
			      AND NetAmt > 0
			      AND ((:minAmt IS NOT NULL AND NetAmt >= :minAmt)
			""" + keywordConditions() + """
			          )
			) z
			WHERE Rn <= :limit
			ORDER BY Grp, AmtK DESC
			""";

	private static String keywordConditions() {

		StringBuilder sb = new StringBuilder();

		for (int i = 0; i < UNUSUAL_KEYWORDS.size(); i++) {
			sb.append("       OR LOWER(ISNULL(Name, N'')) LIKE :kw").append(i)
					.append(" OR LOWER(ISNULL(Category, N'')) LIKE :kw").append(i)
					.append('\n');
		}

		return sb.toString();
	}

	private final NamedParameterJdbcTemplate jdbcTemplate;

	// ---------- Cache ngắn hạn cho truy vấn tổng hợp (top / sum / total) ----------
	// Test AI 2026-11-10: câu so cùng kỳ 6 khung (12 truy vấn RM / T&SL) mất 6–11 s lần đầu, 1–3 s lần sau.
	// Dữ liệu actual cập nhật theo ngày -> TTL 5 phút đủ an toàn. Trả bản sao (caller có thể sửa list / map).
	// Kỳ đã kết thúc hẳn (toDate trước đầu tháng hiện tại) gần như không đổi -> TTL dài hơn (test 0758: câu theo khoảng
	// nhiều tháng 7–42 s mỗi lần vì cache 5 phút hết hạn giữa các lượt hỏi). Dữ liệu tháng cũ được sửa lại -> chậm tối đa
	// CLOSED_TTL mới thấy (cần xác nhận mức chấp nhận được với nghiệp vụ).
	private static final long CACHE_TTL_MS = 5 * 60 * 1000L;
	private static final long CLOSED_TTL_MS = 6 * 60 * 60 * 1000L;
	private static final int CACHE_MAX = 800;
	// Truy vấn lâu hơn mức này -> ghi log (loại truy vấn, loại chi phí, thời gian; không ghi mã vật tư)
	private static final long SLOW_MS = 2000;

	private record CacheEntry(long expiresAt, Object value) {
	}

	private final java.util.concurrent.ConcurrentHashMap<String, CacheEntry> cache = new java.util.concurrent.ConcurrentHashMap<>();

	@SuppressWarnings("unchecked")
	private <T> T cached(String key, LocalDate to, java.util.function.Supplier<T> loader) {
		long now = System.currentTimeMillis();
		CacheEntry e = cache.get(key);
		if (e != null && e.expiresAt() > now) {
			return (T) e.value();
		}
		T value = loader.get();
		logSlow(key, now);
		put(key, to, value);
		return value;
	}

	private boolean isCached(String key) {
		CacheEntry e = cache.get(key);
		return e != null && e.expiresAt() > System.currentTimeMillis();
	}

	// key = "kind[:chi tiết]|cost|from|to|…"
	private static void logSlow(String key, long startedAt) {
		long ms = System.currentTimeMillis() - startedAt;
		if (ms >= SLOW_MS) {
			String[] parts = key.split("\\|");
			log.info("Assistant cost query slow kind={} cost={} from={} to={} ms={}",
					parts[0].split(":")[0], parts[1], parts[2], parts[3], ms);
		}
	}

	private void put(String key, LocalDate to, Object value) {
		long now = System.currentTimeMillis();
		if (cache.size() >= CACHE_MAX) {
			cache.entrySet().removeIf(x -> x.getValue().expiresAt() <= now);
			if (cache.size() >= CACHE_MAX) {
				cache.clear();
			}
		}
		cache.put(key, new CacheEntry(now + ttl(to), value));
	}

	private static long ttl(LocalDate to) {
		return to != null && to.isBefore(LocalDate.now().withDayOfMonth(1)) ? CLOSED_TTL_MS : CACHE_TTL_MS;
	}

	// Tổng khung lấy kèm từ truy vấn top (cột TotalK) -> findTotal cùng kỳ không cần truy vấn lại
	private void seedTotal(String cost, LocalDate from, LocalDate to, List<String> costCenters, Double totalK) {
		put(key("total", cost, from, to, costCenters, 0), to, totalK == null ? List.of() : List.of(totalK));
	}

	private static String key(String kind, String cost, LocalDate from, LocalDate to, List<String> costCenters, int limit) {
		return kind + '|' + cost + '|' + from + '|' + to + '|' + costCenters + '|' + limit;
	}

	/*
	 * Khoản lớn bất thường (explain_variance): dòng xuất kho đơn lẻ, đã trừ hàng trả kho, ≥ minAmountK
	 * hoặc Text / Category chứa từ khóa license / renewal / software / bản quyền / phần mềm.
	 * minAmountK null -> chỉ lọc theo từ khóa. Lớn trước, tối đa limit dòng.
	 */
	public List<CostLineDto> findUnusualLines(
			String cost,
			LocalDate from,
			LocalDate to,
			List<String> costCenters,
			Double minAmountK,
			int limit
	) {

		return new java.util.ArrayList<>(cached(unusualKey(cost, from, to, costCenters, minAmountK, limit), to, () -> jdbcTemplate.query(
				base(cost) + UNUSUAL_LINES,
				unusualParams(params(from, to, costCenters, limit), minAmountK),
				(rs, rowNum) -> toUnusualLine(rs))));
	}

	private static String unusualKey(String cost, LocalDate from, LocalDate to, List<String> costCenters, Double minAmountK, int limit) {
		return key("unusual:" + minAmountK, cost, from, to, costCenters, limit);
	}

	private static MapSqlParameterSource unusualParams(MapSqlParameterSource params, Double minAmountK) {

		params.addValue("minAmt", minAmountK != null ? minAmountK * 1000.0 : null, Types.DOUBLE);

		for (int i = 0; i < UNUSUAL_KEYWORDS.size(); i++) {
			params.addValue("kw" + i, "%" + UNUSUAL_KEYWORDS.get(i) + "%", Types.NVARCHAR);
		}

		return params;
	}

	private static CostLineDto toUnusualLine(ResultSet rs) throws SQLException {

		Date usedDate = rs.getDate("UsedDate");

		return new CostLineDto(
				rs.getString("Code"),
				rs.getString("Name"),
				rs.getString("Category"),
				usedDate != null ? usedDate.toLocalDate() : null,
				getDouble(rs, "AmtK")
		);
	}

	// ---------- Nạp trước cache cho nhiều bộ phận bằng 1 truy vấn ----------
	// Các bộ phận khác nhau chỉ ở cost center, cùng bảng + cùng kỳ: truy vấn riêng từng bộ phận đọc lại cùng khoảng dữ liệu 3 lần
	// (eval 2026-12-22: "3 tháng trước vật tư nào xuất nhiều nhất" 6–39 s, "Từ đầu năm vật tư nào bất thường" 10–30 s).
	// groups = cost center của từng bộ phận. Kết quả nằm trong cache của itemStats / itemMonthly / findUnusualLines tương ứng.

	public void warmItemStats(String cost, LocalDate from, LocalDate to, List<List<String>> groups) {
		warmGroups(cost, from, to, groups, 1, cc -> key("itemStats", cost, from, to, cc, 0),
				apply -> ITEM_AGG.formatted("CAST(NULL AS VARCHAR(10))", "", "g.Grp, Code, QtyUnit", "g.Grp AS Grp,", apply),
				p -> p, CostTopItemsRepository::toItemStat);
	}

	public void warmItemMonthly(String cost, LocalDate from, LocalDate to, List<List<String>> groups) {
		warmGroups(cost, from, to, groups, 1, cc -> key("itemMonthly", cost, from, to, cc, 0),
				apply -> ITEM_AGG.formatted("CONVERT(VARCHAR(7), UsedDate, 23)", "",
						"g.Grp, Code, QtyUnit, CONVERT(VARCHAR(7), UsedDate, 23)", "g.Grp AS Grp,", apply),
				p -> p, CostTopItemsRepository::toItemStat);
	}

	public void warmUnusualLines(String cost, LocalDate from, LocalDate to, List<List<String>> groups, Double minAmountK, int limit) {
		warmGroups(cost, from, to, groups, limit, cc -> unusualKey(cost, from, to, cc, minAmountK, limit),
				apply -> UNUSUAL_LINES_GROUPED.replace("{groupApply}", apply),
				p -> unusualParams(p, minAmountK), CostTopItemsRepository::toUnusualLine);
	}

	@FunctionalInterface
	private interface RowReader<T> {
		T read(ResultSet rs) throws SQLException;
	}

	private <T> void warmGroups(String cost, LocalDate from, LocalDate to, List<List<String>> groups, int limit,
								java.util.function.Function<List<String>, String> keyOf,
								java.util.function.UnaryOperator<String> sqlOf,
								java.util.function.UnaryOperator<MapSqlParameterSource> paramsOf,
								RowReader<T> reader) {

		List<List<String>> missing = groups.stream().distinct().filter(cc -> !isCached(keyOf.apply(cc))).toList();

		if (missing.isEmpty()) {
			return;
		}

		MapSqlParameterSource params = params(from, to, missing.stream().flatMap(List::stream).distinct().toList(), limit);
		StringBuilder apply = new StringBuilder("CROSS APPLY (SELECT CASE");
		List<List<T>> rows = new java.util.ArrayList<>();

		for (int i = 0; i < missing.size(); i++) {
			apply.append(" WHEN CC IN (:grp").append(i).append(") THEN ").append(i);
			params.addValue("grp" + i, missing.get(i));
			rows.add(new java.util.ArrayList<>());
		}
		apply.append(" END AS Grp) g");

		long startedAt = System.currentTimeMillis();

		jdbcTemplate.query(base(cost) + sqlOf.apply(apply.toString()), paramsOf.apply(params),
				(RowCallbackHandler) rs -> rows.get(rs.getInt("Grp")).add(reader.read(rs)));

		logSlow(keyOf.apply(missing.get(0)), startedAt);

		for (int i = 0; i < missing.size(); i++) {
			put(keyOf.apply(missing.get(i)), to, rows.get(i));
		}
	}

	/*
	 * Dòng xuất kho cả kỳ, thành tiền giảm dần (cùng thứ tự với findFilteredPage không lọc), đọc từng dòng qua callback,
	 * không gom list – dùng cho export Excel. Tối đa limit dòng.
	 */
	public void streamLines(
			String cost,
			LocalDate from,
			LocalDate to,
			String div,
			int limit,
			Consumer<CostTransactionLineDto> consumer
	) {

		jdbcTemplate.query(
				tableBase(cost) + LINES_PAGE,
				tableParams(cost, from, to, div, limit)
						.addValue("offset", 0, Types.INTEGER),
				(RowCallbackHandler) rs -> consumer.accept(toLine(rs))
		);
	}

	private static CostTransactionLineDto toLine(ResultSet rs) throws SQLException {

		Date usedDate = rs.getDate("UsedDate");

		// Nhóm cùng vật tư + cost center có trả kho (LINE_COLUMNS) -> tổng xuất / trả để FE hiện "đã trả x/y"
		CostTransactionLineDto.ReturnGroup returns = rs.getInt("HasReturn") == 1
				? new CostTransactionLineDto.ReturnGroup(
						getDouble(rs, "GIssueQty"),
						getDouble(rs, "GReturnQty"),
						getDouble(rs, "GIssueAmt"),
						getDouble(rs, "GReturnAmt"))
				: null;

		return new CostTransactionLineDto(
				usedDate != null ? usedDate.toLocalDate() : null,
				rs.getString("Code"),
				rs.getString("Name"),
				rs.getString("Category"),
				getDouble(rs, "Qty"),
				rs.getString("QtyUnit"),
				getDouble(rs, "UnitPrice"),
				getDouble(rs, "Amt"),
				rs.getString("CcCode"),
				rs.getString("CcName"),
				rs.getString("Machine"),
				returns,
				getDouble(rs, "Share")
		);
	}

	// cost: "T&SL" hoặc "RM"
	public List<CostTopItemDto> findTopItems(
			String cost,
			LocalDate from,
			LocalDate to,
			List<String> costCenters,
			int limit
	) {

		return new java.util.ArrayList<>(cached(key("topItems", cost, from, to, costCenters, limit), to, () -> {
			Double[] total = {null};
			List<CostTopItemDto> rows = jdbcTemplate.query(
					base(cost) + TOP_ITEMS,
					params(from, to, costCenters, limit),
					(rs, rowNum) -> {
						total[0] = getDouble(rs, "TotalK");
						return new CostTopItemDto(
								rs.getString("Code"),
								rs.getString("Name"),
								rs.getString("Category"),
								getDouble(rs, "Qty"),
								rs.getString("QtyUnit"),
								getDouble(rs, "AmtK")
						);
					}
			);
			seedTotal(cost, from, to, costCenters, total[0]);
			return rows;
		}));
	}

	public List<CostTopCostCenterDto> findTopCostCenters(
			String cost,
			LocalDate from,
			LocalDate to,
			List<String> costCenters,
			int limit
	) {

		return new java.util.ArrayList<>(cached(key("topCostCenters", cost, from, to, costCenters, limit), to, () -> {
			Double[] total = {null};
			List<CostTopCostCenterDto> rows = jdbcTemplate.query(
					base(cost) + TOP_COST_CENTERS,
					params(from, to, costCenters, limit),
					(rs, rowNum) -> {
						total[0] = getDouble(rs, "TotalK");
						return new CostTopCostCenterDto(
								rs.getString("CcName"),
								rs.getString("CcCode"),
								getDouble(rs, "AmtK")
						);
					}
			);
			seedTotal(cost, from, to, costCenters, total[0]);
			return rows;
		}));
	}

	// Tiền (K$, lớn trước) theo vật tư × cost center cho codes, và cho mọi vật tư của cost center ccName. codes rỗng -> rỗng
	public List<CostItemCenterDto> findItemCenters(
			String cost,
			LocalDate from,
			LocalDate to,
			List<String> costCenters,
			List<String> codes,
			String ccName
	) {

		if (codes.isEmpty()) {
			return List.of();
		}

		return new java.util.ArrayList<>(cached(key("itemCenters:" + ccName + codes, cost, from, to, costCenters, 0), to,
				() -> jdbcTemplate.query(
						base(cost) + ITEM_BY_COST_CENTER,
						params(from, to, costCenters, 0)
								.addValue("codes", codes)
								.addValue("ccName", ccName, Types.NVARCHAR),
						(rs, rowNum) -> new CostItemCenterDto(
								rs.getString("Code"),
								rs.getString("Name"),
								rs.getString("CcName"),
								getDouble(rs, "AmtK")
						)
				)));
	}

	public List<CostTopMachineDto> findTopMachines(
			String cost,
			LocalDate from,
			LocalDate to,
			List<String> costCenters,
			int limit
	) {

		return new java.util.ArrayList<>(cached(key("topMachines", cost, from, to, costCenters, limit), to, () -> jdbcTemplate.query(
				base(cost) + TOP_MACHINES,
				params(from, to, costCenters, limit),
				(rs, rowNum) -> new CostTopMachineDto(
						rs.getString("Machine"),
						getDouble(rs, "AmtK")
				)
		)));
	}

	// Thống kê từng vật tư trong [from, to] (cả khoảng)
	public List<CostItemStatDto> itemStats(String cost, LocalDate from, LocalDate to, List<String> costCenters) {
		return new java.util.ArrayList<>(cached(key("itemStats", cost, from, to, costCenters, 0), to, () -> jdbcTemplate.query(
				base(cost) + ITEM_STATS, params(from, to, costCenters, 1), (rs, rowNum) -> toItemStat(rs))));
	}

	// Thống kê từng vật tư theo tháng (period = yyyy-MM)
	public List<CostItemStatDto> itemMonthly(String cost, LocalDate from, LocalDate to, List<String> costCenters) {
		return new java.util.ArrayList<>(cached(key("itemMonthly", cost, from, to, costCenters, 0), to, () -> jdbcTemplate.query(
				base(cost) + ITEM_MONTHLY, params(from, to, costCenters, 1), (rs, rowNum) -> toItemStat(rs))));
	}

	// 1 vật tư theo ngày (period = yyyy-MM-dd), tăng dần theo ngày
	public List<CostItemStatDto> itemDaily(String cost, LocalDate from, LocalDate to, List<String> costCenters, String code) {
		return new java.util.ArrayList<>(cached(key("itemDaily:" + code, cost, from, to, costCenters, 0), to, () -> jdbcTemplate.query(
				base(cost) + ITEM_DAILY,
				params(from, to, costCenters, 1).addValue("code", code, Types.NVARCHAR),
				(rs, rowNum) -> toItemStat(rs))));
	}

	private static CostItemStatDto toItemStat(ResultSet rs) throws SQLException {

		Date last = rs.getDate("LastDate");

		return new CostItemStatDto(
				rs.getString("Period"),
				rs.getString("Code"),
				rs.getString("Name"),
				rs.getString("Category"),
				rs.getString("QtyUnit"),
				getDouble(rs, "Qty"),
				getDouble(rs, "AmtK"),
				rs.getInt("Lines"),
				rs.getInt("Days"),
				getDouble(rs, "PosQty"),
				getDouble(rs, "PosAmt"),
				getDouble(rs, "MinPrice"),
				getDouble(rs, "MaxPrice"),
				last != null ? last.toLocalDate() : null
		);
	}

	// Tổng K$ của mọi dòng thỏa bộ lọc (gồm cả dòng âm); không có dòng -> null
	public Double findTotal(
			String cost,
			LocalDate from,
			LocalDate to,
			List<String> costCenters
	) {

		List<Double> result = cached(key("total", cost, from, to, costCenters, 0), to, () -> jdbcTemplate.query(
				base(cost) + TOTAL,
				params(from, to, costCenters, 1),
				(rs, rowNum) -> getDouble(rs, "AmtK")
		));

		return result.isEmpty() ? null : result.get(0);
	}

	public int countRows(
			String cost,
			LocalDate from,
			LocalDate to,
			List<String> costCenters
	) {

		Integer count = jdbcTemplate.queryForObject(
				base(cost) + COUNT_ROWS,
				params(from, to, costCenters, 1),
				Integer.class
		);

		return count != null ? count : 0;
	}

	// Category trong dữ liệu trùng tên chỉ số / loại chi phí của màn hình (vd RM có Category "FC") -> "Category FC"
	// (eval 2026-12-22 #142: "FC fell -0.51 K$" bị hiểu là target FC giảm)
	private static final java.util.Set<String> AMBIGUOUS_CATEGORIES = java.util.Set.of("FC", "PL", "BP", "OT", "RM", "T&SL");

	static String categoryLabel(String label) {
		return label != null && AMBIGUOUS_CATEGORIES.contains(label.trim().toUpperCase(java.util.Locale.ROOT))
				? "Category " + label.trim() : label;
	}

	// Category -> K$ (key "(trống)" nếu không có Category; trùng tên chỉ số -> categoryLabel)
	public Map<String, Double> sumByCategory(
			String cost,
			LocalDate from,
			LocalDate to,
			List<String> costCenters
	) {
		return new LinkedHashMap<>(cached(key("sumByCategory", cost, from, to, costCenters, 0), to, () -> {
			Map<String, Double> map = new LinkedHashMap<>();
			sumByLabel(base(cost) + SUM_BY_CATEGORY, from, to, costCenters)
					.forEach((label, amount) -> map.merge(categoryLabel(label), amount, Double::sum));
			// Mọi dòng đều thuộc 1 Category (kể cả "(trống)") -> tổng = tổng khung, nạp sẵn findTotal
			if (!map.isEmpty()) {
				seedTotal(cost, from, to, costCenters, map.values().stream().mapToDouble(Double::doubleValue).sum());
			}
			return map;
		}));
	}

	// Tổng K$ theo vật tư (Code + Text, trả riêng từng cột để tool tự ghép nhãn)
	public List<CostItemAmountDto> sumByItem(
			String cost,
			LocalDate from,
			LocalDate to,
			List<String> costCenters
	) {

		return new java.util.ArrayList<>(cached(key("sumByItem", cost, from, to, costCenters, 0), to, () -> jdbcTemplate.query(
				base(cost) + SUM_BY_ITEM,
				params(from, to, costCenters, 1),
				(rs, rowNum) -> new CostItemAmountDto(
						rs.getString("Code"),
						rs.getString("Name"),
						getDouble(rs, "AmtK")
				)
		)));
	}

	private Map<String, Double> sumByLabel(
			String sql,
			LocalDate from,
			LocalDate to,
			List<String> costCenters
	) {

		Map<String, Double> result = new LinkedHashMap<>();

		jdbcTemplate.query(
				sql,
				params(from, to, costCenters, 1),
				(RowCallbackHandler) rs -> {
					String label = rs.getString("Label");
					Double amount = getDouble(rs, "AmtK");
					// Label trùng (vd Code khác nhau nhưng rỗng) -> cộng dồn
					result.merge(
							label == null || label.isBlank() ? "(trống)" : label,
							amount != null ? amount : 0.0,
							Double::sum
					);
				}
		);

		return result;
	}

	// =========================================================
	// BẢNG GIAO DỊCH CÓ TÌM / LỌC / SẮP XẾP (drawer – /detail/transactions)
	//
	// Điều kiện đều chạy trên CTE B (cột đã chuẩn hóa) -> cùng phạm vi dòng với findLines / countRows.
	// 1 truy vấn cho cả trang + tổng (COUNT / SUM OVER ()), thay vì countRows + findTotal + findLines.
	// Phạm vi 1 khung × tối đa 1 tháng. Chỉ cache trang đầu không lọc (mở khung là gọi, câu nặng nhất);
	// có tìm / lọc / sang trang thì không cache (quá đa dạng).
	//
	// div: PRESS | MOLD | GUIDE. T&SL gồm cả dòng chi phí chung × tỷ lệ của div (TSL_SHARED_BASE);
	// RM chỉ cost center trực tiếp (Actual RM không phân bổ chi phí chung).
	// =========================================================

	// Chuỗi tìm: ghép các cột chữ (NULL -> ''), Đ/đ -> D/d, so sánh không phân biệt hoa thường / dấu
	private static final String SEARCH_TEXT =
			"(REPLACE(REPLACE(CONCAT(Code, N' ', Name, N' ', Category, N' ', CcCode, N' ', "
					+ "NULLIF(CcName, N'(trống)'), N' ', Machine), N'Đ', N'D'), N'đ', N'd') COLLATE Latin1_General_CI_AI)";

	// %1$s = điều kiện thêm (AND ...), %2$s = ORDER BY. Nhóm trả kho tính trên cả kỳ (R), lọc sau.
	private static final String FILTERED_PAGE = RETURN_GROUPS + LINE_COLUMNS + """
			       , COUNT(*) OVER ()          AS Cnt,
			       SUM(Amt) OVER () / 1000.0 AS TotK
			FROM R
			WHERE 1 = 1
			%1$s
			ORDER BY %2$s
			OFFSET :offset ROWS FETCH NEXT :limit ROWS ONLY
			""";

	private static final String FILTERED_SUMMARY = """
			SELECT COUNT(*) AS Cnt, SUM(Amt) / 1000.0 AS TotK
			FROM B
			WHERE CC IN (:costCenters)
			%1$s
			""";

	// Giá trị khác nhau của 1 cột + số dòng; Groups = tổng số giá trị (trước TOP). %1$s = biểu thức cột, %2$s = điều kiện
	private static final String FACET = """
			SELECT TOP (:limit)
			       %1$s             AS Value,
			       COUNT(*)         AS Cnt,
			       COUNT(*) OVER () AS Groups
			FROM B
			WHERE CC IN (:costCenters)
			%2$s
			GROUP BY %1$s
			ORDER BY CASE WHEN %1$s IS NULL THEN 1 ELSE 0 END, %1$s
			""";

	// Tie-breaker cố định để phân trang ổn định (không lặp / thiếu dòng giữa các trang).
	// Mỗi phần tử 1 cột: orderBy bỏ cột đang sắp xếp ra khỏi đây – SQL Server cấm 1 cột xuất hiện 2 lần
	// trong ORDER BY (Msg 169, trước đây sort=qty / amountK lỗi 500).
	private static final List<String> TIE_BREAKERS = List.of(
			"Amt DESC", "UsedDate", "Code", "Name", "CcName", "Machine", "Qty", "UnitPrice"
	);

	public record FilteredSummary(long total, Double totalK) {
	}

	public record FilteredPage(long total, Double totalK, List<CostTransactionLineDto> lines) {
	}

	public record FacetRow(String value, long count) {
	}

	// groups = tổng số giá trị khác nhau (có thể > rows.size() khi bị cắt bởi limit)
	public record FacetRows(long groups, List<FacetRow> rows) {
	}

	/*
	 * 1 trang giao dịch theo bộ lọc + tổng số dòng / tổng K$ của mọi dòng thỏa bộ lọc.
	 * Trang vượt quá số dòng -> không có dòng nào mang Cnt, đếm lại bằng summarizeFiltered.
	 */
	public FilteredPage findFilteredPage(
			String cost,
			LocalDate from,
			LocalDate to,
			String div,
			CostTransactionFilter filter,
			int offset,
			int limit
	) {

		if (filter.isEmpty() && offset == 0) {
			return cached(firstPageKey(cost, from, to, div, limit), to,
					() -> queryFilteredPage(cost, from, to, div, filter, offset, limit));
		}

		return queryFilteredPage(cost, from, to, div, filter, offset, limit);
	}

	// Nút Làm mới: bỏ trang đầu đang nhớ, lần đọc sau lấy từ DB
	public void evictFirstPage(String cost, LocalDate from, LocalDate to, String div, int limit) {
		cache.remove(firstPageKey(cost, from, to, div, limit));
	}

	private static String firstPageKey(String cost, LocalDate from, LocalDate to, String div, int limit) {
		return key("firstPage", cost, from, to, List.of(div), limit);
	}

	private FilteredPage queryFilteredPage(
			String cost,
			LocalDate from,
			LocalDate to,
			String div,
			CostTransactionFilter filter,
			int offset,
			int limit
	) {

		MapSqlParameterSource params = tableParams(cost, from, to, div, limit)
				.addValue("offset", offset, Types.INTEGER);
		String sql = tableBase(cost) + FILTERED_PAGE.formatted(conditions(filter, params), orderBy(filter));

		long[] total = {-1};
		Double[] totalK = {null};

		List<CostTransactionLineDto> lines = jdbcTemplate.query(sql, params, (rs, rowNum) -> {
			total[0] = rs.getLong("Cnt");
			totalK[0] = getDouble(rs, "TotK");
			return toLine(rs);
		});

		if (total[0] < 0) {
			FilteredSummary summary = summarizeFiltered(cost, from, to, div, filter);
			return new FilteredPage(summary.total(), summary.totalK(), List.of());
		}

		return new FilteredPage(total[0], totalK[0], lines);
	}

	// Số dòng + tổng K$ thỏa bộ lọc (không có dòng -> total 0, totalK null)
	public FilteredSummary summarizeFiltered(
			String cost,
			LocalDate from,
			LocalDate to,
			String div,
			CostTransactionFilter filter
	) {

		MapSqlParameterSource params = tableParams(cost, from, to, div, 1);
		String sql = tableBase(cost) + FILTERED_SUMMARY.formatted(conditions(filter, params));

		List<FilteredSummary> rows = jdbcTemplate.query(sql, params,
				(rs, rowNum) -> new FilteredSummary(rs.getLong("Cnt"), getDouble(rs, "TotK")));

		return rows.isEmpty() ? new FilteredSummary(0, null) : rows.get(0);
	}

	// Như findFilteredPage nhưng đọc từng dòng qua callback (export), tối đa limit dòng
	public void streamFilteredLines(
			String cost,
			LocalDate from,
			LocalDate to,
			String div,
			CostTransactionFilter filter,
			int limit,
			Consumer<CostTransactionLineDto> consumer
	) {

		MapSqlParameterSource params = tableParams(cost, from, to, div, limit)
				.addValue("offset", 0, Types.INTEGER);
		String sql = tableBase(cost) + FILTERED_PAGE.formatted(conditions(filter, params), orderBy(filter));

		jdbcTemplate.query(sql, params, (RowCallbackHandler) rs -> consumer.accept(toLine(rs)));
	}

	/*
	 * Giá trị cho dropdown lọc của 1 cột: áp dụng từ khóa + bộ lọc các cột KHÁC (bỏ bộ lọc của chính cột này).
	 * facetQ: chỉ giữ giá trị chứa chuỗi này (không phân biệt hoa thường / dấu). Giá trị trống -> null.
	 * Thứ tự: theo giá trị tăng dần (ngày: yyyy-MM-dd nên đúng thứ tự thời gian), trống cuối cùng.
	 */
	public FacetRows findFacet(
			String cost,
			LocalDate from,
			LocalDate to,
			String div,
			CostTransactionFilter filter,
			CostTransactionFilter.FacetColumn column,
			String facetQ,
			int limit
	) {

		MapSqlParameterSource params = tableParams(cost, from, to, div, limit);
		String where = conditions(filter.without(column), params);

		String q = searchToken(facetQ);
		if (!q.isEmpty()) {
			where += "  AND (REPLACE(REPLACE(" + column.expression() + ", N'Đ', N'D'), N'đ', N'd') "
					+ "COLLATE Latin1_General_CI_AI) LIKE :facetQ ESCAPE '\\'\n";
			params.addValue("facetQ", "%" + likeEscape(q) + "%", Types.NVARCHAR);
		}

		long[] groups = {0};
		List<FacetRow> rows = jdbcTemplate.query(
				tableBase(cost) + FACET.formatted(column.expression(), where),
				params,
				(rs, rowNum) -> {
					groups[0] = rs.getLong("Groups");
					return new FacetRow(rs.getString("Value"), rs.getLong("Cnt"));
				}
		);

		return new FacetRows(groups[0], rows);
	}

	// AND ... cho bộ lọc; giá trị đưa vào params (không ghép chuỗi từ request vào SQL)
	private static String conditions(CostTransactionFilter filter, MapSqlParameterSource params) {

		StringBuilder sb = new StringBuilder();

		List<String> tokens = filter.tokens().stream()
				.map(CostTopItemsRepository::searchToken)
				.filter(t -> !t.isEmpty())
				.toList();

		for (int i = 0; i < tokens.size(); i++) {
			sb.append("  AND ").append(SEARCH_TEXT).append(" LIKE :q").append(i).append(" ESCAPE '\\'\n");
			params.addValue("q" + i, "%" + likeEscape(tokens.get(i)) + "%", Types.NVARCHAR);
		}

		if (!filter.dates().isEmpty()) {
			sb.append("  AND UsedDate IN (:fDates)\n");
			params.addValue("fDates", filter.dates().stream().map(Date::valueOf).toList());
		}

		inClause(sb, params, "Code", "fCode", filter.codes());
		inClause(sb, params, "Name", "fName", filter.names());
		inClause(sb, params, "Category", "fCategory", filter.categories());
		inClause(sb, params, "NULLIF(CcName, N'(trống)')", "fCostCenter", filter.costCenters());
		inClause(sb, params, "Machine", "fMachine", filter.machines());

		return sb.toString();
	}

	// values có "" -> thêm "OR cột IS NULL" (ô trống)
	private static void inClause(
			StringBuilder sb,
			MapSqlParameterSource params,
			String expression,
			String name,
			List<String> values
	) {

		if (values.isEmpty()) {
			return;
		}

		List<String> nonBlank = values.stream()
				.filter(v -> v != null && !v.isBlank())
				.map(String::trim)
				.distinct()
				.toList();
		boolean blank = values.stream().anyMatch(v -> v == null || v.isBlank());

		List<String> parts = new java.util.ArrayList<>();

		if (!nonBlank.isEmpty()) {
			parts.add(expression + " IN (:" + name + ")");
			params.addValue(name, nonBlank);
		}
		if (blank) {
			parts.add(expression + " IS NULL");
		}

		sb.append("  AND (").append(String.join(" OR ", parts)).append(")\n");
	}

	// Cột sắp xếp lấy từ enum (whitelist); NULL luôn cuối; sau đó tie-breaker cố định.
	// Mặc định / theo thành tiền: theo cặp xuất / trả kho (dòng trả nằm ngay dưới dòng xuất, cặp trả hết xuống cuối).
	private static String orderBy(CostTransactionFilter filter) {

		if (filter.sort() == null) {
			return GROUPED_AMOUNT_ORDER.formatted("DESC");
		}

		if (filter.sort() == CostTransactionFilter.SortField.AMOUNT) {
			return GROUPED_AMOUNT_ORDER.formatted(filter.ascending() ? "ASC" : "DESC");
		}

		String column = filter.sort().column();

		// tie-breaker trừ cột đang sắp xếp ("Amt DESC" -> cột "Amt")
		String rest = TIE_BREAKERS.stream()
				.filter(t -> !t.split(" ")[0].equals(column))
				.collect(java.util.stream.Collectors.joining(", "));

		return "CASE WHEN " + column + " IS NULL THEN 1 ELSE 0 END, "
				+ column + (filter.ascending() ? " ASC" : " DESC") + ", "
				+ rest;
	}

	// Đ/đ -> D/d (khớp REPLACE phía SQL); bỏ khoảng trắng thừa
	private static String searchToken(String value) {
		return value == null ? "" : value.trim().replace('Đ', 'D').replace('đ', 'd');
	}

	// Ký tự đặc biệt của LIKE (dùng ESCAPE '\')
	private static String likeEscape(String value) {
		return value
				.replace("\\", "\\\\")
				.replace("%", "\\%")
				.replace("_", "\\_")
				.replace("[", "\\[");
	}

	private static String base(String cost) {

		return switch (cost) {
			case "T&SL" -> TSL_BASE;
			case "RM" -> RM_BASE;
			default -> throw new IllegalArgumentException("cost must be T&SL or RM");
		};
	}

	// CTE B của bảng giao dịch: T&SL thêm dòng chi phí chung × tỷ lệ; RM như base
	private static String tableBase(String cost) {
		return "T&SL".equals(cost) ? TSL_SHARED_BASE : base(cost);
	}

	private static MapSqlParameterSource tableParams(String cost, LocalDate from, LocalDate to, String div, int limit) {

		List<String> costCenters = new java.util.ArrayList<>(CostMonitoringSnapshot.DIV_COST_CENTERS.get(div));

		if ("T&SL".equals(cost)) {
			costCenters.addAll(TSL_SHARED_CENTERS);
		}

		return params(from, to, costCenters, limit)
				.addValue("shareDiv", div, Types.NVARCHAR);
	}

	private static MapSqlParameterSource params(
			LocalDate from,
			LocalDate to,
			List<String> costCenters,
			int limit
	) {

		return new MapSqlParameterSource()
				.addValue("fromDate", Date.valueOf(from), Types.DATE)
				.addValue("toDate", Date.valueOf(to), Types.DATE)
				.addValue("costCenters", costCenters)
				.addValue("limit", limit, Types.INTEGER);
	}

	private static Double getDouble(ResultSet rs, String column) throws SQLException {

		Object value = rs.getObject(column);

		return value instanceof Number number ? number.doubleValue() : null;
	}
}
