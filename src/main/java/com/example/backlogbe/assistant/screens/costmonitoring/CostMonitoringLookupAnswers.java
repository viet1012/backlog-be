package com.example.backlogbe.assistant.screens.costmonitoring;

import com.example.backlogbe.assistant.core.screen.AnswerGuide;
import com.example.backlogbe.assistant.screens.costmonitoring.dto.CostItemAmountDto;
import com.example.backlogbe.assistant.screens.costmonitoring.dto.CostLineDto;
import com.example.backlogbe.assistant.screens.costmonitoring.dto.CostTopItemDto;
import com.example.backlogbe.assistant.screens.costmonitoring.repository.CostTopItemsRepository;
import com.example.backlogbe.assistant.screens.costmonitoring.repository.CostWorkingDateRepository;
import com.example.backlogbe.assistant.screens.costmonitoring.repository.CostWorkingDateRepository.WorkingDay;
import com.example.backlogbe.dto.costmonitoring.CostChartDto;
import com.example.backlogbe.dto.costmonitoring.CostChartPointDto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

import static com.example.backlogbe.assistant.screens.costmonitoring.CmText.t;

// =========================================================
// CÂU TRẢ LỜI TRA CỨU COST MONITORING (template, KHÔNG gọi LLM)
//
// Lý do (audit log 2026-11-09): các câu tra cứu đơn giản đi LLM mất 8–19 s / câu dù số đã có sẵn.
// Chạy TRƯỚC phân loại intent của CostMonitoringAnswerGuide; không khớp / thiếu dữ liệu -> null (luồng cũ).
//
// Loại câu hỏi (câu đã bỏ dấu, CostMonitoringIntentClassifier.fold):
//   top_detail       : máy / cost center / Category + (nhất / top / lớn …), vd "máy nào chi nhiều nhất",
//                      "cost center nào tốn nhất của guide". Mỗi khung xếp riêng; máy chỉ T&SL.
//   top_item         : vật tư + (nhất / top / lớn / mắc / đắt / chính …), vd "mã vật tư nào mắc nhất",
//                      "vật tư lớn trong press t&sl là gì". Không áp dụng cho máy / cost center / Category /
//                      1 ngày cụ thể (LLM + pre-fetch get_top_items lo).
//                      1 khung -> top 5; nhiều khung -> vật tư lớn nhất của từng khung.
//                      "mắc / đắt / expensive": thêm đơn giá TB = tổng chi / số lượng (xếp hạng vẫn theo tổng chi).
//   top_day          : "ngày nào / hôm nào" + "nhiều / cao / lớn nhất" -> ngày chi lớn nhất (+ 2 ngày kế tiếp).
//   remaining_budget : "còn lại / tối đa / được chi / ngân sách" + "mỗi ngày / 1 ngày / per day" ->
//                      (Fluct − Actual) / ngày làm việc còn lại (WD_Office, như target ngày của màn hình chi tiết),
//                      so với tốc độ chi hiện tại (CostMonitoringAssessment.currentRate).
//   anomaly_today    : (bất thường / đột biến / unusual / spike) + (hôm nay / hôm qua / mới nhất / today) ->
//                      ngày có chi gần nhất của từng khung so với trung bình các ngày có chi khác trong tháng
//                      (đột biến: ≥ SPIKE_RATIO lần và ≥ SPIKE_MIN_K) + khoản lớn bất thường trong ngày đó
//                      (1 dòng ≥ 10% Actual). CostMonitoringAnswerGuide ghép tiếp template tổng quan tháng
//                      (khung dự báo vượt) – giữ hành vi cũ "hôm nay = tháng tính đến ngày có actual mới nhất".
//   when_exceed      : (khi nào / bao giờ / lúc nào / when) + (vượt / over / exceed), không hỏi riêng FC / PL ->
//                      ngày dự kiến vượt Fluct theo Estimate (CostMonitoringSnapshot.estimateCrossDay) từng khung.
//   data_update      : (cập nhật / update) + (khi nào / chưa / mới nhất …) -> ngày có Actual T&SL / RM / OT.
//   estimate_concept : "Estimate là gì / cách tính" -> định nghĩa cố định.
//   ot_no_data       : when_exceed / day_spend chỉ về OT, tháng chưa nạp Actual OT -> nói rõ chưa có số.
//   when_exceed_fc   : (khi nào) + (vượt) + FC (không Fluct / PL / BP) -> ngày đầu tiên Estimate (MTD) > FC tháng.
//   when_exceed_pl   : (khi nào) + (vượt) + PL (không Fluct / FC / BP) -> ngày đầu tiên Estimate (MTD) > PL tháng.
//   week_compare     : "tuần trước" + (so với / tốc độ / nhanh / chậm) -> K$ / ngày làm việc tuần này so với tuần trước.
//   remaining_budget : thêm "phải giảm chi bao nhiêu" (REDUCE); dòng ghi cả K$/ngày cần giảm và %.
//   trend            : 1–3 khung (nhiều khung ghép template từng khung).
// Bỏ qua: câu hỏi nguyên nhân, so sánh, tháng trước / cùng kỳ; tháng đã kết thúc (trừ top_item / top_day).
// Khung: CostMonitoringQuestion.frame (câu hỏi + ô drawer); không xác định được -> bộ phận nêu trong câu (hoặc cả 3)
//   × loại chi phí nêu trong câu (hoặc T&SL, RM; thêm OT khi tháng có Actual OT và câu hỏi không về vật tư –
//   OT nạp từ file Daily Cost monitoring vào dbo.CostOtDaily, không có vật tư / dòng xuất kho).
// =========================================================
@Slf4j
@Component
@RequiredArgsConstructor
public class CostMonitoringLookupAnswers {

	static final String TOP_ITEM = "top_item";
	static final String TOP_DAY = "top_day";
	static final String REMAINING_BUDGET = "remaining_budget";
	static final String ANOMALY_TODAY = "anomaly_today";
	static final String TOP_DETAIL = "top_detail";
	static final String DAY_SPEND = "day_spend";
	static final String WEEK_SPEND = "week_spend";
	// "Vì sao Fluct của X bị hạ", "Target X được nâng hay hạ" (test 2026-11-10 ext-53: LLM nói Ratio +3.6% làm Fluct
	// thấp hơn FC – sai chiều; ext-55: không nêu K$)
	static final String TARGET_CHANGE = "target_change";
	// "Có ngày nào tăng đột biến không" (test 2026-11-10 ext-54: LLM trả lời không kèm số)
	static final String SPIKE_DAYS = "spike_days";
	// "X đã vượt FC rồi à / chưa" (test 2026-11-10 ext-12: LLM chỉ nói Actual chưa đạt FC, bỏ dự báo vượt FC +32.4 K$)
	static final String ALREADY_OVER = "already_over";
	private static final Pattern ALREADY = CostMonitoringQuestion.word(
			"da vuot|vuot roi|vuot chua|already over|already exceeded|already above");
	// "Ai là người chi nhiều nhất" (ext-30: LLM hiểu thành bộ phận, cộng T&SL + RM = 223 K$)
	static final String NO_PERSON = "no_person";
	private static final Pattern PERSON = CostMonitoringQuestion.word(
			"ai la nguoi|nguoi nao|nhan vien nao|ai chi|ai xai|ai dung|ai tieu|who spent|who spends|which person|which employee");
	private static final Pattern ANY_DAY = CostMonitoringQuestion.word(
			"ngay nao|co ngay|nhung ngay|cac ngay|hom nao|which day|which days|any day|any days");

	private static final Pattern TARGET_WORD = CostMonitoringQuestion.word("fluct|target|muc tieu|tgt");
	private static final Pattern TARGET_MOVE = CostMonitoringQuestion.word(
			// không nhận "hạ" / "nâng" đứng riêng: "hả" (trợ từ) bỏ dấu cũng là "ha"
			"bi ha|ha xuong|duoc nang|nang len|nang hay ha|giam|tang|thay doi|bien dong|dieu chinh"
					+ "|lowered|raised|cut|changed|change|lower|raise");
	// "vượt Fluct / target" là câu dự báo; "Fluct là gì" là khái niệm
	private static final Pattern TARGET_EXCLUDE = CostMonitoringQuestion.word(
			"vuot|exceed|over|la gi|what is|cach tinh|cong thuc|vat tu|may|cost center|category|ngay nao");
	static final String REMAINING_DAYS = "remaining_days";
	static final String GREETING = "greeting";
	static final String COMMON_ITEM = "common_item";
	// "So sánh vật tư PRESS T&SL với MOLD T&SL": top 5 vật tư mỗi khung + mã chung (test 2026-11-18 ext-129: LLM 43 s, gán nhầm mã)
	static final String ITEM_COMPARE = "item_compare";
	private static final Pattern ITEM_COMPARE_WORD = CostMonitoringQuestion.word("so sanh|vs|versus|compare|khac nhau|khac gi");
	private static final Pattern ITEM_COMPARE_EXCLUDE = CostMonitoringQuestion.word(
			"thang truoc|cung ky|last month|previous month|tang|giam|increase|decrease|gia|price|vi sao|tai sao|why");
	static final String PREV_MONTH = "prev_month";
	static final String TREND = "trend";
	static final String FRAME_VALUE = "frame_value";
	static final String WHY_FRAME = "why_frame";
	// "Vật tư / Category nào làm X tăng (giảm) so với tháng trước": chênh cùng kỳ tính sẵn
	// (audit test 2026-11-10: qua LLM 50 s, ghi "+3.7%" là % tăng trong khi đó là chênh / Actual)
	static final String ITEM_CHANGE = "item_change";

	// "Khi nào / bao giờ X vượt Fluct" (test 2026-11-10 ext-73..77: qua LLM 28–42 s; ext-77 bỏ sót GUIDE T&SL và
	// ghép PRESS RM "theo tốc độ hiện tại"): ngày dự kiến vượt tính sẵn (CostMonitoringSnapshot.estimateCrossDay)
	static final String WHEN_EXCEED = "when_exceed";
	private static final Pattern WHEN_WORD = CostMonitoringQuestion.word("khi nao|bao gio|luc nao|when");
	private static final Pattern EXCEED_WORD = CostMonitoringQuestion.word("vuot|over|exceed|exceeds|exceeded");
	private static final Pattern OTHER_TARGET = CostMonitoringQuestion.word("fc|fc tgt|pl|pl tgt|bp");
	private static final Pattern FLUCT_WORD = CostMonitoringQuestion.word("fluct|fluc|target|muc tieu|ngan sach|budget");
	// "Khi nào X vượt FC" (test 2026-11-11 ext-93: LLM gán ngày vượt Fluct 28/11 cho FC): ngày đầu tiên Estimate (MTD) > FC
	static final String WHEN_EXCEED_FC = "when_exceed_fc";
	static final String WHEN_EXCEED_PL = "when_exceed_pl";
	static final String BP_COMPARE = "bp_compare";
	private static final Pattern BP_WORD = CostMonitoringQuestion.word("bp|bp tgt|business plan");
	private static final Pattern BP_ASK = CostMonitoringQuestion.word(
			"so voi|so sanh|the nao|ra sao|vuot|compare|versus|vs|against|bao nhieu|how");
	private static final Pattern FC_WORD = CostMonitoringQuestion.word("fc|fc tgt");
	// "So với tuần trước, tốc độ chi có giảm không" (ext-110: chỉ trả tổng tuần trước, không so)
	static final String WEEK_COMPARE = "week_compare";
	private static final Pattern WEEK_COMPARE_WORD = CostMonitoringQuestion.word(
			"so voi|toc do|nhanh hon|cham hon|nhanh|cham|tang hay giam|vs|faster|slower|pace|rate");
	// "Mỗi ngày X phải giảm chi bao nhiêu" (ext-102: qua LLM 59 s, trả 0.8 K$/ngày – sai) -> remaining_budget
	private static final Pattern REDUCE = CostMonitoringQuestion.word(
			"giam chi bao nhieu|giam bao nhieu|giam bot bao nhieu|cat giam bao nhieu|how much to cut|cut how much"
					+ "|reduce by how much|how much should we cut|how much must we cut"
					// văn nói (1440 ext-196 / 197: "kịp kéo về không", "phải siết bao nhiêu mỗi ngày" – LLM tính Fluct / 30)
					+ "|siet bao nhieu|phai siet|siet lai|keo ve|keo lai|kip keo|giam xai|bot xai");
	// "Khi nào dữ liệu cập nhật" (ext-84 / 85: LLM bịa "buổi sáng hôm sau"): chỉ nêu ngày có actual từ snapshot
	static final String DATA_UPDATE = "data_update";
	private static final Pattern UPDATE_WORD = CostMonitoringQuestion.word(
			"cap nhat|update|updated|updates|refresh|refreshed");
	private static final Pattern UPDATE_ASK = CostMonitoringQuestion.word(
			"khi nao|bao gio|luc nao|when|how often|bao lau|den ngay nao|den hom nao|moi nhat|chua|latest");
	// "Estimate là gì" (ext-92: LLM nói Estimate theo nhịp Fluct – sai)
	static final String ESTIMATE_CONCEPT = "estimate_concept";
	// "đường nét đứt trên chart" = Estimate (1440 ext-206: LLM nói là FC TGT)
	private static final Pattern ESTIMATE_WORD = CostMonitoringQuestion.word(
			"estimate|est|net dut|duong net dut|duong dut|duong gach|dashed line|dashed|dotted line");
	private static final Pattern CONCEPT_WORD = CostMonitoringQuestion.word(
			"la gi|nghia la|y nghia|cach tinh|tinh the nao|tinh nhu the nao|cong thuc|what is|what does|meaning|how is");
	// OT chỉ có FC / Fluct (không Actual theo ngày, không Estimate) – ext-82: LLM đọc Fluct làm "chi phí ngày 28"
	static final String OT_NO_DATA = "ot_no_data";

	// top_detail: xếp hạng theo máy / cost center / Category (mỗi khung xếp riêng, không cộng T&SL với RM)
	enum Dimension {
		MACHINE, COST_CENTER, CATEGORY
	}

	// Loại chi phí có dòng xuất kho / vật tư (CostTool, CostRm). OT (dbo.CostOtDaily) chỉ có số theo ngày.
	private static final List<String> COSTS = List.of("T&SL", "RM");

	// Lookup dựa trên vật tư / dòng xuất kho -> không áp dụng cho OT
	private static final Set<String> ITEM_KINDS = Set.of(TOP_ITEM, TOP_DETAIL, COMMON_ITEM, ITEM_CHANGE, ITEM_COMPARE);

	private static final int TOP_ITEMS_ONE = 5;
	// "top 10 vật tư", "10 máy …": số dòng người dùng yêu cầu (1 khung), tối đa MAX_TOP
	private static final int MAX_TOP = 20;
	private static final Pattern TOP_N = CostMonitoringQuestion.word(
			"top (\\d{1,2})|(\\d{1,2}) (?:vat tu|ma vat tu|may|cost center|category|loai vat tu|items?|machines?)");
	private static final int TOP_DAYS_NEXT = 2;

	// Đột biến: chi ngày gần nhất ≥ 2 lần trung bình các ngày có chi khác, và ≥ 1.0 K$
	private static final double SPIKE_RATIO = 2.0;
	private static final double SPIKE_MIN_K = 1.0;
	private static final double UNUSUAL_SHARE = 0.10;
	private static final int MAX_UNUSUAL = 3;

	private static final Pattern WHY = CostMonitoringQuestion.word(
			"vi sao|tai sao|nguyen nhan|ly do|do dau|why|cause|reason");
	private static final Pattern EXCLUDED = CostMonitoringQuestion.word(
			"so sanh|thang truoc|cung ky|compare|previous month|last month|vs|versus");

	private static final Pattern ITEM = CostMonitoringQuestion.word(
			"vat tu|ma vat tu|ma hang|item|items|material|materials");
	private static final Pattern ITEM_RANK = CostMonitoringQuestion.word(
			"nhat|top|lon|chinh|mac|dat|nhieu|highest|most|biggest|largest|expensive|costliest");
	private static final Pattern EXPENSIVE = CostMonitoringQuestion.word("mac|dat|expensive|costliest");
	// Hỏi máy / cost center / Category: không phải danh sách vật tư
	private static final Pattern NOT_ITEM = CostMonitoringQuestion.word(
			"may|cost center|category|loai vat tu|machine|machines");

	private static final Pattern COST_CENTER = CostMonitoringQuestion.word(
			"cost center|cost centers|costcenter|cost centre|trung tam chi phi");
	private static final Pattern CATEGORY = CostMonitoringQuestion.word(
			"category|categories|loai vat tu|nhom vat tu");
	private static final Pattern MACHINE_EN = CostMonitoringQuestion.word("machine|machines");
	// "máy" có dấu (câu gốc); "may" không dấu trùng "mấy" -> chỉ nhận vài cụm rõ nghĩa
	// "nhà máy" (factory) không tính (test 2026-11-11 ext-114)
	private static final Pattern MACHINE_VI = Pattern.compile("(?<!\\p{L})(?<!nhà )máy(?!\\p{L})");
	private static final Pattern MACHINE_FOLDED = CostMonitoringQuestion.word(
			"may nao|top may|top \\d{1,2} may|cac may|may chi|may ton|may lon");

	private static final int TOP_DETAIL_ONE = 5;
	private static final int TOP_DETAIL_FEW = 3;
	private static final int TOP_DETAIL_FEW_FRAMES = 3;

	// "ngày mấy / hôm mấy" (audit 2026-11-17 "press ngày mấy có ot cao nhất": qua LLM, trả 30/11 28.4 K$ – ngày chưa tới,
	// đọc nhầm cột Estimate). "mấy" bỏ dấu = "may" nhưng chỉ khớp cụm "ngay may" / "hom may", không trùng MACHINE_FOLDED.
	private static final Pattern WHICH_DAY = CostMonitoringQuestion.word("ngay nao|hom nao|ngay may|hom may|which day|what day");
	private static final Pattern DAY_ASK_MAY = CostMonitoringQuestion.word("(ngay|hom) may");
	private static final Pattern MOST = CostMonitoringQuestion.word(
			"nhieu nhat|cao nhat|lon nhat|ton nhat|most|highest|largest|biggest");

	private static final Pattern BUDGET = CostMonitoringQuestion.word(
			"con lai|toi da|duoc chi|ngan sach|remaining|max|maximum|budget|allowed"
					// 1440 ext-213 "Mỗi ngày còn xài được bao nhiêu?" (LLM: "1 540 USD")
					+ "|xai duoc|con xai|duoc xai|chi duoc");
	private static final Pattern PER_DAY = CostMonitoringQuestion.word(
			"moi ngay|1 ngay|mot ngay|hang ngay|per day|a day|each day|daily");

	private static final Pattern ANOMALY = CostMonitoringQuestion.word(
			"bat thuong|dot bien|abnormal|unusual|anomaly|anomalies|spike|spikes"
					// 1440 ext-205 "Hôm qua có gì lạ không?" (LLM trả chung chung)
					+ "|co gi la|gi la khong|co la khong|la thuong");
	private static final Pattern TODAY = CostMonitoringQuestion.word(
			"hom nay|hom qua|moi nhat|gan nhat|today|yesterday|latest");
	private static final Pattern YESTERDAY = CostMonitoringQuestion.word("hom qua|yesterday");
	private static final Pattern TODAY_ONLY = CostMonitoringQuestion.word("hom nay|today");

	// 1 ngày cụ thể (audit 2026-11-10: "Chủ nhật vừa rồi…" chỉ tra PRESS T&SL và trả sai; "máy nào … hôm qua" lấy
	// số cả tháng; "Ngày 5 … chi bao nhiêu" thiếu thứ)
	private static final Pattern DAY_REF = CostMonitoringQuestion.word(
			"hom qua|hom kia|yesterday|chu nhat|sunday|saturday|thu [2-7]"
					+ "|ngay \\d{1,2}(?:/\\d{1,2})?|\\d{1,2}/\\d{1,2}");
	// Thứ trong tuần: khớp trên câu CÒN DẤU ("thứ tư" ≠ "thứ tự")
	private static final Pattern WEEKDAY_RAW = Pattern.compile(
			"(?<!\\p{L})thứ (hai|ba|tư|năm|sáu|bảy)(?!\\p{L})");
	// Nhiều ngày / xu hướng -> không phải 1 ngày
	private static final Pattern ACROSS_DAYS = CostMonitoringQuestion.word(
			"theo ngay|tung ngay|cac ngay|moi ngay|hang ngay|dot bien|xu huong|daily|by day|trend");
	private static final Pattern WEEK = CostMonitoringQuestion.word("tuan nay|tuan truoc|this week|last week");
	private static final Pattern LAST_WEEK = CostMonitoringQuestion.word("tuan truoc|last week");
	private static final Pattern SPEND = CostMonitoringQuestion.word(
			"chi|phat sinh|ton|het|bao nhieu|spend|spent|spending|cost|costs");
	private static final Pattern DAY_NUMBER = Pattern.compile(
			"(?<![\\p{L}\\p{N}])(?:ngay\\s+(\\d{1,2})(?:/(\\d{1,2}))?|(\\d{1,2})/(\\d{1,2}))(?![\\p{N}])");
	private static final Pattern WEEKDAY = Pattern.compile(
			"(?<![\\p{L}])(chu nhat|sunday|saturday|thu [2-7])(?![\\p{L}\\p{N}])");

	// So với tháng trước (chỉ tổng FC / Fluct / Actual; không hỏi vật tư / Category / nguyên nhân / bất thường)
	private static final Pattern CHANGE_UP = CostMonitoringQuestion.word(
			"tang|tang len|tang manh|increase|increased|rise|rising|rose|up|grow|grew");
	private static final Pattern CHANGE_DOWN = CostMonitoringQuestion.word(
			"giam|giam xuong|giam manh|decrease|decreased|fall|falling|fell|drop|dropped|down");
	private static final int ITEM_CHANGE_ONE = 5;
	private static final int ITEM_CHANGE_FEW = 3;

	private static final Pattern PREV_MONTH_REF = CostMonitoringQuestion.word(
			"thang truoc|cung ky|last month|previous month");
	private static final Pattern PREV_MONTH_SCOPE = CostMonitoringQuestion.word(
			"so voi|so sanh|hon|thi sao|the nao|nhu the nao|khac gi|compare|compared|vs|versus|than|how");
	private static final Pattern PREV_MONTH_EXCLUDE = CostMonitoringQuestion.word(
			"vat tu|ma vat tu|category|loai vat tu|item|items|material|may|machine|cost center"
					+ "|bat thuong|dot bien|unusual|abnormal|ngay|day|days|ratio|fluct bi|target bi");
	private static final Pattern PREV_MONTH_TODAY = CostMonitoringQuestion.word(
			"ngay hom nay|tinh den ngay hom nay|tinh den hom nay|den ngay hom nay|tinh den nay|den nay"
					+ "|up to today|as of today|to date|so far");

	// Xu hướng chi theo ngày trong tháng của 1 khung
	private static final Pattern TREND_WORD = CostMonitoringQuestion.word(
			"xu huong|dien bien|trend|tiến độ chi|tien do chi|pace");

	// Hỏi giá trị (Actual / FC / Fluct / PL) của 1 khung: "X tháng này bao nhiêu", "Fluct của X là bao nhiêu"
	private static final Pattern VALUE_ASK = CostMonitoringQuestion.word(
			"bao nhieu|la bao nhieu|bn|bnhieu|how much|what is the|hien tai|hien nay|dang la");
	private static final Pattern METRIC = CostMonitoringQuestion.word(
			"actual|act|fc|fc tgt|fluct|fluc|pl|pl tgt|target|tgt|forecast|chi phi|chi|spent|spending|cost");
	private static final Pattern TARGET_METRIC = CostMonitoringQuestion.word("fluct|fluc|fc|fc tgt|pl|pl tgt|target|tgt");
	private static final Pattern NON_TARGET = CostMonitoringQuestion.word(
			"actual|act|chi phi|chi|spent|spending|du bao|du kien|estimate|forecast|vuot|exceed");
	private static final Pattern END_OF_MONTH = CostMonitoringQuestion.word("cuoi thang|month-end|month end");
	// Từ được phép trong câu cụt hỏi target: target, khung, "của / tháng này", trợ từ cuối câu (đã bỏ dấu)
	private static final Pattern BARE_VALUE_TOKENS = Pattern.compile(
			"(?<![a-z0-9])(?:fluct|fluc|fc|fc tgt|pl|pl tgt|tgt|target|press|mold|guide|pr|mo|t\\s*&\\s*sl?|tsl|rm|ot"
					+ "|cua|of|thang nay|this month|ha|a|nhi|vay|ne|day|the)(?![a-z0-9])");
	private static final Pattern VALUE_EXCLUDE = CostMonitoringQuestion.word(
			"vuot|du bao|cuoi thang|cu chi|exceed|forecast to|month-end|month end|ngan sach|con lai|toi da"
					+ "|vat tu|may|cost center|category|item|machine|ratio|ngay|hom|day|daily|yesterday"
					+ "|tuan|week|thang truoc|cung ky|last month|doanh thu|revenue");

	// Ngân sách còn lại (không cần "mỗi ngày")
	private static final Pattern BUDGET_LEFT = CostMonitoringQuestion.word(
			"con bao nhieu tien|con lai bao nhieu|bao nhieu tien|con bao nhieu de chi|con du bao nhieu"
					+ "|budget left|remaining budget|how much is left|how much left");

	// Target mỗi ngày = target tháng / số ngày làm việc (test 2026-12-17: "how much is daily target" trả target cả tháng)
	static final String DAILY_TARGET = "daily_target";
	private static final Pattern TARGET_PER_DAY = CostMonitoringQuestion.word(
			"tren ngay|tren 1 ngay|tren mot ngay|theo ngay|moi ngay|1 ngay|mot ngay|hang ngay|per day|a day|each day|daily"
					+ "|target ngay|tgt ngay");
	// "target chi mỗi ngày" vẫn là hỏi target, không phải hỏi số chi
	private static final Pattern SPENDING_TARGET = CostMonitoringQuestion.word(
			"(?:target|tgt|muc tieu) chi(?: phi| tieu)?|(?:spending|spend|cost) (?:target|tgt)");
	private static final Pattern DAILY_TARGET_ASK = CostMonitoringQuestion.word(
			"bao nhieu|bn|bnhieu|may|how much|what is|what's|whats|show|cho biet|cho xem");
	private static final Pattern DAILY_TARGET_EXCLUDE = CostMonitoringQuestion.word(
			"la gi|cach tinh|cong thuc|ratio|con lai|toi da|duoc chi|remaining|max|maximum|allowed|giam|tang|reduce|cut"
					+ "|ngay nao|which day|which days|xu huong|trend|so voi|so sanh|compare");

	// "Xài theo TGT/day thì cuối tháng có vượt không" (test 2026-12-18: trả thẻ dự báo theo tốc độ hiện tại, sai câu hỏi).
	// TGT/ngày các ngày còn lại = (FC+Inven − Actual) / số ngày làm việc còn lại (như chart theo ngày của màn hình chi tiết)
	// -> chi đúng mức đó thì cuối tháng chạm đúng FC+Inven.
	static final String AT_DAILY_TARGET = "at_daily_target";
	private static final Pattern AT_DAILY_TARGET_PACE = CostMonitoringQuestion.word(
			"(?:theo|dung|bang|giu|at|by|follow|following|keep|keeping) (?:dung |muc |the )?(?:tgt|target|muc tieu)"
					+ "\\s*(?:/\\s*|\\s)(?:day|ngay|moi ngay|hang ngay|per day|a day|daily)"
					+ "|(?:theo|dung|bang|at|by|follow|following|keep|keeping) (?:the )?daily (?:tgt|target)");
	private static final Pattern MONTH_END_ASK = CostMonitoringQuestion.word(
			"vuot|over|exceed|exceeds|cuoi thang|het thang|month end|month-end|end of month|ra sao|the nao|bao nhieu|what happens");

	// Cuối tháng theo PL (dự báo chính) và theo tốc độ chi hiện tại, kèm chênh lệch
	// (test 2026-12-17: "difference of act month-end by PL and at current pace" trả 1 số dự báo)
	static final String FORECAST_BASES = "forecast_bases";
	private static final Pattern PL_BASE = CostMonitoringQuestion.word("pl|pl tgt|estimate|est");
	private static final Pattern RATE_BASE = CostMonitoringQuestion.word(
			"current pace|current rate|same pace|this pace|this rate|current speed|toc do hien tai|toc do chi hien tai|toc do nay"
					+ "|giu toc do|cu chi|pace hien tai|nhip hien tai");
	// "at current pace" là giả định để dự báo, không phải hỏi xu hướng chi
	private static final Pattern AT_PACE = CostMonitoringQuestion.word(
			"(?:at|by|with|keep|keeping|if) (?:the |this )?(?:current |same )?pace|same pace|this pace");

	private static final Pattern DAYS_LEFT = CostMonitoringQuestion.word(
			"con may ngay|con bao nhieu ngay|con lai may ngay|con lai bao nhieu ngay|may ngay nua|bao nhieu ngay nua"
					+ "|days left|days remaining|how many days");

	private static final Pattern GREETING_ONLY = Pattern.compile(
			"^(?:hello|hi|hey|xin chao|chao|chao ban|alo|good (?:morning|afternoon|evening))(?:\\s+(?:ban|em|bot|there))?[\\s!.?]*$");

	// Mã vật tư chung giữa các khung
	private static final Pattern COMMON = CostMonitoringQuestion.word(
			"o ca|ca hai|ca 2|chung|trung nhau|both|in common|common|shared");
	private static final int COMMON_TOP_N = 50;
	private static final int COMMON_MAX_LINES = 10;

	private final CostMonitoringSnapshotLoader loader;
	private final CostTopItemsRepository repository;
	private final CostWorkingDateRepository workingDateRepository;

	/**
	 * @return AnswerGuide có directAnswer (template) hoặc null (không khớp / thiếu dữ liệu -> luồng cũ)
	 */
	public AnswerGuide guide(String question, Map<String, String> params, String lang) {

		if (question == null || question.isBlank()) {
			return null;
		}

		String f = CostMonitoringIntentClassifier.fold(question);

		// Chào hỏi: không cần dữ liệu
		if (GREETING_ONLY.matcher(f).matches()) {
			Answer greeting = greeting(lang);
			return new AnswerGuide(null, false, GREETING, greeting.text(), greeting.suggestions(),
					"lookup=" + GREETING + "; template=yes");
		}

		String kind = perDayOrBasesKind(question, f);

		// So 2 ngày của 1 khung, kể cả câu "vì sao …" và "so sánh …"
		AnswerGuide twoDays = kind != null ? null : dayCompare(question, f, params != null ? params : Map.of(), lang);
		if (twoDays != null) {
			return twoDays;
		}

		// Vật tư / Category / máy / cost center tăng (giảm) so với tháng trước – kể cả câu "vì sao …"
		if (kind == null) {
			kind = itemChangeKind(question, f);
		}

		if (kind == null && TARGET_WORD.matcher(f).find() && TARGET_MOVE.matcher(f).find()
				&& !TARGET_EXCLUDE.matcher(f).find()) {
			kind = TARGET_CHANGE;
		}

		if (kind == null && WHY.matcher(f).find()) {
			return null;
		}

		// So với tháng trước (tổng FC / Fluct / Actual) của 1 khung: template; các câu "tháng trước" khác -> LLM
		if (kind == null) {
			kind = prevMonthKind(question, f);
		}

		// "So sánh vật tư X với Y" có chữ "so sánh" (EXCLUDED) nhưng có template riêng – trước 2026-12-16 bị chặn ở đây
		if (kind == null && EXCLUDED.matcher(f).find() && !ITEM_COMPARE.equals(kind(question, f))) {
			return null;
		}

		if (kind == null) {
			kind = kind(question, f);
		}

		if (kind == null) {
			return null;
		}

		// Khái niệm Estimate: không cần dữ liệu
		if (ESTIMATE_CONCEPT.equals(kind)) {
			Answer concept = estimateConcept(lang);
			return new AnswerGuide(null, false, kind, concept.text(), concept.suggestions(),
					"lookup=" + kind + "; template=yes");
		}

		Map<String, String> safeParams = params != null ? params : Map.of();
		CostMonitoringSnapshot snapshot = loader.load(safeParams);

		if (DATA_UPDATE.equals(kind)) {
			Answer update = dataUpdate(snapshot, lang);
			return new AnswerGuide(null, false, kind, update.text(), update.suggestions(),
					"lookup=" + kind + "; template=yes");
		}

		boolean otActual = otHasActual(snapshot);

		// Chỉ hỏi OT mà tháng chưa nạp Actual OT: không có số theo ngày / Estimate / ngày dự kiến vượt -> nói rõ
		if ((WHEN_EXCEED.equals(kind) || WHEN_EXCEED_FC.equals(kind) || WHEN_EXCEED_PL.equals(kind) || DAY_SPEND.equals(kind))
				&& !otActual && otOnly(question, safeParams)) {
			Answer ot = otNoData(lang);
			return new AnswerGuide(null, false, OT_NO_DATA, ot.text(), ot.suggestions(),
					"lookup=" + kind + "; cost=OT; template=yes");
		}

		// OT không có vật tư / dòng xuất kho: câu hỏi vật tư chỉ T&SL, RM
		List<CostMonitoringFocus> frames = frames(question, safeParams, otActual && !ITEM_KINDS.contains(kind));

		if (frames.isEmpty() || snapshot.d() < 1) {
			return null;
		}

		// 1 ngày cụ thể (hôm qua, Chủ nhật, ngày 5…): không xác định được / ngoài tháng đang xem -> LLM;
		// ngày trong tháng nhưng sau hôm nay -> trả lời "chưa tới"
		LocalDate day = null;
		if (singleDay(question, f)) {
			LocalDate future = futureDay(f, snapshot.month(), loader.today());
			if (future != null && (DAY_SPEND.equals(kind) || TOP_DETAIL.equals(kind) || TOP_ITEM.equals(kind))) {
				Answer futureAnswer = futureDayAnswer(snapshot, frames, future, lang);
				return new AnswerGuide(null, false, DAY_SPEND, futureAnswer.text(), futureAnswer.suggestions(),
						"lookup=" + kind + "; day=" + future + " (future); template=yes");
			}
			day = resolveDay(question, f, snapshot.month(), loader.today());
		}

		if (DAY_SPEND.equals(kind) && day == null) {
			return null;
		}
		if ((TOP_DETAIL.equals(kind) || TOP_ITEM.equals(kind)) && singleDay(question, f) && day == null) {
			return null;
		}

		boolean closed = snapshot.monthClosed();
		Dimension dimension = dimension(question, f);
		Answer answer = switch (kind) {
			case TOP_DETAIL -> topDetail(snapshot, frames, dimension, day, requestedTop(f), lang);
			case TOP_ITEM -> topItem(snapshot, frames, EXPENSIVE.matcher(f).find(), day, requestedTop(f), lang);
			case TOP_DAY -> topDay(snapshot, frames, lang);
			case DAY_SPEND -> daySpend(snapshot, frames, day, lang);
			case WEEK_SPEND -> weekSpend(snapshot, frames, LAST_WEEK.matcher(f).find(), lang);
			case TARGET_CHANGE -> targetChange(snapshot, frames, lang);
			case SPIKE_DAYS -> spikeDays(snapshot, frames, lang);
			case ALREADY_OVER -> closed ? null : alreadyOver(snapshot, frames, lang);
			case NO_PERSON -> new Answer(t(lang,
					"Dữ liệu chi phí **không ghi theo người** (chỉ có bộ phận, loại chi phí, vật tư, máy, cost center), "
							+ "nên không xác định được ai chi nhiều nhất.",
					"Cost data is **not recorded by person** (only by division, cost type, item, machine, cost center), "
							+ "so it cannot tell who spent the most."),
					List.of(t(lang, "Máy nào chi nhiều nhất?", "Which machine spends the most?"),
							t(lang, "Cost center nào chi nhiều nhất?", "Which cost center spends the most?")));
			case COMMON_ITEM -> frames.size() < 2 ? null : commonItems(snapshot, frames, lang);
			case ITEM_COMPARE -> frames.size() < 2 || frames.size() > 3 ? null : itemCompare(snapshot, frames, lang);
			case REMAINING_DAYS -> closed ? null : remainingDays(snapshot, lang);
			case REMAINING_BUDGET -> closed ? null : remainingBudget(snapshot, frames, lang);
			case ANOMALY_TODAY -> closed ? null : anomalyToday(snapshot, frames, YESTERDAY.matcher(f).find() && !TODAY_ONLY.matcher(f).find(), lang);
			case PREV_MONTH -> frames.size() == 1 && dayPairMatches(f, snapshot, frames.get(0))
					? withDayCompare(previousMonth(snapshot, frames.get(0), lang), snapshot, frames.get(0), f, lang) : null;
			case ITEM_CHANGE -> itemChange(snapshot, frames, dimension,
					CHANGE_DOWN.matcher(f).find() && !CHANGE_UP.matcher(f).find(), WHY.matcher(f).find(), lang);
			case TREND -> closed || frames.size() > 3 ? null
					: frames.size() == 1 ? trend(snapshot, frames.get(0), lang) : trendMany(snapshot, frames, lang);
			case FRAME_VALUE -> frameValue(snapshot, frames, lang);
			case DAILY_TARGET -> dailyTarget(snapshot, frames, lang);
			case AT_DAILY_TARGET -> closed ? null : atDailyTarget(snapshot, frames, lang);
			case FORECAST_BASES -> closed ? null : forecastBases(snapshot, frames, lang);
			case BP_COMPARE -> bpCompare(snapshot, frames, lang);
			case WHEN_EXCEED -> closed ? null : whenExceed(snapshot, frames, lang);
			case WHEN_EXCEED_FC -> closed ? null : whenExceedFc(snapshot, frames, false, lang);
			case WHEN_EXCEED_PL -> closed ? null : whenExceedFc(snapshot, frames, true, lang);
			case WEEK_COMPARE -> closed ? null : weekCompare(snapshot, frames, lang);
			default -> null;
		};

		if (answer == null || answer.text() == null || answer.text().isBlank()) {
			return null;
		}

		String match = "lookup=" + kind
				+ (TOP_DETAIL.equals(kind) ? "; dim=" + dimension.name().toLowerCase(Locale.ROOT) : "")
				+ (day != null ? "; day=" + day : "")
				+ "; frames="
				+ String.join(",", frames.stream().map(fr -> fr.div() + " " + fr.cost()).toList())
				+ "; template=yes";

		// toolsSufficient = false: tắt template thì LLM vẫn tự gọi tool (không có pre-fetch tương ứng)
		return new AnswerGuide(null, false, kind, answer.text(), answer.suggestions(), match);
	}

	// Target mỗi ngày / so 2 cách dự báo cuối tháng; null = không khớp. Xét trước mọi luồng khác: các từ "target", "pace",
	// "month-end" trong câu cũng khớp những template rộng hơn. Tháng trước -> luồng tháng khác lo.
	static String perDayOrBasesKind(String question, String f) {

		// "Chi theo TGT/ngày thì cuối tháng có vượt không": xét trước, câu có "vượt" bị các luật bên dưới loại
		if (AT_DAILY_TARGET_PACE.matcher(f).find() && MONTH_END_ASK.matcher(f).find()
				&& !WHY.matcher(f).find() && !PREV_MONTH_REF.matcher(f).find()) {
			return AT_DAILY_TARGET;
		}

		if (WHY.matcher(f).find() || PREV_MONTH_REF.matcher(f).find() || EXCEED_WORD.matcher(f).find()
				|| ITEM.matcher(f).find() || dimension(question, f) != null) {
			return null;
		}

		if (PL_BASE.matcher(f).find() && RATE_BASE.matcher(f).find()) {
			return FORECAST_BASES;
		}

		if (TARGET_METRIC.matcher(f.replace("muc tieu", "target")).find() && TARGET_PER_DAY.matcher(f).find()
				&& !NON_TARGET.matcher(SPENDING_TARGET.matcher(f).replaceAll("target")).find() && !DAILY_TARGET_EXCLUDE.matcher(f).find() && !BP_WORD.matcher(f).find()
				&& !singleDay(question, f)
				&& (DAILY_TARGET_ASK.matcher(f).find() || f.split(" ").length <= 6)) {
			return DAILY_TARGET;
		}

		return null;
	}

	// Loại câu hỏi tra cứu; null = không khớp
	static String kind(String question, String f) {

		if (PERSON.matcher(f).find()) {
			return NO_PERSON;
		}

		if (ESTIMATE_WORD.matcher(f).find() && CONCEPT_WORD.matcher(f).find()) {
			return ESTIMATE_CONCEPT;
		}

		// So với BP (không hỏi "khi nào", không hỏi khái niệm "BP là gì")
		if (BP_WORD.matcher(f).find() && BP_ASK.matcher(f).find() && !WHEN_WORD.matcher(f).find()
				&& !CostMonitoringQuestion.isConcept(CostMonitoringQuestion.normalize(question))) {
			return BP_COMPARE;
		}

		// Hỏi cập nhật Actual (không phải Fluct / Ratio / target – các số đó đổi theo Ratio, xem target_change)
		if (UPDATE_WORD.matcher(f).find() && UPDATE_ASK.matcher(f).find() && !EXCEED_WORD.matcher(f).find()
				&& !OTHER_TARGET.matcher(f).find() && !FLUCT_WORD.matcher(f).find()
				&& !CostMonitoringQuestion.word("ratio").matcher(f).find()) {
			return DATA_UPDATE;
		}

		// Chỉ khi có cả từ hỏi thời điểm và từ vượt (giống CostMonitoringIntentClassifier.WHEN + EXCEED);
		// hỏi mốc khác Fluct (FC / PL / BP) mà không nhắc Fluct -> LLM (ngày dự kiến chỉ tính theo Fluct)
		if (WHEN_WORD.matcher(f).find() && EXCEED_WORD.matcher(f).find()) {
			if (!OTHER_TARGET.matcher(f).find() || FLUCT_WORD.matcher(f).find()) {
				return WHEN_EXCEED;
			}
			// Chỉ hỏi FC (không PL / BP): ngày Estimate vượt FC; PL / BP -> LLM
			if (FC_WORD.matcher(f).find() && !CostMonitoringQuestion.word("pl|pl tgt|bp").matcher(f).find()) {
				return WHEN_EXCEED_FC;
			}
			// Chỉ hỏi PL (không FC / BP): ngày Estimate vượt PL tháng (test 2026-11-18 ext-174: LLM gán ngày vượt Fluct cho PL)
			if (CostMonitoringQuestion.word("pl|pl tgt").matcher(f).find() && !FC_WORD.matcher(f).find()
					&& !CostMonitoringQuestion.word("bp").matcher(f).find()) {
				return WHEN_EXCEED_PL;
			}
		}

		if (ALREADY.matcher(f).find() && !CostMonitoringQuestion.word("thang truoc|cung ky|last month").matcher(f).find()) {
			return ALREADY_OVER;
		}

		// Câu hỏi theo ngày chỉ được tra cứu khi hỏi đúng 1 ngày (hôm qua, Chủ nhật, ngày 5…)
		boolean dailyOk = !DailySeriesPrefetchRule.isDailyQuestion(question) || singleDay(question, f);
		Dimension dim = dimension(question, f);
		// "chi gì nhiều nhất", "mua gì mắc nhất": hỏi vật tư dù không có từ "vật tư"
		boolean item = (ITEM.matcher(f).find() || CostMonitoringItemAnswers.asksWhatThing(f)) && !NOT_ITEM.matcher(f).find();

		if (dim != null && ITEM_RANK.matcher(f).find() && !WHICH_DAY.matcher(f).find() && dailyOk) {
			return TOP_DETAIL;
		}

		if (item && COMMON.matcher(f).find()) {
			return COMMON_ITEM;
		}

		if (item && ITEM_COMPARE_WORD.matcher(f).find() && !ITEM_COMPARE_EXCLUDE.matcher(f).find() && dailyOk) {
			return ITEM_COMPARE;
		}

		if (item && ITEM_RANK.matcher(f).find() && dailyOk) {
			return TOP_ITEM;
		}

		if (DAYS_LEFT.matcher(f).find() && !PER_DAY.matcher(f).find()) {
			return REMAINING_DAYS;
		}

		// "ngày mấy / hôm mấy" bỏ dấu thành "ngay may" – "may" ở đây là "mấy", không phải "máy" (eval 2026-11-18 #71:
		// "press ngày mấy có ot cao nhất" bị NOT_ITEM chặn -> LLM trả 07/11 3.2 K$, đúng là 06/11 3.18 K$)
		String noDayAsk = DAY_ASK_MAY.matcher(f).replaceAll("$1");
		if (WHICH_DAY.matcher(f).find() && MOST.matcher(f).find() && !ITEM.matcher(noDayAsk).find()
				&& !NOT_ITEM.matcher(noDayAsk).find()) {
			return TOP_DAY;
		}

		if ((BUDGET.matcher(f).find() && PER_DAY.matcher(f).find()) || BUDGET_LEFT.matcher(f).find()
				|| (REDUCE.matcher(f).find() && dim == null && !item)) {
			return REMAINING_BUDGET;
		}

		if (ANOMALY.matcher(f).find() && TODAY.matcher(f).find()) {
			return ANOMALY_TODAY;
		}

		if (ANOMALY.matcher(f).find() && ANY_DAY.matcher(f).find() && dim == null && !ITEM.matcher(f).find()) {
			return SPIKE_DAYS;
		}

		if (LAST_WEEK.matcher(f).find() && WEEK_COMPARE_WORD.matcher(f).find() && dim == null && !ITEM.matcher(f).find()
				&& !ANOMALY.matcher(f).find()) {
			return WEEK_COMPARE;
		}

		if (WEEK.matcher(f).find() && SPEND.matcher(f).find() && dim == null && !ITEM.matcher(f).find()
				&& !MOST.matcher(f).find() && !ANOMALY.matcher(f).find()) {
			return WEEK_SPEND;
		}

		if (singleDay(question, f) && SPEND.matcher(f).find() && !ANOMALY.matcher(f).find() && dim == null
				&& !ITEM.matcher(f).find() && !MOST.matcher(f).find()) {
			return DAY_SPEND;
		}

		if (TREND_WORD.matcher(f).find() && !AT_PACE.matcher(f).find() && dim == null && !ITEM.matcher(f).find() && !ANOMALY.matcher(f).find()
				&& !CostMonitoringQuestion.word("ratio|fluct").matcher(f).find()) {
			return TREND;
		}

		// Chỉ hỏi target (Fluct / FC / PL) "cuối tháng là bao nhiêu": target là số cả tháng, không phải dự báo
		// (1303 ext-34: trả template dự báo thay vì giá trị Fluct)
		String fv = TARGET_METRIC.matcher(f).find() && !NON_TARGET.matcher(f).find()
				? END_OF_MONTH.matcher(f).replaceAll(" ") : f;

		// Câu cụt chỉ gồm target + khung (+ trợ từ): "Fluct PRESS T&SL hả?", "FC MOLD RM?" (test 2026-11-18 ext-65: LLM 29 s)
		if (TARGET_METRIC.matcher(f).find() && BARE_VALUE_TOKENS.matcher(f).replaceAll(" ")
				.replaceAll("[\\p{Punct}\\s]+", "").isEmpty()) {
			return FRAME_VALUE;
		}

		if (VALUE_ASK.matcher(f).find() && METRIC.matcher(f).find() && !VALUE_EXCLUDE.matcher(fv).find()
				&& dim == null && !ITEM.matcher(f).find() && !MOST.matcher(f).find()
				&& !CostMonitoringQuestion.isConcept(CostMonitoringQuestion.normalize(question))) {
			return FRAME_VALUE;
		}

		return null;
	}

	// "Vật tư / Category nào làm X tăng / giảm so với tháng trước / cùng kỳ" -> ITEM_CHANGE; khác -> null
	static String itemChangeKind(String question, String f) {

		boolean subject = ITEM.matcher(f).find() || dimension(question, f) != null;
		boolean change = CHANGE_UP.matcher(f).find() || CHANGE_DOWN.matcher(f).find();

		// "Vì sao vật tư X tăng so với tháng trước" cũng vào đây (test 2026-11-10 ext-45: LLM nói tổng MOLD RM
		// tăng trong khi thực tế giảm -5.86 K$); template nêu chiều tổng trước (kiểm tra tiền đề)
		return subject && change && PREV_MONTH_REF.matcher(f).find() ? ITEM_CHANGE : null;
	}

	// "17 tháng này vs 17 tháng trước", "ngày 17 tháng trước": mốc ngày N của 2 tháng = so cùng kỳ 01–N
	// (test 2026-11-18: bị hiểu thành "17 tháng gần đây")
	private static final Pattern DAY_PAIR = CostMonitoringQuestion.word("(?:ngay )?(\\d{1,2}) thang (?:nay|truoc)");

	// Mốc ngày N trong câu (DAY_PAIR) phải ≤ ngày có actual của khung và giống nhau ở 2 vế (ngày chưa có số -> LLM)
	private static boolean dayPairMatches(String f, CostMonitoringSnapshot snapshot, CostMonitoringFocus fr) {

		java.util.regex.Matcher m = DAY_PAIR.matcher(f);
		CostChartDto chart = snapshot.find(fr.div(), fr.cost());
		int actDay = chart == null ? 0 : snapshot.lastActualDay(chart);
		Integer seen = null;

		while (m.find()) {
			int n = Integer.parseInt(m.group(1));
			if (n < 1 || n > actDay || (seen != null && seen != n)) {
				return false;
			}
			seen = n;
		}
		return true;
	}

	/*
	 * Câu có mốc "ngày N tháng này / tháng trước": thêm trước khối cùng kỳ 1 dòng chi RIÊNG ngày N của 2 tháng
	 * (chi trong ngày = hiệu Act MTD, như get_daily_series). Tháng trước không có ngày N (vd 31) -> ghi rõ.
	 */
	private Answer withDayCompare(Answer base, CostMonitoringSnapshot snapshot, CostMonitoringFocus fr, String f, String lang) {

		java.util.regex.Matcher m = DAY_PAIR.matcher(f);
		if (base == null || !m.find()) {
			return base;
		}

		int n = Integer.parseInt(m.group(1));
		CostChartDto chart = snapshot.find(fr.div(), fr.cost());
		if (chart == null) {
			return base;
		}

		YearMonth prevMonth = snapshot.month().minusMonths(1);
		LocalDate curDay = snapshot.month().atDay(n);
		Double cur = dayAmount(dailies(snapshot, chart), curDay);

		String prevText;
		Double prev = null;
		if (n > prevMonth.lengthOfMonth()) {
			prevText = t(lang, "tháng " + prevMonth + " không có ngày " + n, prevMonth + " has no day " + n);
		} else {
			CostMonitoringSnapshot previous = loader.load(prevMonth.toString(), null);
			CostChartDto prevChart = previous.find(fr.div(), fr.cost());
			prev = prevChart == null ? null : dayAmount(dailies(previous, prevChart), prevMonth.atDay(n));
			prevText = (prev == null ? t(lang, "chưa có số", "no data") : "**" + k1(prev) + "**")
					+ " (" + dayLabel(prevMonth.atDay(n), lang) + ")";
		}

		String line = t(lang, "**Chi riêng ngày " + n + "** – " + fr.div() + " " + fr.cost() + ": ",
				"**Spending on day " + n + "** – " + fr.div() + " " + fr.cost() + ": ")
				+ (cur == null ? t(lang, "chưa có số", "no data") : "**" + k1(cur) + "**") + " (" + dayLabel(curDay, lang) + ")"
				+ t(lang, " so với ", " vs ") + prevText
				+ (cur != null && prev != null ? " → " + CmText.signedK(CmText.subR1(cur, prev)) : "")
				+ t(lang, ".\n\nLũy kế cùng kỳ (từ đầu tháng):\n", ".\n\nCumulative same period (month to date):\n");

		return new Answer(line + base.text(), base.suggestions());
	}

	// Chi trong 1 ngày từ danh sách dailies; ngày không có điểm Actual -> null
	private static Double dayAmount(List<Daily> days, LocalDate date) {
		for (Daily d : days) {
			if (date.equals(d.date())) {
				return d.amount();
			}
		}
		return null;
	}

	// "So với tháng trước X thế nào", "X tháng này chi nhiều hơn cùng kỳ không" (1 khung, chỉ tổng) -> PREV_MONTH; khác -> null
	static String prevMonthKind(String question, String f) {

		// "ngày hôm nay / tính đến nay" = lũy kế tháng (cùng kỳ), không phải hỏi 1 ngày: bỏ trước khi xét "ngay" trong
		// PREV_MONTH_EXCLUDE (audit 2026-11-17 "so sánh ngày hôm nay vs tháng trước của press về ot": qua LLM 16 s)
		String scoped = DAY_PAIR.matcher(PREV_MONTH_TODAY.matcher(f).replaceAll(" ")).replaceAll(" ");

		if (!PREV_MONTH_REF.matcher(f).find() || !PREV_MONTH_SCOPE.matcher(f).find()
				|| PREV_MONTH_EXCLUDE.matcher(scoped).find() || WHY.matcher(f).find()) {
			return null;
		}

		return PREV_MONTH;
	}

	// Ngày được hỏi nằm trong tháng đang xem nhưng SAU hôm nay (chưa tới); khác -> null
	static LocalDate futureDay(String f, YearMonth month, LocalDate today) {

		java.util.regex.Matcher n = DAY_NUMBER.matcher(f);

		if (!n.find()) {
			return null;
		}

		String dd = n.group(1) != null ? n.group(1) : n.group(3);
		String mm = n.group(1) != null ? n.group(2) : n.group(4);
		int d = Integer.parseInt(dd);

		if (mm != null && Integer.parseInt(mm) != month.getMonthValue()) {
			return null;
		}
		if (d < 1 || d > month.lengthOfMonth()) {
			return null;
		}

		LocalDate day = month.atDay(d);

		return day.isAfter(today) ? day : null;
	}

	/*
	 * Ngày chưa tới: chưa có Actual; kèm Estimate (MTD) của SP tại ngày đó cho từng khung được hỏi
	 *   (Actual cộng dồn dự kiến đến hết ngày đó, so với Fluct của chính ngày đó, số làm tròn 1 chữ số).
	 * Khung không có Estimate (vd OT) thì bỏ qua; không khung nào có -> chỉ câu "chưa tới".
	 */
	private static Answer futureDayAnswer(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> frames,
										  LocalDate day, String lang) {

		StringBuilder sb = new StringBuilder(t(lang,
				"Ngày **" + dayLabel(day, lang) + "** chưa tới nên chưa có Actual.",
				"**" + dayLabel(day, lang) + "** has not come yet, so there is no Actual."));

		List<String> lines = new ArrayList<>();

		for (CostMonitoringFocus frame : frames) {

			CostChartDto chart = snapshot.find(frame.div(), frame.cost());
			Double est = chart != null ? CostMonitoringSnapshot.estimateAt(chart, day) : null;

			if (est == null) {
				continue;
			}

			Double fluctDay = CostMonitoringSnapshot.fluctAt(chart, day);
			String base = CmText.forecastBase(chart.plTgt() != null ? "PL" : "FC", lang);
			String line = "- " + CostMonitoringSnapshot.divName(frame.div()) + " " + frame.cost() + ": "
					+ t(lang, "dự kiến cộng dồn khoảng **", "expected cumulative about **") + k1(est) + "**"
					+ " (" + base + ")";

			if (fluctDay != null) {
				// Vượt / không: số gốc (exceeds, giống FE); số chênh hiển thị từ số làm tròn 1 chữ số
				line += t(lang, "; FC+Inven ngày đó ", "; FC+Inven that day ") + k1(fluctDay)
						+ (CostMonitoringAssessment.exceeds(est, fluctDay)
						? t(lang, " → vượt FC+Inven ", " → over FC+Inven ") + CmText.signedK(CmText.subR1(est, fluctDay))
						: t(lang, " → trong FC+Inven, còn dư ", " → within FC+Inven, ") + k1(CmText.subR1(fluctDay, est))
						+ t(lang, "", " left"));
			}

			lines.add(line);
		}

		if (!lines.isEmpty()) {
			sb.append(t(lang, " Theo đường Estimate:", " By the Estimate line:")).append('\n')
					.append(String.join("\n", lines));
		}

		return new Answer(sb.toString(),
				List.of(t(lang, "Hôm qua có gì bất thường không?", "Anything unusual yesterday?"),
						t(lang, "Tháng này có khung nào dự báo vượt FC+Inven?", "Which frames are forecast to exceed FC+Inven?")));
	}

	/*
	 * "Khi nào X vượt Fluct": theo đường Estimate (CostMonitoringSnapshot.estimateCrossDay, quy tắc vượt exceeds).
	 * Nhóm (thứ tự hiển thị): 0 đã vượt thực tế | 1 dự kiến vượt (ngày sớm trước) | 2 không vượt trong tháng |
	 *   3 chưa có Actual / Estimate. Mỗi khung kèm dự báo cuối tháng chính (CmText.estimateBrief).
	 */
	private static Answer whenExceed(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> frames, String lang) {

		record Row(int group, LocalDate cross, String name, String text) {
		}

		List<Row> rows = new ArrayList<>();

		for (CostMonitoringFocus fr : frames) {

			CostChartDto chart = snapshot.find(fr.div(), fr.cost());
			if (chart == null) {
				continue;
			}

			CostMonitoringAssessment a = CostMonitoringAssessment.of(snapshot, chart);
			String name = CostMonitoringSnapshot.divName(fr.div()) + " " + fr.cost();

			if (a.act() == null || a.fluct() == null) {
				rows.add(new Row(3, null, name, t(lang, "chưa có Actual nên chưa có Estimate", "no Actual yet, so no Estimate")));
				continue;
			}

			if (a.alreadyOver()) {
				rows.add(new Row(0, null, name, t(lang, "**đã vượt FC+Inven thực tế**: Actual ", "**already above FC+Inven**: Actual ")
						+ k1(a.act()) + t(lang, ", vượt FC+Inven ", ", over FC+Inven ") + CmText.signedK(CmText.subR1(a.act(), a.fluct()))));
				continue;
			}

			LocalDate cross = CostMonitoringSnapshot.estimateCrossDay(chart);

			if (cross != null) {
				rows.add(new Row(1, cross, name, t(lang, "dự kiến vượt FC+Inven từ **", "expected to exceed FC+Inven from **")
						+ dayLabel(cross, lang) + "**" + CmText.staleCrossNote(chart, cross, lang) + "; " + CmText.estimateBrief(a, lang)));
			} else if (chart.estMonthEnd() != null) {
				rows.add(new Row(2, null, name, t(lang, "dự kiến **không vượt** FC+Inven trong tháng; ",
						"expected **not to exceed** FC+Inven this month; ") + CmText.estimateBrief(a, lang)));
			} else {
				rows.add(new Row(3, null, name, t(lang, "chưa có Estimate", "no Estimate yet")));
			}
		}

		if (rows.isEmpty()) {
			return null;
		}

		rows.sort(Comparator.comparingInt(Row::group)
				.thenComparing(Row::cross, Comparator.nullsLast(Comparator.naturalOrder())));

		StringBuilder sb = new StringBuilder();

		if (rows.size() == 1) {
			Row r = rows.get(0);
			sb.append("**").append(r.name()).append("** ").append(r.text()).append('\n');
		} else {
			long expected = rows.stream().filter(r -> r.group() == 1).count();
			List<String> over = rows.stream().filter(r -> r.group() == 0).map(Row::name).toList();
			long total = expected + over.size();
			// Mẫu số: khung có Estimate (nhóm 3 không tính), như các câu đếm khác
			long withEstimate = rows.stream().filter(r -> r.group() != 3).count();
			sb.append(t(lang, "Theo đường Estimate, **" + total + "/" + withEstimate + "** khung dự kiến vượt FC+Inven trong tháng",
							"By the Estimate line, **" + total + "/" + withEstimate + "** frame(s) are expected to exceed FC+Inven this month"))
					.append(CmText.alreadyPart(over, lang))
					.append(":\n");
			for (Row r : rows) {
				sb.append("- **").append(r.name()).append("**: ").append(r.text()).append('\n');
			}
		}

		sb.append('\n').append(t(lang,
				"_Ngày dự kiến vượt = ngày đầu tiên Estimate (MTD) vượt FC+Inven của chính ngày đó (Estimate theo PL; chưa có PL thì theo FC). ",
				"_Expected day = first day the Estimate (MTD) exceeds that day's FC+Inven (Estimate based on PL; FC when no PL). "))
				.append(footer(snapshot, lang).substring(1));

		Row first = rows.get(0);
		List<String> suggestions = first.group() <= 1
				? List.of(t(lang, "Vì sao " + first.name() + " dự báo vượt?", "Why is " + first.name() + " forecast to exceed?"),
				t(lang, "Ngân sách còn lại mỗi ngày của " + first.name(), "Remaining daily budget of " + first.name()))
				: List.of(t(lang, "Tháng này có khung nào dự báo vượt FC+Inven?", "Which frames are forecast to exceed FC+Inven?"));

		return new Answer(sb.toString().trim(), suggestions);
	}

	// "Khi nào dữ liệu cập nhật": chỉ nêu ngày có Actual mới nhất (T&SL / RM) từ snapshot, không đoán giờ cập nhật
	private static Answer dataUpdate(CostMonitoringSnapshot snapshot, String lang) {

		int tsl = 0;
		int rm = 0;
		int ot = 0;

		for (CostChartDto chart : snapshot.response().charts()) {
			int day = snapshot.lastActualDay(chart);
			if ("T&SL".equals(chart.chart())) {
				tsl = Math.max(tsl, day);
			} else if ("RM".equals(chart.chart())) {
				rm = Math.max(rm, day);
			} else if ("OT".equals(chart.chart())) {
				ot = Math.max(ot, day);
			}
		}

		CostMonitoringDataGap gap = CostMonitoringDataGap.of(snapshot);
		String partial = t(lang, " – ngày này có thể chưa đủ số", " – this day may be incomplete");
		String none = t(lang, "chưa có", "none yet");
		StringBuilder sb = new StringBuilder(t(lang,
				"Số liệu Actual cập nhật theo ngày. Tháng " + snapshot.month() + " hiện có:",
				"Actual data is updated daily. Month " + snapshot.month() + " currently has:")).append('\n');
		sb.append(t(lang, "- T&SL: Actual đến **", "- T&SL: Actual up to **"))
				.append(tsl > 0 ? dayLabel(snapshot.month().atDay(tsl), lang) : none).append("**")
				.append(gap != null && gap.tsl() != null ? partial : "").append('\n');
		sb.append(t(lang, "- RM: Actual đến **", "- RM: Actual up to **"))
				.append(rm > 0 ? dayLabel(snapshot.month().atDay(rm), lang) : none).append("**")
				.append(t(lang, " (RM ghi nhận chậm hơn T&SL khoảng 1 ngày)", " (RM is recorded about 1 day later than T&SL)"))
				.append(gap != null && gap.rm() != null ? partial : "")
				.append('\n');
		if (ot > 0) {
			sb.append(t(lang, "- OT: Actual đến **", "- OT: Actual up to **"))
					.append(dayLabel(snapshot.month().atDay(ot), lang)).append("**")
					.append(t(lang, " (nạp từ file Daily Cost monitoring, có thể trễ hơn T&SL)",
							" (loaded from the Daily Cost monitoring file, may lag T&SL)"))
					.append("\n\n");
		} else {
			sb.append(t(lang, "- OT: chưa có Actual (chưa nạp số OT, chỉ có FC / FC+Inven)",
					"- OT: no Actual (OT figures not loaded yet, FC / FC+Inven only)")).append("\n\n");
		}
		sb.append(t(lang, "_Màn hình không có thông tin giờ cập nhật cụ thể._", "_The screen has no exact update time._"));

		return new Answer(sb.toString(),
				List.of(t(lang, "Hôm qua có gì bất thường không?", "Anything unusual yesterday?"),
						t(lang, "Tháng này có khung nào dự báo vượt FC+Inven?", "Which frames are forecast to exceed FC+Inven?")));
	}

	// "Estimate là gì": định nghĩa cố định (khớp sp_CostMonitoringChart Est_MTD)
	private static Answer estimateConcept(String lang) {
		return new Answer(t(lang,
				"**Estimate (MTD)** (đường nét đứt trên chart) là chi phí cộng dồn **dự kiến** đến từng ngày:\n"
						+ "- Bắt đầu từ Actual của ngày có số mới nhất (tại ngày đó Estimate = Actual).\n"
						+ "- Các ngày sau cộng thêm PL Simu phân bổ theo ngày làm việc của nhà máy (ngày nghỉ không cộng); "
						+ "chưa có PL thì dùng FC (ghi \"theo FC\").\n"
						+ "- Estimate ngày cuối tháng là dự báo cuối tháng chính, so với FC+Inven để biết dự báo vượt / trong FC+Inven.\n"
						+ "- Khung chưa có Actual (vd OT tháng chưa nạp số) thì không có Estimate.",
				"**Estimate (MTD)** (dashed line on the chart) is the **expected** cumulative cost up to each day:\n"
						+ "- It starts from the Actual of the latest day with data (on that day Estimate = Actual).\n"
						+ "- Later days add PL Simu spread over factory working days (holidays add nothing); "
						+ "without PL it uses FC (\"based on FC\").\n"
						+ "- The month-end Estimate is the main month-end forecast, compared with FC+Inven to tell over / within.\n"
						+ "- Frames without Actual (e.g. OT before its figures are loaded) have no Estimate."),
				List.of(t(lang, "Khi nào có khung vượt FC+Inven?", "When will any frame exceed FC+Inven?"),
						t(lang, "FC+Inven là gì?", "What is FC+Inven?")));
	}

	// Tháng đang xem có Actual OT ở ít nhất 1 bộ phận (đã nạp file Daily Cost monitoring)
	static boolean otHasActual(CostMonitoringSnapshot snapshot) {
		return snapshot.response() != null && snapshot.response().charts() != null
				&& snapshot.response().charts().stream()
				.anyMatch(c -> "OT".equals(c.chart()) && c.actMtdLatest() != null);
	}

	// OT tháng này chưa nạp: chỉ có FC / Fluct
	private static Answer otNoData(String lang) {
		return new Answer(t(lang,
				"Khung **OT** tháng này chưa có Actual (chưa nạp số OT, chỉ có FC / FC+Inven), nên chưa có số chi theo ngày, "
						+ "đường Estimate hay ngày dự kiến vượt.",
				"**OT** frames have no Actual this month (OT figures not loaded yet, FC / FC+Inven only), so there is no daily "
						+ "spending, Estimate line or expected day to exceed yet."),
				List.of(t(lang, "Tháng này có khung nào dự báo vượt FC+Inven?", "Which frames are forecast to exceed FC+Inven?")));
	}

	// Câu hỏi chỉ về OT (câu hỏi / ô drawer)
	private static boolean otOnly(String question, Map<String, String> params) {

		CostMonitoringFocus one = CostMonitoringQuestion.frame(question, params);

		if (one != null) {
			return "OT".equals(one.cost());
		}

		return List.of("OT").equals(CostMonitoringQuestion.costs(CostMonitoringQuestion.normalize(question)));
	}

	// Số dòng người dùng yêu cầu ("top 10", "3 máy"); không nêu -> 0 (mặc định)
	static int requestedTop(String f) {
		java.util.regex.Matcher m = TOP_N.matcher(f);
		if (!m.find()) {
			return 0;
		}
		int n = Integer.parseInt(m.group(1) != null ? m.group(1) : m.group(2));
		return n < 1 ? 0 : Math.min(n, MAX_TOP);
	}

	// Hỏi đúng 1 ngày: có mốc ngày, không hỏi "ngày nào", không hỏi nhiều ngày / xu hướng
	static boolean singleDay(String question, String f) {
		boolean ref = DAY_REF.matcher(f).find()
				|| WEEKDAY_RAW.matcher(CostMonitoringQuestion.normalize(question)).find();
		return ref && !WHICH_DAY.matcher(f).find() && !ACROSS_DAYS.matcher(f).find();
	}

	/*
	 * Ngày được hỏi (trong tháng đang xem, không sau hôm nay); không xác định được -> null
	 *   hôm qua / yesterday = today − 1; hôm kia = today − 2
	 *   Chủ nhật / thứ X (vừa rồi) = ngày gần nhất TRƯỚC hôm nay có thứ đó
	 *   ngày N / N/M = ngày N của tháng đang xem (M phải trùng tháng)
	 */
	static LocalDate resolveDay(String question, String f, YearMonth month, LocalDate today) {

		LocalDate day = null;
		java.util.regex.Matcher raw = WEEKDAY_RAW.matcher(CostMonitoringQuestion.normalize(question));

		if (CostMonitoringQuestion.word("hom kia").matcher(f).find()) {
			day = today.minusDays(2);
		} else if (CostMonitoringQuestion.word("hom qua|yesterday").matcher(f).find()) {
			day = today.minusDays(1);
		} else {
			java.util.regex.Matcher w = WEEKDAY.matcher(f);
			java.util.regex.Matcher n = DAY_NUMBER.matcher(f);
			if (n.find()) {
				String dd = n.group(1) != null ? n.group(1) : n.group(3);
				String mm = n.group(1) != null ? n.group(2) : n.group(4);
				int d = Integer.parseInt(dd);
				if (mm != null && Integer.parseInt(mm) != month.getMonthValue()) {
					return null;
				}
				if (d < 1 || d > month.lengthOfMonth()) {
					return null;
				}
				day = month.atDay(d);
			} else {
				// "chu nhat" / "thu 3" (đã bỏ dấu) hoặc "thứ ba" (còn dấu, bỏ dấu để tra bảng)
				String text = w.find() ? w.group(1)
						: raw.find() ? CostMonitoringIntentClassifier.fold("thứ " + raw.group(1)) : null;
				java.time.DayOfWeek dow = text == null ? null : weekdayOf(text);
				if (dow != null) {
					day = today.minusDays(1).with(java.time.temporal.TemporalAdjusters.previousOrSame(dow));
				}
			}
		}

		if (day == null || !YearMonth.from(day).equals(month) || day.isAfter(today)) {
			return null;
		}

		return day;
	}

	private static java.time.DayOfWeek weekdayOf(String text) {
		return switch (text) {
			case "chu nhat", "sunday" -> java.time.DayOfWeek.SUNDAY;
			case "saturday", "thu bay", "thu 7" -> java.time.DayOfWeek.SATURDAY;
			case "thu hai", "thu 2" -> java.time.DayOfWeek.MONDAY;
			case "thu ba", "thu 3" -> java.time.DayOfWeek.TUESDAY;
			case "thu tu", "thu 4" -> java.time.DayOfWeek.WEDNESDAY;
			case "thu nam", "thu 5" -> java.time.DayOfWeek.THURSDAY;
			case "thu sau", "thu 6" -> java.time.DayOfWeek.FRIDAY;
			default -> null;
		};
	}

	// Máy / cost center / Category được hỏi; null = không hỏi (Category ưu tiên vì "loại vật tư" chứa "vật tư")
	static Dimension dimension(String question, String f) {

		if (CATEGORY.matcher(f).find()) {
			return Dimension.CATEGORY;
		}

		if (COST_CENTER.matcher(f).find()) {
			return Dimension.COST_CENTER;
		}

		String raw = question == null ? "" : java.text.Normalizer
				.normalize(question, java.text.Normalizer.Form.NFC).toLowerCase(Locale.ROOT);

		if (MACHINE_VI.matcher(raw).find() || MACHINE_EN.matcher(f).find() || MACHINE_FOLDED.matcher(f).find()) {
			return Dimension.MACHINE;
		}

		return null;
	}

	// Đúng 1 khung (câu hỏi + drawer) -> [khung]; không -> bộ phận nêu trong câu (hoặc ô drawer, hoặc cả 3)
	// × loại chi phí nêu trong câu (hoặc T&SL, RM). OT bỏ (dùng cho câu hỏi vật tư / dòng xuất kho: OT không có).
	static List<CostMonitoringFocus> frames(String question, Map<String, String> params) {
		return frames(question, params, false);
	}

	// withOt = true: câu hỏi về số chi / dự báo (không về vật tư) và tháng đã có Actual OT -> OT như T&SL / RM
	static List<CostMonitoringFocus> frames(String question, Map<String, String> params, boolean withOt) {

		List<String> allowed = withOt ? CostMonitoringSnapshot.COSTS : COSTS;

		CostMonitoringFocus one = CostMonitoringQuestion.frame(question, params);

		if (one != null) {
			return allowed.contains(one.cost()) ? List.of(one) : List.of();
		}

		String q = CostMonitoringQuestion.normalize(question);

		List<String> divs = CostMonitoringQuestion.divs(q);
		if (divs.isEmpty()) {
			divs = CostMonitoringSnapshot.DIVS;
		}

		List<String> costs = CostMonitoringQuestion.costs(q).stream().filter(allowed::contains).toList();
		if (costs.isEmpty()) {
			costs = CostMonitoringQuestion.costs(q).isEmpty() ? allowed : List.of();
		}

		List<CostMonitoringFocus> frames = new ArrayList<>();

		for (String cost : costs) {
			for (String div : divs) {
				frames.add(new CostMonitoringFocus(div, cost));
			}
		}

		return frames;
	}

	record Answer(String text, List<String> suggestions) {
	}


	// =========================================================
	// VẬT TƯ / CATEGORY TĂNG (GIẢM) SO VỚI CÙNG KỲ THÁNG TRƯỚC
	//
	// Kỳ: ngày 1 -> ngày actual mới nhất của CHÍNH khung (RM trễ 1 ngày), so với cùng số ngày tháng trước
	// (giống explain_variance). Chênh = số tháng này − cùng kỳ trên số đã làm tròn 2 chữ số. Chỉ chi phí trực tiếp.
	// =========================================================

	record Change(String label, double current, double previous) {
		double diff() {
			return CmText.r2(current - previous);
		}
	}

	private static final int ALL_ROWS = 5000;

	private Answer itemChange(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> allFrames, Dimension dim,
							  boolean down, boolean why, String lang) {

		// Máy chỉ có ở T&SL
		List<CostMonitoringFocus> frames = dim == Dimension.MACHINE
				? allFrames.stream().filter(fr -> "T&SL".equals(fr.cost())).toList()
				: allFrames;
		if (frames.isEmpty()) {
			return new Answer(t(lang,
					"RM không ghi nhận chi phí theo máy (cột Machine trống); chỉ T&SL có số liệu theo máy.",
					"RM has no machine data (Machine column is blank); only T&SL is tracked by machine."), List.of());
		}

		int limit = frames.size() == 1 ? ITEM_CHANGE_ONE : ITEM_CHANGE_FEW;
		YearMonth month = snapshot.month();
		YearMonth prevMonth = month.minusMonths(1);

		record ChangeBlock(CostMonitoringFocus frame, int day, List<Change> changes, Double curTotal, Double prevTotal) {
		}

		List<ChangeBlock> blocks = perFrame(frames, fr -> {
			CostChartDto chart = snapshot.find(fr.div(), fr.cost());
			if (chart == null) {
				return null;
			}
			int last = snapshot.lastActualDay(chart);
			int day = last > 0 ? last : snapshot.d();
			if (day < 1) {
				return null;
			}
			LocalDate curFrom = month.atDay(1);
			LocalDate curTo = month.atDay(day);
			LocalDate prevFrom = prevMonth.atDay(1);
			LocalDate prevTo = prevMonth.atDay(Math.min(day, prevMonth.lengthOfMonth()));
			List<String> centers = CostMonitoringSnapshot.DIV_COST_CENTERS.get(fr.div());

			Map<String, Double> cur = amounts(dim, fr.cost(), curFrom, curTo, centers, lang);
			Map<String, Double> prev = amounts(dim, fr.cost(), prevFrom, prevTo, centers, lang);

			Set<String> labels = new LinkedHashSet<>(cur.keySet());
			labels.addAll(prev.keySet());

			List<Change> changes = labels.stream()
					.map(l -> new Change(CmText.clean(l), CmText.r2(cur.getOrDefault(l, 0.0)), CmText.r2(prev.getOrDefault(l, 0.0))))
					.filter(c -> down ? c.diff() < 0 : c.diff() > 0)
					.sorted(down ? Comparator.comparingDouble(Change::diff)
							: Comparator.comparingDouble(Change::diff).reversed())
					.limit(limit)
					.toList();

			double curTotal = cur.values().stream().mapToDouble(Double::doubleValue).sum();
			double prevTotal = prev.values().stream().mapToDouble(Double::doubleValue).sum();
			return new ChangeBlock(fr, day, changes, curTotal, prevTotal);
		}).stream().filter(java.util.Objects::nonNull).toList();

		if (blocks.isEmpty()) {
			return null;
		}

		String what = dim == null ? t(lang, "Vật tư", "Items") : switch (dim) {
			case CATEGORY -> "Category";
			case MACHINE -> t(lang, "Máy", "Machines");
			case COST_CENTER -> "Cost center";
		};
		String verb = down ? t(lang, " giảm nhiều nhất", " falling most") : t(lang, " tăng nhiều nhất", " rising most");

		StringBuilder sb = new StringBuilder();

		for (ChangeBlock b : blocks) {
			String name = b.frame().div() + " " + b.frame().cost();
			int prevDay = Math.min(b.day(), prevMonth.lengthOfMonth());

			// "Vì sao … tăng / giảm": nêu chiều thực tế của tổng trước (tiền đề có thể sai)
			if (why) {
				double total = CmText.r2(CmText.r2(b.curTotal()) - CmText.r2(b.prevTotal()));
				boolean totalUp = total > 0;
				String sum = k2(b.curTotal()) + t(lang, " so với ", " vs ") + k2(b.prevTotal()) + ", "
						+ (total > 0 ? "+" : "") + String.format(Locale.ROOT, "%.2f K$", total);
				if (totalUp == !down) {
					double explained = b.changes().stream().mapToDouble(Change::diff).sum();
					sb.append("**").append(name).append("** ")
							.append(down ? t(lang, "giảm", "decreased") : t(lang, "tăng", "increased"))
							.append(t(lang, " so với cùng kỳ tháng trước (tổng chi trực tiếp ", " vs the same period last month (total direct cost "))
							.append(sum).append(")");
					if (total != 0) {
						sb.append(t(lang, "; các mục dưới đây chiếm ", "; the items below account for "))
								.append(CmText.pct0(Math.abs(explained / total) * 100))
								.append(t(lang, " mức thay đổi", " of the change"));
					}
					sb.append(".\n");
				} else {
					sb.append("**").append(name).append("** ").append(t(lang, "thực tế **", "actually **"))
							.append(totalUp ? t(lang, "tăng", "increased") : t(lang, "giảm", "decreased"))
							.append(t(lang, "** so với cùng kỳ tháng trước (tổng chi trực tiếp ", "** vs the same period last month (total direct cost "))
							.append(sum).append(")")
							.append(down ? t(lang, "; tuy vậy một số mục giảm:", "; still, some items decreased:")
									: t(lang, "; tuy vậy một số mục tăng (bị bù bởi mục giảm):", "; still, some items increased (offset by decreases):"))
							.append('\n');
				}
			}
			sb.append(why ? "" : "**" + name + "** – ").append(what).append(verb)
					.append(t(lang, " so với cùng kỳ tháng trước (", " vs the same period last month ("))
					.append(ddmm(month.atDay(1))).append("–").append(ddmm(month.atDay(b.day())))
					.append(t(lang, " so với ", " vs ")).append(ddmm(prevMonth.atDay(1))).append("–")
					.append(ddmm(prevMonth.atDay(prevDay))).append("):\n");

			if (b.changes().isEmpty()) {
				sb.append(t(lang, down ? "- Không có mục nào giảm.\n" : "- Không có mục nào tăng.\n",
						down ? "- Nothing decreased.\n" : "- Nothing increased.\n"));
			}

			int i = 0;
			for (Change c : b.changes()) {
				sb.append(++i).append(". **").append(c.label()).append("**: ")
						.append(k2(c.current())).append(t(lang, " (cùng kỳ ", " (same period "))
						.append(k2(c.previous())).append(") → **")
						.append(c.diff() > 0 ? "+" : "").append(String.format(Locale.ROOT, "%.2f K$", c.diff())).append("**");
				if (c.previous() == 0) {
					sb.append(t(lang, " (tháng trước cùng kỳ không có)", " (none in the same period last month)"));
				}
				sb.append('\n');
			}

			// Câu "vì sao": tổng đã nêu ở câu đầu -> không lặp
			if (!why) {
				double totalDiff = CmText.r2(b.curTotal()) - CmText.r2(b.prevTotal());
				sb.append(t(lang, "Tổng chi trực tiếp: ", "Total direct cost: ")).append(k2(b.curTotal()))
						.append(t(lang, " so với ", " vs ")).append(k2(b.prevTotal())).append(" → ")
						.append(totalDiff > 0 ? "+" : "").append(String.format(Locale.ROOT, "%.2f K$", totalDiff))
						.append('\n');
			}
			sb.append('\n');
		}

		sb.append('_').append(t(lang,
				"Chênh = tháng này − cùng kỳ tháng trước (K$). Chỉ chi phí trực tiếp, chưa gồm phân bổ F2/HT2/HT-G.",
				"Change = this month − same period last month (K$). Direct cost only, excludes F2/HT2/HT-G allocation.")).append('_');

		String name = blocks.get(0).frame().div() + " " + blocks.get(0).frame().cost();
		return new Answer(sb.toString().trim(), List.of(
				t(lang, "So với tháng trước " + name + " thế nào?", "How does " + name + " compare with last month?"),
				t(lang, "Vì sao " + name + " dự báo vượt?", "Why is " + name + " forecast to exceed?")));
	}

	// Nhãn -> K$ theo chiều được hỏi (null = vật tư) trong [from, to]
	private Map<String, Double> amounts(Dimension dim, String cost, LocalDate from, LocalDate to, List<String> centers,
										String lang) {
		if (dim == null) {
			return byItem(repository.sumByItem(cost, from, to, centers), lang);
		}
		Map<String, Double> map = new java.util.LinkedHashMap<>();
		switch (dim) {
			case CATEGORY -> map.putAll(repository.sumByCategory(cost, from, to, centers));
			case MACHINE -> repository.findTopMachines(cost, from, to, centers, ALL_ROWS)
					.forEach(m -> map.merge(CmText.clean(m.machine()), m.amountK() != null ? m.amountK() : 0.0, Double::sum));
			case COST_CENTER -> repository.findTopCostCenters(cost, from, to, centers, ALL_ROWS)
					.forEach(c -> map.merge(CmText.clean(c.name())
									+ (c.code() == null || c.code().isBlank() ? "" : " (" + CmText.clean(c.code()) + ")"),
							c.amountK() != null ? c.amountK() : 0.0, Double::sum));
		}
		return map;
	}

	// Vật tư -> K$, khóa "Tên (Code)" (trùng nhãn thì cộng dồn)
	private static Map<String, Double> byItem(List<CostItemAmountDto> rows, String lang) {
		Map<String, Double> map = new java.util.LinkedHashMap<>();
		for (CostItemAmountDto row : rows) {
			map.merge(CmText.itemLabel(row.code(), row.name(), lang), row.amountK() != null ? row.amountK() : 0.0, Double::sum);
		}
		return map;
	}

	// Truy vấn DB từng khung song song (audit 2026-11-10: "vật tư lớn" 6 khung tuần tự mất 24 s); giữ thứ tự khung
	private static <T> List<T> perFrame(List<CostMonitoringFocus> frames, Function<CostMonitoringFocus, T> query) {
		return frames.size() <= 1
				? frames.stream().map(query).toList()
				: frames.parallelStream().map(query).toList();
	}


	// =========================================================
	// TOP MÁY / COST CENTER / CATEGORY
	//
	// Audit 2026-11-10: qua LLM (37–39 s) trả lời sai – "máy nào" trả về tên khung; "cost center của guide" cộng
	// 2 cost center khác nhau của T&SL và RM; "Category" tự cộng từ top 5 vật tư. Template: mỗi khung xếp riêng.
	// Máy: chỉ T&SL (RM không ghi Machine).
	// =========================================================

	record Entry(String label, Double amountK) {
	}

	// basis: nhãn của act trong % ("Actual" cả tháng, hoặc "chi trong ngày")
	record Block(CostMonitoringFocus frame, List<Entry> entries, Double act, LocalDate to, String basis) {
	}

	// Khoảng ngày tra vật tư / máy: cả tháng (đến mốc actual) hoặc đúng 1 ngày; chưa có dữ liệu -> null
	private LocalDate[] range(CostMonitoringSnapshot snapshot, String cost, LocalDate day) {

		LocalDate from = day != null ? day : snapshot.month().atDay(1);
		LocalDate to = itemsTo(snapshot, cost);

		if (day != null) {
			if (day.isAfter(to)) {
				return null;
			}
			to = day;
		}

		return to.isBefore(from) ? null : new LocalDate[]{from, to};
	}

	// Chi trong ngày của 1 khung (get_daily_series); không có số -> null
	private static Double dayAmount(CostMonitoringSnapshot snapshot, CostChartDto chart, LocalDate day) {
		return chart == null ? null : dailies(snapshot, chart).stream()
				.filter(d -> d.date().equals(day)).map(Daily::amount).findFirst().orElse(null);
	}

	// Không có dòng nào cho ngày được hỏi: trả lời rõ (không để LLM lấy số cả tháng)
	private static Answer noDataForDay(LocalDate day, String what, String lang) {
		return new Answer(t(lang,
				"Ngày **" + dayLabel(day, lang) + "** không có dòng chi nào ghi " + what
						+ " ở khung được hỏi (ngày nghỉ, không phát sinh hoặc chưa có dữ liệu – RM ghi nhận chậm 1 ngày).",
				"No " + what + " lines on **" + dayLabel(day, lang)
						+ "** in the asked frame(s) (holiday, no spending, or data not yet loaded – RM lags 1 day)."),
				List.of(t(lang, "Có gì bất thường trong tháng này?", "Anything unusual this month?")));
	}

	private Answer topDetail(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> frames, Dimension dim,
							 LocalDate day, int topN, String lang) {

		List<CostMonitoringFocus> usable = dim == Dimension.MACHINE
				? frames.stream().filter(fr -> "T&SL".equals(fr.cost())).toList()
				: frames;

		if (usable.isEmpty()) {
			return new Answer(t(lang,
					"RM không ghi nhận chi phí theo máy (cột Machine trống); chỉ T&SL có số liệu theo máy.",
					"RM has no machine data (Machine column is blank); only T&SL is tracked by machine."),
					List.of(t(lang, "Máy nào chi nhiều nhất ở PRESS T&SL?", "Which machine spends the most in PRESS T&SL?")));
		}

		int limit = usable.size() == 1 ? (topN > 0 ? topN : TOP_DETAIL_ONE)
				: usable.size() <= TOP_DETAIL_FEW_FRAMES ? TOP_DETAIL_FEW : 1;
		LocalDate from = day != null ? day : snapshot.month().atDay(1);

		// 1 ngày: % so với chi trong ngày đó của khung (không so với Actual cả tháng)
		List<Block> blocks = perFrame(usable, fr -> {
			LocalDate[] r = range(snapshot, fr.cost(), day);
			if (r == null) {
				return null;
			}
			CostChartDto chart = snapshot.find(fr.div(), fr.cost());
			Double act = day != null ? dayAmount(snapshot, chart, day)
					: chart != null ? chart.actMtdLatest() : null;
			List<Entry> entries = detailEntries(fr, dim, r[0], r[1], limit);
			return entries.isEmpty() ? null : new Block(fr, entries, act, r[1],
					day != null ? t(lang, "chi trong ngày", "of the day's spending") : "Actual");
		}).stream().filter(java.util.Objects::nonNull).toList();

		String what = switch (dim) {
			case MACHINE -> t(lang, "Máy", "Machines");
			case COST_CENTER -> "Cost center";
			case CATEGORY -> "Category";
		};

		if (blocks.isEmpty()) {
			return day != null ? noDataForDay(day, what, lang) : null;
		}

		LocalDate latestTo = blocks.stream().map(Block::to).max(Comparator.naturalOrder()).orElse(from);
		String period = day != null
				? t(lang, "ngày ", "day ") + dayLabel(day, lang)
				: ddmm(from) + "–" + ddmm(latestTo);

		StringBuilder sb = new StringBuilder();

		if (blocks.size() == 1) {
			Block b = blocks.get(0);
			sb.append(what).append(t(lang, " chi nhiều nhất ở **", " with the highest spending in **"))
					.append(b.frame().div()).append(' ').append(b.frame().cost()).append("** (").append(period).append("):\n");
			appendEntries(sb, b);
		} else if (limit > 1) {
			sb.append(what).append(t(lang, " chi nhiều nhất của từng khung (", " with the highest spending per frame ("))
					.append(period).append("):\n");
			for (Block b : blocks) {
				sb.append("\n**").append(b.frame().div()).append(' ').append(b.frame().cost()).append("**");
				if (b.act() != null) {
					sb.append(" (").append(day != null ? t(lang, "chi trong ngày ", "day spending ") : "Actual ")
							.append(CmText.k1(b.act())).append(')');
				}
				sb.append(":\n");
				appendEntries(sb, b);
			}
		} else {
			sb.append(what).append(t(lang, " chi nhiều nhất của từng khung (", " with the highest spending per frame ("))
					.append(period).append("):\n");
			for (Block b : blocks) {
				Entry e = b.entries().get(0);
				sb.append("- ").append(b.frame().div()).append(' ').append(b.frame().cost()).append(": **")
						.append(e.label()).append("** – ").append(k2(e.amountK()));
				appendPct(sb, e.amountK(), b.act(), b.basis());
				sb.append('\n');
			}
		}

		sb.append('\n').append('_');
		if (blocks.size() > 1) {
			sb.append(t(lang, "Mỗi khung xếp riêng (không cộng T&SL với RM). ",
					"Each frame ranked separately (T&SL and RM are not added). "));
		}
		if (dim == Dimension.MACHINE) {
			sb.append(t(lang, "Chỉ dòng có ghi Machine. ", "Only lines with a Machine. "));
		}
		sb.append(t(lang, "Chỉ chi phí trực tiếp, chưa gồm phân bổ F2/HT2/HT-G.",
				"Direct cost only, excludes F2/HT2/HT-G allocation.")).append('_');

		CostMonitoringFocus focus = blocks.stream()
				.max(Comparator.comparing((Block b) -> b.entries().get(0).amountK()))
				.map(Block::frame).orElse(blocks.get(0).frame());
		String name = focus.div() + " " + focus.cost();
		List<String> suggestions = List.of(
				t(lang, "Vật tư nào chi nhiều nhất ở " + name + "?", "Which items cost the most in " + name + "?"),
				t(lang, "Ngày nào " + name + " chi nhiều nhất?", "Which day did " + name + " spend the most?"));

		return new Answer(sb.toString().trim(), suggestions);
	}

	private List<Entry> detailEntries(CostMonitoringFocus fr, Dimension dim, LocalDate from, LocalDate to, int limit) {

		List<String> centers = CostMonitoringSnapshot.DIV_COST_CENTERS.get(fr.div());

		List<Entry> entries = switch (dim) {
			case MACHINE -> repository.findTopMachines(fr.cost(), from, to, centers, limit).stream()
					.map(m -> new Entry(CmText.clean(m.machine()), m.amountK())).toList();
			case COST_CENTER -> repository.findTopCostCenters(fr.cost(), from, to, centers, limit).stream()
					.map(c -> new Entry(CmText.clean(c.name())
							+ (c.code() == null || c.code().isBlank() ? "" : " (" + CmText.clean(c.code()) + ")"),
							c.amountK())).toList();
			case CATEGORY -> repository.sumByCategory(fr.cost(), from, to, centers).entrySet().stream()
					.sorted(Map.Entry.<String, Double>comparingByValue().reversed())
					.limit(limit)
					.map(e -> new Entry(CmText.clean(e.getKey()), e.getValue())).toList();
		};

		return entries.stream().filter(e -> e.amountK() != null && e.amountK() > 0).toList();
	}

	private static void appendEntries(StringBuilder sb, Block b) {
		int i = 0;
		for (Entry e : b.entries()) {
			sb.append(++i).append(". **").append(e.label()).append("**: ").append(k2(e.amountK()));
			appendPct(sb, e.amountK(), b.act(), b.basis());
			sb.append('\n');
		}
	}

	private static void appendPct(StringBuilder sb, Double amountK, Double act, String basis) {
		String share = ExplainVarianceTool.pctOfAct(amountK, act);
		if (!share.isEmpty()) {
			sb.append(" (").append(share).append(' ').append(basis).append(')');
		}
	}


	// =========================================================
	// TOP VẬT TƯ
	// =========================================================

	private Answer topItem(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> frames, boolean expensive,
						   LocalDate day, int topN, String lang) {

		LocalDate from = day != null ? day : snapshot.month().atDay(1);
		boolean single = frames.size() == 1;

		record Row(CostMonitoringFocus frame, CostTopItemDto item, Double act, LocalDate to) {
		}

		List<List<Row>> perFrameRows = perFrame(frames, fr -> {

			LocalDate[] r = range(snapshot, fr.cost(), day);

			if (r == null) {
				return List.<Row>of();
			}

			LocalDate to = r[1];
			CostChartDto chart = snapshot.find(fr.div(), fr.cost());
			// 1 ngày: không ghi % Actual cả tháng (dễ hiểu nhầm)
			Double act = day != null ? null : chart != null ? chart.actMtdLatest() : null;

			return repository.findTopItems(fr.cost(), from, to,
							CostMonitoringSnapshot.DIV_COST_CENTERS.get(fr.div()), single ? (topN > 0 ? topN : TOP_ITEMS_ONE) : 1)
					.stream()
					.filter(item -> item.amountK() != null && item.amountK() > 0)
					.map(item -> new Row(fr, item, act, to))
					.toList();
		});

		List<Row> rows = new ArrayList<>();
		perFrameRows.forEach(rows::addAll);
		LocalDate latestTo = rows.stream().map(Row::to).max(Comparator.naturalOrder()).orElse(null);

		if (rows.isEmpty()) {
			return day != null ? noDataForDay(day, t(lang, "vật tư", "item"), lang) : null;
		}

		StringBuilder sb = new StringBuilder();
		String period = day != null
				? t(lang, "ngày ", "day ") + dayLabel(day, lang)
				: ddmm(from) + "–" + ddmm(latestTo);

		if (single) {
			CostMonitoringFocus fr = frames.get(0);
			sb.append(t(lang, "Vật tư chi nhiều nhất ở **", "Top items by spending in **"))
					.append(fr.div()).append(' ').append(fr.cost()).append("** (").append(period)
					.append(t(lang, ", theo tổng chi):", ", by total spending):")).append('\n');

			int i = 0;
			for (Row r : rows) {
				sb.append(++i).append(". ").append(itemLine(r.item(), r.act(), expensive, true, lang)).append('\n');
			}
		} else {
			rows.sort(Comparator.comparing((Row r) -> r.item().amountK()).reversed());
			Row top = rows.get(0);

			sb.append(t(lang, "Vật tư chi nhiều nhất là **", "The top item is **"))
					.append(CmText.itemLabel(top.item().code(), top.item().name(), lang)).append("**")
					.append(t(lang, " ở ", " in ")).append(top.frame().div()).append(' ').append(top.frame().cost())
					.append(": ").append(k2(top.item().amountK()))
					.append(" (").append(period).append(").\n\n")
					.append(t(lang, "**Vật tư lớn nhất của từng khung:**", "**Top item per frame:**")).append('\n');

			for (Row r : rows) {
				sb.append("- ").append(r.frame().div()).append(' ').append(r.frame().cost()).append(": ")
						.append(itemLine(r.item(), r.act(), expensive, false, lang)).append('\n');
			}
		}

		sb.append('\n').append('_');
		if (expensive) {
			sb.append(t(lang, "Xếp theo tổng chi (K$); đơn giá TB = tổng chi / số lượng. ",
					"Ranked by total spending (K$); avg unit price = total / quantity. "));
		}
		sb.append(t(lang, "Chỉ chi phí trực tiếp, chưa gồm phân bổ F2/HT2/HT-G.",
				"Direct cost only, excludes F2/HT2/HT-G allocation.")).append('_');

		List<String> suggestions = new ArrayList<>();
		CostMonitoringFocus focus = single ? frames.get(0) : rows.get(0).frame();
		String name = focus.div() + " " + focus.cost();
		suggestions.add(t(lang, "Ngày nào " + name + " chi nhiều nhất?", "Which day did " + name + " spend the most?"));
		suggestions.add(t(lang, "Cứ chi như vậy thì " + name + " có vượt FC không?",
				"If spending continues like this, will " + name + " exceed FC?"));

		return new Answer(sb.toString().trim(), suggestions);
	}

	// "**Tên (Code)** – Category: 4.18 K$ (6.8% Actual); SL 3 PC, đơn giá TB ≈ 1393 $"
	// showQty: danh sách 1 khung luôn ghi số lượng (audit 2026-11-10: "Top 10 vật tư" thiếu số lượng)
	private static String itemLine(CostTopItemDto item, Double act, boolean expensive, boolean showQty, String lang) {

		StringBuilder sb = new StringBuilder("**")
				.append(CmText.itemLabel(item.code(), item.name(), lang)).append("**");

		String category = CmText.clean(item.category());
		if (!category.isEmpty()) {
			sb.append(" – ").append(category);
		}

		sb.append(": ").append(k2(item.amountK()));

		String share = ExplainVarianceTool.pctOfAct(item.amountK(), act);
		if (!share.isEmpty()) {
			sb.append(" (").append(share).append(" Actual)");
		}

		if (expensive && item.qty() != null && item.qty() > 0) {
			double unit = item.amountK() * 1000 / item.qty();
			String unitLabel = item.qtyUnit() == null || item.qtyUnit().isBlank() ? "" : " " + CmText.clean(item.qtyUnit());
			sb.append(t(lang, "; SL ", "; qty ")).append(qty(item.qty())).append(unitLabel)
					.append(t(lang, ", đơn giá TB ≈ ", ", avg unit price ≈ "))
					.append(String.format(Locale.ROOT, unit >= 100 ? "%.0f" : "%.2f", unit)).append(" $");
		} else if (showQty && item.qty() != null && item.qty() != 0) {
			String unitLabel = item.qtyUnit() == null || item.qtyUnit().isBlank() ? "" : " " + CmText.clean(item.qtyUnit());
			sb.append(t(lang, "; SL ", "; qty ")).append(qty(item.qty())).append(unitLabel);
		}

		return sb.toString();
	}

	// Mốc actual giống TopItemsTool: T&SL đến hôm qua, RM đến ngày cuối có dữ liệu, không quá cuối tháng
	private LocalDate itemsTo(CostMonitoringSnapshot snapshot, String cost) {

		LocalDate cutoff = CostMonitoringSnapshotLoader.actualCutoff(loader, cost);
		LocalDate end = snapshot.month().atEndOfMonth();

		return cutoff.isBefore(end) ? cutoff : end;
	}


	// =========================================================
	// NGÀY CHI NHIỀU NHẤT
	// =========================================================

	private Answer topDay(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> frames, String lang) {

		StringBuilder sb = new StringBuilder();
		boolean single = frames.size() == 1;
		boolean any = false;

		if (!single) {
			sb.append(t(lang, "**Ngày chi nhiều nhất của từng khung:**", "**Top spending day per frame:**")).append('\n');
		}

		for (CostMonitoringFocus fr : frames) {

			CostChartDto chart = snapshot.find(fr.div(), fr.cost());

			if (chart == null) {
				continue;
			}

			// Số hiển thị = chi của chính ngày đó làm tròn 1 chữ số (không phải hiệu 2 MTD đã làm tròn): xếp hạng theo số
			// chưa làm tròn, nên hiệu MTD có thể ra ngày đứng đầu nhỏ hơn ngày sau (eval 2026-11-18 #71: 06/11 3.18 hiện
			// "3.1", 07/11 3.16 hiện "3.2")
			List<Daily> days = new ArrayList<>(dailies(snapshot, chart).stream()
					.map(d -> d.raw() == null ? d : new Daily(d.date(), CmText.r1(d.raw()), d.raw()))
					.toList());
			days.removeIf(d -> d.amount() == null || Math.round(d.amount() * 10) <= 0);

			if (days.isEmpty()) {
				continue;
			}

			days.sort(Daily.BY_RAW_DESC);
			Daily top = days.get(0);
			// Các ngày bằng ngày cao nhất sau khi làm tròn hiển thị -> ghi "ngang nhau"
			List<Daily> ties = days.stream().skip(1).filter(top::sameShown).toList();
			Double act = CmText.r1(chart.actMtdLatest());
			String name = fr.div() + " " + fr.cost();
			any = true;

			if (single) {
				sb.append(t(lang, "Ngày **", "**")).append(dayLabel(top.date(), lang))
						.append(t(lang, "** là ngày **", "** is the top spending day of **")).append(name)
						.append(t(lang, "** chi nhiều nhất: **", "**: **")).append(k1(top.amount())).append("**");
				appendShare(sb, top.amount(), act, lang);
				sb.append(".\n");
				if (!ties.isEmpty()) {
					sb.append(t(lang, "Ngang nhau (cùng ", "Tied (same "))
							.append(k1(top.amount())).append(t(lang, " sau làm tròn): ", " after rounding): "))
							.append(String.join(", ", ties.stream().map(d -> dayLabel(d.date(), lang)).toList()))
							.append(t(lang, "; ngày trên cao hơn một chút theo số chưa làm tròn.\n",
									"; the day above is slightly higher before rounding.\n"));
				}

				// Không lặp lại ngày đã ghi "ngang nhau"
				List<Daily> next = days.stream().skip(1).filter(d -> !ties.contains(d)).limit(TOP_DAYS_NEXT).toList();
				if (!next.isEmpty()) {
					sb.append(t(lang, "Tiếp theo: ", "Next: "))
							.append(String.join("; ", next.stream()
									.map(d -> dayLabel(d.date(), lang) + " " + k1(d.amount())).toList()))
							.append(".\n");
				}
			} else {
				sb.append("- ").append(name).append(": ").append(dayLabel(top.date(), lang)).append(" – ")
						.append(k1(top.amount()));
				appendShare(sb, top.amount(), act, lang);
				if (!ties.isEmpty()) {
					sb.append(t(lang, " (ngang nhau với ", " (tied with "))
							.append(String.join(", ", ties.stream().map(d -> dayLabel(d.date(), lang)).toList()))
							.append(')');
				}
				sb.append('\n');
			}
		}

		if (!any) {
			return null;
		}

		// Khung có Actual dừng sớm hơn ngày D chung (vd OT nạp theo đợt): nói rõ chỉ xét đến ngày đó
		for (CostMonitoringFocus fr : frames) {
			CostChartDto chart = snapshot.find(fr.div(), fr.cost());
			int last = chart == null ? 0 : snapshot.lastActualDay(chart);
			if (last > 0 && last < snapshot.d()) {
				sb.append(t(lang, "_" + fr.div() + " " + fr.cost() + " mới có số đến " + ddmm(snapshot.month().atDay(last))
								+ " – các ngày sau chưa có số, chưa xét._",
						"_" + fr.div() + " " + fr.cost() + " only has data up to " + ddmm(snapshot.month().atDay(last))
								+ " – later days not included._")).append('\n');
			}
		}

		sb.append('\n').append(footer(snapshot, lang));

		List<String> suggestions = new ArrayList<>();
		if (single) {
			String name = frames.get(0).div() + " " + frames.get(0).cost();
			// OT không có vật tư
			suggestions.add(COSTS.contains(frames.get(0).cost())
					? t(lang, "Vật tư nào chi nhiều nhất ở " + name + "?", "Which items cost the most in " + name + "?")
					: t(lang, "Ngân sách còn lại mỗi ngày của " + name, "Remaining daily budget of " + name));
			suggestions.add(t(lang, "Vì sao " + name + " dự báo vượt?", "Why is " + name + " forecast to exceed?"));
		}

		return new Answer(sb.toString().trim(), suggestions);
	}

	// " (35.1% Actual đến nay 27.1 K$)"
	private static void appendShare(StringBuilder sb, Double amount, Double act, String lang) {
		if (act != null && act > 0 && amount != null) {
			sb.append(" (").append(CmText.pct1(CmText.r1(amount) / act * 100))
					.append(t(lang, " Actual đến nay ", " of Actual to date ")).append(CmText.k1(act)).append(')');
		}
	}


	// =========================================================
	// NGÂN SÁCH CÒN LẠI MỖI NGÀY
	// =========================================================

	private Answer remainingBudget(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> frames, String lang) {

		int remainingDays = snapshot.n() - snapshot.d();
		int workDays = snapshot.workingDays() - snapshot.workingDaysTo(snapshot.d());

		if (workDays <= 0) {
			return null;
		}

		// Không đọc được lịch nghỉ -> mọi ngày đều là ngày làm việc, không ghi "ngày làm việc"
		boolean calendar = !snapshot.nonWorkingDays().isEmpty();

		StringBuilder sb = new StringBuilder();

		sb.append(t(lang, "Để cuối tháng không vượt **FC+Inven** (target), còn ", "To stay within **FC+Inven** (target) by month-end, "))
				.append(remainingDays).append(t(lang, " ngày", " days left"));
		if (calendar) {
			sb.append(" (").append(workDays).append(t(lang, " ngày làm việc)", " working days)"));
		}
		sb.append(calendar ? t(lang, ", mỗi ngày làm việc được chi tối đa:", "; maximum spending per working day:")
				: t(lang, ", mỗi ngày được chi tối đa:", "; maximum spending per day:")).append('\n');

		int lines = 0;
		CostMonitoringFocus tightest = null;
		double tightestCut = 0;

		for (CostMonitoringFocus fr : frames) {

			CostChartDto chart = snapshot.find(fr.div(), fr.cost());

			if (chart == null) {
				continue;
			}

			CostMonitoringAssessment a = CostMonitoringAssessment.of(snapshot, chart);
			Double left = CmText.subR1(a.fluct(), a.act());

			if (left == null) {
				continue;
			}

			String name = fr.div() + " " + fr.cost();
			sb.append("- **").append(name).append("**: ");
			lines++;

			if (left <= 0) {
				sb.append(t(lang, "đã vượt FC+Inven ", "already above FC+Inven by ")).append(CmText.signedK(-left))
						.append(t(lang, " → không còn ngân sách", " → no budget left")).append('\n');
				continue;
			}

			// Ngày còn lại theo ngày actual của CHÍNH khung (RM trễ 1 ngày: ngày D chưa ghi nhận, vẫn còn ngân sách)
			int actDay = snapshot.lastActualDay(chart);
			int frameDays = remainingWorkingDays(snapshot, chart);

			double perDay = left / frameDays;
			sb.append(t(lang, "còn ", "")).append(CmText.k1(left)).append(t(lang, " → **", " left → **"))
					.append(CmText.rate(perDay, lang)).append("**");

			if (frameDays != workDays) {
				sb.append(t(lang, " – còn " + frameDays + " ngày (actual đến ngày " + actDay + ")",
						" – " + frameDays + " days left (actual up to day " + actDay + ")"));
			}

			Double rate = a.currentRate();
			if (rate != null && rate > 0) {
				sb.append(t(lang, "; đang chi ", "; currently ")).append(CmText.rate(rate, lang));
				if (rate > perDay) {
					double cut = (1 - perDay / rate) * 100;
					// Kèm số K$/ngày phải giảm (test 2026-11-11 ext-102: LLM tự tính "0.8 K$/ngày", đúng ~2.9)
					sb.append(t(lang, " → cần giảm **", " → cut **")).append(CmText.rate(CmText.r2(CmText.r2(rate) - CmText.r2(perDay)), lang))
							.append("** (").append(CmText.pct0(cut)).append(')');
					if (cut > tightestCut) {
						tightestCut = cut;
						tightest = fr;
					}
				} else {
					sb.append(t(lang, " → trong ngân sách", " → within budget"));
				}
			}

			sb.append('\n');
		}

		if (lines == 0) {
			return null;
		}

		sb.append('\n').append('_')
				.append(t(lang, "Ngân sách/ngày = (FC+Inven − Actual) / số ngày còn lại; ", "Budget/day = (FC+Inven − Actual) / days left; "))
				.append(calendar
						? t(lang, "mọi số mỗi ngày tính theo ngày làm việc, như target ngày ở màn hình chi tiết. ",
						"all per-day figures use working days, like the daily target on the detail screen. ")
						: t(lang, "chưa có lịch ngày nghỉ nên chỉ tính ngày lịch. ", "no holiday calendar, calendar days only. "))
				.append(t(lang, "Số liệu tháng ", "Data for month ")).append(snapshot.month())
				.append(t(lang, ", actual đến ngày ", ", actual up to day ")).append(snapshot.d()).append("._");

		List<String> suggestions = new ArrayList<>();
		if (tightest != null) {
			String name = tightest.div() + " " + tightest.cost();
			suggestions.add(t(lang, "Vì sao " + name + " dự báo vượt?", "Why is " + name + " forecast to exceed?"));
			suggestions.add(t(lang, "Vật tư nào chi nhiều nhất ở " + name + "?", "Which items cost the most in " + name + "?"));
		}

		return new Answer(sb.toString().trim(), suggestions);
	}

	// Số ngày làm việc còn lại của khung, tính từ sau ngày actual của CHÍNH khung (≥ 1 khi tháng còn ngày làm việc)
	static int remainingWorkingDays(CostMonitoringSnapshot snapshot, CostChartDto chart) {

		int actDay = snapshot.lastActualDay(chart);
		int day = actDay > 0 && actDay < snapshot.d() ? actDay : snapshot.d();

		return snapshot.workingDays() - snapshot.workingDaysTo(day);
	}

	// Σ WD_All từ from đến to (gồm 2 đầu); không có lịch / lỗi đọc -> null
	private Double workDays(LocalDate from, LocalDate to) {

		if (from.isAfter(to)) {
			return 0.0;
		}

		try {
			Map<LocalDate, WorkingDay> days = workingDateRepository.findWorkingDays(from, to);
			if (days == null || days.isEmpty()) {
				return null;
			}
			double sum = 0;
			for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
				WorkingDay wd = days.get(d);
				if (wd == null || wd.wdAll() == null) {
					return null;
				}
				sum += wd.wdAll();
			}
			return sum;
		} catch (RuntimeException e) {
			log.warn("Assistant lookup: cannot load working days error={}", e.getClass().getSimpleName());
			return null;
		}
	}


	// =========================================================
	// BẤT THƯỜNG HÔM NAY
	// =========================================================

	// Loại chi phí có ngày actual cuối chậm hơn D từ bấy nhiêu ngày -> "dữ liệu cũ" (RM trễ 1 ngày là bình thường)
	static final int STALE_DAYS = 3;
	// Số khung dự báo vượt nặng nhất nêu bằng chữ (phần còn lại xem chart % Fluct)
	static final int TOP_OVER = 3;
	// Chi ngày gần nhất so với TB ngày có chi: ≥ +20% "↑", ≤ −20% "↓", còn lại "≈"
	private static final double NEAR_AVG = 0.2;

	// Chi ngày có chi gần nhất của 1 khung
	record Latest(CostMonitoringFocus fr, LocalDate date, double amount, Double avg, boolean spike, List<CostLineDto> unusual,
				  Double act) {
		String name() {
			return fr.div() + " " + fr.cost();
		}
	}

	// Câu hỏi nêu "hôm qua" (eval 2026-12-22: hỏi hôm qua, câu trả lời mở đầu "Hôm nay không có chi đột biến").
	// lastDay: ngày actual cuối mới nhất trong tháng (0 = không có)
	private static String yesterdaySpikePart(CostMonitoringSnapshot snapshot, List<Latest> spikes, int lastDay, String lang) {

		LocalDate yesterday = snapshot.today().minusDays(1);
		LocalDate last = lastDay > 0 ? snapshot.month().atDay(lastDay) : null;

		if (!spikes.isEmpty()) {
			return spikes.stream().allMatch(r -> yesterday.equals(r.date()))
					? t(lang, "Hôm qua (" + ddmm(yesterday) + ") có " + spikes.size() + " khung chi đột biến",
					"Yesterday (" + ddmm(yesterday) + ") " + spikes.size() + " frame(s) had a spending spike")
					: t(lang, "Có " + spikes.size() + " khung chi đột biến ở ngày chi gần nhất",
					spikes.size() + " frame(s) with a spike on their latest spending day");
		}

		return last == null || last.isBefore(yesterday)
				? t(lang, "Chưa có số của hôm qua (" + ddmm(yesterday) + "); số mới nhất" + (last == null ? "" : " đến " + ddmm(last))
						+ " không có chi đột biến",
				"No data for yesterday (" + ddmm(yesterday) + ") yet; no spike in the latest data" + (last == null ? "" : " up to " + ddmm(last)))
				: t(lang, "Hôm qua (" + ddmm(yesterday) + ") không có chi đột biến", "No spending spike yesterday (" + ddmm(yesterday) + ")");
	}

	/*
	 * "Hôm nay có gì bất thường" – thứ tự (đánh giá 2026-11-20: câu cũ mở đầu "Không có chi đột biến", dồn 8 khung dự báo
	 * vượt xuống cuối, không nói OT cũ 9 ngày, liệt kê 9 dòng chi gần nhất không có gì đáng chú ý):
	 *   1. Câu kết luận: đột biến (có / không) + số khung dự báo vượt Fluct / tổng khung
	 *   2. Chi đột biến (nếu có): từng khung + khoản lớn
	 *   3. ≤ TOP_OVER khung dự báo vượt nặng nhất (theo % Fluct, giống chart), còn lại -> "xem biểu đồ"
	 *   4. Lưu ý dữ liệu cũ: loại chi phí có ngày actual cuối chậm ≥ STALE_DAYS so với D
	 *   5. Chi ngày gần nhất: 1 dòng / loại chi phí (bỏ loại dữ liệu cũ), mũi tên so với TB ngày có chi
	 *   6. Footer: ngưỡng đột biến + mốc số liệu
	 */
	private Answer anomalyToday(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> frames, boolean askedYesterday, String lang) {

		LocalDate latest = snapshot.month().atDay(snapshot.d());

		List<Latest> latestRows = new ArrayList<>();
		// Ngày actual cuối mới nhất của từng loại chi phí (OT nạp từ file riêng, có thể chậm nhiều ngày)
		Map<String, Integer> costLastDay = new java.util.LinkedHashMap<>();
		// Khung có dự báo (tổng) / dự báo vượt Fluct (gồm đã vượt thực tế)
		int forecastFrames = 0;
		List<CostMonitoringFocus> overFrames = new ArrayList<>();
		Map<CostMonitoringFocus, CostMonitoringAssessment> assessments = new java.util.HashMap<>();

		for (CostMonitoringFocus fr : frames) {

			CostChartDto chart = snapshot.find(fr.div(), fr.cost());

			if (chart == null) {
				continue;
			}

			costLastDay.merge(fr.cost(), snapshot.lastActualDay(chart), Math::max);

			CostMonitoringAssessment a = CostMonitoringAssessment.of(snapshot, chart);
			if (a.fluct() != null && a.estimateEom() != null) {
				forecastFrames++;
				assessments.put(fr, a);
				if (a.overOrWillExceed()) {
					overFrames.add(fr);
				}
			}

			List<Daily> days = dailies(snapshot, chart);
			Daily last = null;

			for (Daily d : days) {
				if (d.amount() != null && Math.round(d.amount() * 10) > 0) {
					last = d;
				}
			}

			if (last == null) {
				continue;
			}

			// Trung bình các ngày có chi khác (không gồm ngày đang xét)
			double sum = 0;
			int count = 0;
			for (Daily d : days) {
				if (d != last && d.amount() != null && Math.round(d.amount() * 10) > 0) {
					sum += d.amount();
					count++;
				}
			}
			Double avg = count > 0 ? CmText.r1(sum / count) : null;
			boolean spike = avg != null && avg > 0 && last.amount() >= SPIKE_MIN_K && last.amount() / avg >= SPIKE_RATIO;

			latestRows.add(new Latest(fr, last.date(), last.amount(), avg, spike,
					unusualLines(fr, last.date(), chart.actMtdLatest()), chart.actMtdLatest()));
		}

		if (latestRows.isEmpty()) {
			return null;
		}

		List<Latest> spikes = latestRows.stream().filter(r -> r.spike() || !r.unusual().isEmpty()).toList();

		// Nặng nhất trước: K$ dự báo vượt Fluct giảm dần (quản lý quan tâm số tiền; chart vẫn xếp theo % Fluct)
		List<CostMonitoringFocus> overSorted = overFrames.stream()
				.sorted(Comparator.comparingDouble((CostMonitoringFocus fr) -> {
					Double over = assessments.get(fr).estimateOver();
					return over == null ? 0 : over;
				}).reversed())
				.toList();

		List<String> staleCosts = costLastDay.entrySet().stream()
				.filter(e -> e.getValue() > 0 && snapshot.d() - e.getValue() >= STALE_DAYS)
				.map(Map.Entry::getKey)
				.toList();

		// "Nặng nhất" chỉ xét khung có dữ liệu mới (đánh giá 2026-11-20: câu đầu nêu PRESS OT / GUIDE OT – đúng loại vừa
		// cảnh báo dữ liệu cũ 9 ngày – còn PRESS RM +58.3 K$ bị dồn vào "khung khác"). Khung dữ liệu cũ nêu ở dòng ⚠.
		List<CostMonitoringFocus> overFresh = overSorted.stream().filter(fr -> !staleCosts.contains(fr.cost())).toList();
		List<CostMonitoringFocus> overStale = overSorted.stream().filter(fr -> staleCosts.contains(fr.cost())).toList();

		StringBuilder sb = new StringBuilder();

		// 1. Kết luận
		String spikePart = spikes.isEmpty()
				? t(lang, "Hôm nay không có chi đột biến", "No spending spike today")
				: t(lang, "Có " + spikes.size() + " khung chi đột biến", spikes.size() + " frame(s) with a spending spike");
		if (askedYesterday) {
			spikePart = yesterdaySpikePart(snapshot, spikes, costLastDay.values().stream().mapToInt(Integer::intValue).max().orElse(0), lang);
		}
		sb.append("**").append(spikePart);
		if (overSorted.isEmpty()) {
			sb.append(t(lang, "**, các khung đều dự báo trong FC+Inven.", "**, all frames forecast within FC+Inven."));
		} else {
			sb.append(spikes.isEmpty() ? t(lang, ", nhưng ", ", but ") : t(lang, " và ", " and "))
					.append(overSorted.size()).append('/').append(forecastFrames)
					.append(t(lang, " khung đang dự báo vượt FC+Inven**", " frames are forecast above FC+Inven**"))
					.append(CmText.alreadyPart(overSorted.stream().filter(fr -> assessments.get(fr).alreadyOver())
							.map(fr -> fr.div() + " " + fr.cost()).toList(), lang));
			// Khớp dòng ⚠: nói rõ bao nhiêu khung trong số đó là dữ liệu cũ
			if (!overStale.isEmpty()) {
				String costs = String.join(", ", overStale.stream().map(CostMonitoringFocus::cost).distinct().toList());
				sb.append(t(lang, "; dữ liệu cũ: " + overStale.size() + " khung " + costs,
						"; stale data: " + overStale.size() + " " + costs + " frame(s)"));
			}
			List<String> worst = (overFresh.isEmpty() ? overSorted : overFresh).stream().limit(2).map(fr -> {
				CostMonitoringAssessment a = assessments.get(fr);
				return fr.div() + " " + fr.cost() + " (" + CmText.signedK(a.estimateOver()) + ")";
			}).toList();
			sb.append(t(lang, " – nặng nhất ", " – worst ")).append(String.join(t(lang, " và ", " and "), worst)).append('.');
		}
		List<String> nearly = frames.stream().filter(fr -> assessments.containsKey(fr) && assessments.get(fr).nearlyUsedUp())
				.map(fr -> fr.div() + " " + fr.cost() + " (" + CmText.nearlyUsedUp(assessments.get(fr), lang) + ")").toList();
		if (!nearly.isEmpty()) {
			sb.append(' ').append(CmText.nearlyUsedUpWarning(nearly, lang));
		}
		sb.append("\n\n");

		// 2. Chi đột biến
		if (!spikes.isEmpty()) {
			sb.append(t(lang, "**Chi đột biến:**", "**Spending spikes:**")).append('\n');
			for (Latest r : spikes) {
				sb.append("- **").append(r.name()).append("**: ").append(dayLabel(r.date(), lang))
						.append(t(lang, " chi ", " spent ")).append(k1(r.amount()));
				if (r.spike()) {
					sb.append(t(lang, ", gấp ", ", ")).append(String.format(Locale.ROOT, "%.1f", r.amount() / r.avg()))
							.append(t(lang, " lần TB ngày có chi (", "× the average spending day ("))
							.append(k1(r.avg())).append(')');
				}
				for (CostLineDto line : r.unusual()) {
					sb.append("\n  - ").append(t(lang, "khoản lớn: ", "large line: "))
							.append(CmText.itemLabel(line.code(), line.name(), lang)).append(' ')
							.append(k2(line.amountK()));
					String share = ExplainVarianceTool.pctOfAct(line.amountK(), r.act());
					if (!share.isEmpty()) {
						sb.append(" (").append(share).append(" Actual)");
					}
				}
				sb.append('\n');
			}
			sb.append('\n');
		}

		// 3. Khung dự báo vượt nặng nhất (dữ liệu mới; khung dữ liệu cũ nêu ở dòng ⚠)
		if (!overFresh.isEmpty()) {
			sb.append(t(lang, "**Dự báo vượt FC+Inven nhiều nhất (theo K$):**", "**Largest forecast overrun vs FC+Inven (K$):**")).append('\n');
			for (CostMonitoringFocus fr : overFresh.stream().limit(TOP_OVER).toList()) {
				CostMonitoringAssessment a = assessments.get(fr);
				sb.append("- **").append(fr.div()).append(' ').append(fr.cost()).append("**: ")
						.append(t(lang, "vượt **", "above by **")).append(CmText.signedK(a.estimateOver())).append("** (")
						.append(t(lang, "cuối tháng khoảng ", "month-end about ")).append(k1(a.estimateEom()))
						.append(", ").append(CmText.pct1(a.estimatePctOfFluct())).append(" FC+Inven)\n");
			}
			if (overFresh.size() > TOP_OVER) {
				sb.append(t(lang, "- _… và " + (overFresh.size() - TOP_OVER) + " khung khác (xem biểu đồ bên dưới)._",
						"- _… and " + (overFresh.size() - TOP_OVER) + " more (see chart below)._")).append('\n');
			}
			sb.append('\n');
		}

		// 4. Dữ liệu cũ (+ các khung của loại đó đang dự báo vượt)
		for (String cost : staleCosts) {
			LocalDate day = snapshot.month().atDay(costLastDay.get(cost));
			int lag = snapshot.d() - day.getDayOfMonth();
			List<String> staleOver = overStale.stream().filter(fr -> fr.cost().equals(cost))
					.map(fr -> fr.div() + " " + CmText.signedK(assessments.get(fr).estimateOver())).toList();
			sb.append(t(lang,
					"⚠ **" + cost + "** mới cập nhật đến " + dayLabel(day, lang) + ", chậm " + lag + " ngày so với dữ liệu mới nhất – "
							+ (staleOver.isEmpty() ? "dự báo " + cost + " kém tin cậy hơn."
							: "dự báo " + cost + " vượt FC+Inven (" + String.join(", ", staleOver) + ") kém tin cậy hơn, cần chờ số mới."),
					"⚠ **" + cost + "** is only updated to " + dayLabel(day, lang) + ", " + lag + " days behind the latest data – "
							+ (staleOver.isEmpty() ? "the " + cost + " forecast is less reliable."
							: "the " + cost + " forecast above FC+Inven (" + String.join(", ", staleOver) + ") is less reliable; wait for new data.")))
					.append("\n\n");
		}

		// 5. Chi ngày gần nhất: 1 dòng / loại chi phí, bỏ loại dữ liệu cũ
		Map<String, List<Latest>> byCost = new java.util.LinkedHashMap<>();
		for (Latest r : latestRows) {
			if (!staleCosts.contains(r.fr().cost())) {
				byCost.computeIfAbsent(r.fr().cost(), k -> new ArrayList<>()).add(r);
			}
		}
		if (!byCost.isEmpty()) {
			sb.append(t(lang, "**Chi ngày gần nhất** (K$, so với TB ngày có chi):", "**Latest spending day** (K$, vs average spending day):"))
					.append('\n');
			for (Map.Entry<String, List<Latest>> e : byCost.entrySet()) {
				List<Latest> rows = e.getValue();
				boolean sameDay = rows.stream().map(Latest::date).distinct().count() == 1;
				sb.append("- ").append(e.getKey());
				if (sameDay) {
					sb.append(' ').append(ddmm(rows.get(0).date()));
				}
				sb.append(": ");
				List<String> parts = new ArrayList<>();
				for (Latest r : rows) {
					StringBuilder p = new StringBuilder(r.fr().div()).append(' ')
							.append(String.format(Locale.ROOT, "%.1f", r.amount()));
					if (!sameDay) {
						p.append(" (").append(ddmm(r.date())).append(')');
					}
					if (r.avg() != null) {
						p.append(t(lang, " (TB ", " (avg ")).append(String.format(Locale.ROOT, "%.1f", r.avg())).append(") ")
								.append(r.amount() >= r.avg() * (1 + NEAR_AVG) ? "↑"
										: r.amount() <= r.avg() * (1 - NEAR_AVG) ? "↓" : "≈");
					}
					parts.add(p.toString());
				}
				sb.append(String.join(", ", parts)).append('\n');
			}
			sb.append('\n');
		}

		// 6. Footer
		sb.append('_').append(t(lang, "Đột biến: ≥ ", "Spike: ≥ ")).append(String.format(Locale.ROOT, "%.0f", SPIKE_RATIO))
				.append(t(lang, " lần TB ngày có chi, hoặc 1 khoản ≥ 10% Actual. ",
						"× the average spending day, or a single line ≥ 10% of Actual. "))
				.append(t(lang, "Số liệu tháng ", "Data for month ")).append(snapshot.month())
				.append(t(lang, ", mới nhất ", ", latest ")).append(dayLabel(latest, lang)).append("._");

		Set<String> suggestions = new LinkedHashSet<>();
		if (!spikes.isEmpty()) {
			String name = spikes.get(0).name();
			suggestions.add(t(lang, "Vật tư nào chi nhiều nhất ở " + name + "?", "Which items cost the most in " + name + "?"));
		}
		if (!overSorted.isEmpty()) {
			CostMonitoringFocus top = overFresh.isEmpty() ? overSorted.get(0) : overFresh.get(0);
			String name = top.div() + " " + top.cost();
			suggestions.add(t(lang, "Vì sao " + name + " dự báo vượt?", "Why is " + name + " forecast to exceed?"));
		}
		suggestions.add(t(lang, "Mỗi ngày còn được chi tối đa bao nhiêu?", "How much can we spend per day?"));

		return new Answer(sb.toString().trim(), List.copyOf(suggestions));
	}

	// 1 dòng ≥ 10% Actual của khung trong đúng ngày đó; lỗi đọc -> rỗng
	private List<CostLineDto> unusualLines(CostMonitoringFocus fr, LocalDate day, Double act) {
		// findUnusualLines còn khớp theo từ khóa (license …): unusualLines(from, to) chỉ giữ dòng thực sự ≥ 10% Actual
		return unusualLines(fr, day, day, act);
	}


	// =========================================================
	// CHI PHÍ 1 NGÀY CỤ THỂ (hôm qua, Chủ nhật, ngày 5…)
	// Mỗi khung: chi trong ngày; ngày sau mốc actual của khung -> "chưa có số"; 0 -> "không phát sinh".
	// =========================================================

	// =========================================================
	// TARGET (FLUCT) ĐƯỢC NÂNG / BỊ HẠ
	// Fluct = FC × (1 + Ratio Sale&Inven). Mỗi bộ phận: Ratio đầu tháng -> mới nhất (F2_Working_Date, như get_ratio_trend);
	// mỗi loại chi phí: Fluct so với FC (dương = được nâng, âm = bị hạ) và Fluct đầu tháng -> hiện tại.
	// =========================================================

	private Answer targetChange(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> frames, String lang) {

		List<String> divs = frames.stream().map(CostMonitoringFocus::div).distinct().toList();
		// Cùng thời điểm với FC+Inven của chart (CostMonitoringSnapshot.ratios)
		java.util.NavigableMap<LocalDate, CostWorkingDateRepository.DailyRatio> ratios = snapshot.ratiosOrEmpty();

		StringBuilder sb = new StringBuilder();
		String firstNamed = null;

		for (String div : divs) {

			// Ratio đầu tháng / mới nhất / ngày giảm (tăng) mạnh nhất
			Map.Entry<LocalDate, Double> first = null;
			Map.Entry<LocalDate, Double> last = null;
			Map.Entry<LocalDate, Double> prev = null;
			Map.Entry<LocalDate, Double> bigDown = null;
			Map.Entry<LocalDate, Double> bigUp = null;
			for (Map.Entry<LocalDate, CostWorkingDateRepository.DailyRatio> e : ratios.entrySet()) {
				Double r = RatioTrendTool.ratioOf(e.getValue(), div);
				if (r == null) {
					continue;
				}
				Map.Entry<LocalDate, Double> cur = Map.entry(e.getKey(), r);
				if (first == null) {
					first = cur;
				}
				if (prev != null) {
					double delta = CmText.r1(r * 100) - CmText.r1(prev.getValue() * 100);
					if (delta < 0 && (bigDown == null || delta < bigDown.getValue())) {
						bigDown = Map.entry(e.getKey(), delta);
					}
					if (delta > 0 && (bigUp == null || delta > bigUp.getValue())) {
						bigUp = Map.entry(e.getKey(), delta);
					}
				}
				prev = cur;
				last = cur;
			}

			sb.append("**").append(div).append("**");
			if (last != null) {
				double change = CmText.r1(CmText.r1(last.getValue() * 100) - CmText.r1(first.getValue() * 100));
				sb.append(t(lang, " – Ratio Sale&Inven: đầu tháng ", " – Sale&Inven ratio: month start "))
						.append(RatioTrendTool.pct(first.getValue())).append(" (").append(ddmm(first.getKey())).append(") → ")
						.append(t(lang, "mới nhất ", "latest ")).append(RatioTrendTool.pct(last.getValue()))
						.append(" (").append(ddmm(last.getKey())).append("), ")
						.append(String.format(Locale.ROOT, "%+.1f", change)).append(t(lang, " điểm %", " pp"));
			}
			sb.append(":\n");

			for (String cost : CostMonitoringSnapshot.COSTS) {
				CostChartDto chart = snapshot.find(div, cost);
				if (chart == null) {
					continue;
				}
				Double fluct = CostMonitoringSnapshot.fluct(chart);
				Double fc = chart.fcTgt();
				if (fluct == null || fc == null) {
					continue;
				}
				Double startFluct = null;
				for (CostChartPointDto p : chart.points()) {
					if (p.fluctTgt() != null && p.date() != null && YearMonth.from(p.date()).equals(snapshot.month())) {
						startFluct = p.fluctTgt();
						break;
					}
				}
				Double vsFc = CmText.subR1(fluct, fc);
				String name = div + " " + cost;
				if (firstNamed == null) {
					firstNamed = name;
				}
				sb.append("- ").append(name).append(": FC+Inven ").append(k1(fluct)).append(t(lang, " so với FC ", " vs FC "))
						.append(k1(fc)).append(" → ").append(CmText.signedK(vsFc)).append(" (")
						.append(vsFc == null || Math.round(vsFc * 10) == 0 ? t(lang, "bằng FC", "equal to FC")
								: vsFc > 0 ? t(lang, "target **được nâng**", "target **raised**")
								: t(lang, "target **bị hạ**", "target **cut**"))
						.append(')');
				Double moved = CmText.subR1(fluct, startFluct);
				if (moved != null && Math.round(moved * 10) != 0) {
					sb.append(t(lang, "; so với đầu tháng (", "; vs month start ("))
							.append(k1(startFluct)).append(") ").append(CmText.signedK(moved));
				}
				sb.append('\n');
			}

			if (bigDown != null || bigUp != null) {
				sb.append(t(lang, "- Ngày Ratio đổi mạnh nhất: ", "- Largest ratio moves: "));
				List<String> parts = new ArrayList<>();
				if (bigDown != null) {
					parts.add(t(lang, "giảm ", "down ") + ddmm(bigDown.getKey()) + " ("
							+ String.format(Locale.ROOT, "%+.1f", bigDown.getValue()) + t(lang, " điểm %)", " pp)"));
				}
				if (bigUp != null) {
					parts.add(t(lang, "tăng ", "up ") + ddmm(bigUp.getKey()) + " ("
							+ String.format(Locale.ROOT, "%+.1f", bigUp.getValue()) + t(lang, " điểm %)", " pp)"));
				}
				sb.append(String.join("; ", parts)).append('\n');
			}
			sb.append('\n');
		}

		if (firstNamed == null) {
			return null;
		}

		sb.append('_').append(t(lang,
				"FC+Inven = FC × (1 + Ratio): Ratio dương → target được nâng so với FC, Ratio âm → bị hạ. Ratio giảm trong tháng làm "
						+ "FC+Inven thấp dần nhưng vẫn cao hơn FC nếu Ratio còn dương. Chưa có dữ liệu doanh số / tồn kho chi tiết "
						+ "nên chưa tách được Ratio đổi do doanh số hay tồn kho.",
				"FC+Inven = FC × (1 + Ratio): positive ratio → target raised vs FC, negative → cut. A falling ratio lowers FC+Inven "
						+ "but it stays above FC while the ratio is positive. No detailed sales / inventory data to split the cause."))
				.append('_');

		String div0 = divs.get(0);
		return new Answer(sb.toString().trim(), List.of(
				t(lang, "Ratio Sale&Inven của " + div0 + " thay đổi thế nào trong tháng?", "How did " + div0 + "'s ratio change this month?"),
				t(lang, "Cứ chi như vậy thì " + firstNamed + " có vượt FC không?", "At this rate, will " + firstNamed + " exceed FC?")));
	}

	// =========================================================
	// "ĐÃ VƯỢT … RỒI À / CHƯA": Actual hiện tại so với Fluct và FC (thực tế) + dự báo cuối tháng (phân biệt rõ)
	// =========================================================

	private Answer alreadyOver(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> frames, String lang) {

		StringBuilder sb = new StringBuilder();
		int lines = 0;
		boolean single = frames.size() == 1;
		List<String> overNames = new ArrayList<>();
		List<String> nearlyNames = new ArrayList<>();
		int forecastOver = 0;

		for (CostMonitoringFocus fr : frames) {
			CostChartDto chart = snapshot.find(fr.div(), fr.cost());
			if (chart == null) {
				continue;
			}
			CostMonitoringAssessment a = CostMonitoringAssessment.of(snapshot, chart);
			if (a.act() == null || a.fluct() == null) {
				continue;
			}
			String name = fr.div() + " " + fr.cost();
			// Quy tắc vượt giống FE (số gốc)
			boolean overFluct = CostMonitoringAssessment.exceeds(a.act(), a.fluct());
			boolean overFc = CostMonitoringAssessment.exceeds(a.act(), a.fc());
			if (overFluct) {
				overNames.add(name);
			} else if (a.estimateWillExceed()) {
				forecastOver++;
			}
			String nearly = CmText.nearlyUsedUp(a, lang);
			if (nearly != null) {
				nearlyNames.add(name + " (" + nearly + ")");
			}
			lines++;

			if (single) {
				sb.append(overFluct || overFc ? t(lang, "**Rồi.** ", "**Yes.** ") : t(lang, "**Chưa.** ", "**Not yet.** "));
			}
			sb.append(single ? "**" + name + "**" : "- **" + name + "**")
					.append(t(lang, " – thực tế đến nay: Actual ", " – actual to date: Actual ")).append(k1(a.act()))
					.append("; ").append(CmText.versus("FC+Inven", CmText.subR1(a.act(), a.fluct()), null, lang));
			if (a.fc() != null) {
				sb.append("; ").append(CmText.versus("FC", CmText.subR1(a.act(), a.fc()), null, lang));
			}
			if (single && nearly != null) {
				sb.append(t(lang, " – **gần hết FC+Inven**: ", " – **FC+Inven nearly used up**: ")).append(nearly);
			}
			sb.append('\n');
			sb.append(single ? "" : "  ").append(t(lang, "**Dự báo:** ", "**Forecast:** "))
					.append(CmText.estimateBrief(a, lang));
			// Chưa vượt thực tế nhưng dự báo vượt: ngày dự kiến vượt (1303 ext-109)
			String cross = overFluct || !a.estimateWillExceed() ? null : CmText.estimateCrossText(chart, lang);
			if (cross != null) {
				sb.append(t(lang, "; dự kiến vượt FC+Inven từ ", "; expected to exceed FC+Inven from ")).append(cross);
			}
			sb.append('\n');
		}

		if (lines == 0) {
			return null;
		}

		// Nhiều khung: câu kết luận trước danh sách (1303 ext-91 chỉ có danh sách 6 khung)
		if (!single) {
			String head = overNames.isEmpty()
					? t(lang, "**Chưa khung nào vượt FC+Inven thực tế** (Actual ≤ FC+Inven ở " + lines + "/" + lines + " khung)",
					"**No frame is above FC+Inven in actual spending** (Actual ≤ FC+Inven in " + lines + "/" + lines + " frames)")
					: t(lang, "**" + overNames.size() + "/" + lines + " khung đã vượt FC+Inven thực tế:** ",
					"**" + overNames.size() + "/" + lines + " frame(s) already above FC+Inven:** ") + String.join(", ", overNames);
			if (forecastOver > 0) {
				head += t(lang, "; " + forecastOver + " khung khác chưa vượt nhưng dự báo cuối tháng vượt.",
						"; " + forecastOver + " other frame(s) not above yet but forecast to exceed at month-end.");
			} else {
				head += ".";
			}
			if (!nearlyNames.isEmpty()) {
				head += " " + CmText.nearlyUsedUpWarning(nearlyNames, lang);
			}
			sb.insert(0, head + "\n\n");
		}

		sb.append('\n').append(footer(snapshot, lang));
		CostMonitoringFocus first = frames.get(0);
		String name = first.div() + " " + first.cost();
		return new Answer(sb.toString().trim(), List.of(
				t(lang, "Vì sao " + name + " dự báo vượt?", "Why is " + name + " forecast to exceed?"),
				t(lang, "Mỗi ngày còn lại " + name + " được chi tối đa bao nhiêu?", "How much can " + name + " spend per day?")));
	}

	// =========================================================
	// NGÀY ĐỘT BIẾN TRONG THÁNG
	// Mỗi ngày có chi so với TB các ngày có chi KHÁC của khung: đột biến khi ≥ SPIKE_RATIO lần và ≥ SPIKE_MIN_K
	// (cùng ngưỡng anomaly_today). Không có -> nêu ngày cao nhất và bội số so với TB.
	// =========================================================

	private Answer spikeDays(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> frames, String lang) {

		StringBuilder sb = new StringBuilder();
		int lines = 0;
		int spikeFrames = 0;
		CostMonitoringFocus firstSpike = null;

		for (CostMonitoringFocus fr : frames) {
			CostChartDto chart = snapshot.find(fr.div(), fr.cost());
			if (chart == null) {
				continue;
			}
			List<Daily> spending = new ArrayList<>(dailies(snapshot, chart));
			spending.removeIf(d -> d.amount() == null || Math.round(d.amount() * 10) <= 0);
			if (spending.size() < 2) {
				continue;
			}
			double total = spending.stream().mapToDouble(Daily::amount).sum();
			List<String> spikes = new ArrayList<>();
			Daily top = null;
			double topRatio = 0;
			double topAvg = 0;
			for (Daily d : spending) {
				double avg = (total - d.amount()) / (spending.size() - 1);
				double ratio = avg > 0 ? d.amount() / avg : 0;
				if (top == null || d.rankValue() > top.rankValue()) {
					top = d;
					topRatio = ratio;
					topAvg = avg;
				}
				if (avg > 0 && d.amount() >= SPIKE_MIN_K && ratio >= SPIKE_RATIO) {
					spikes.add(dayLabel(d.date(), lang) + " **" + k1(d.amount()) + "** ("
							+ String.format(Locale.ROOT, "%.1f", ratio) + t(lang, " lần TB ", "× avg ") + k1(CmText.r1(avg)) + ")");
				}
			}
			String name = fr.div() + " " + fr.cost();
			lines++;
			if (!spikes.isEmpty()) {
				spikeFrames++;
				if (firstSpike == null) {
					firstSpike = fr;
				}
				sb.append("- **").append(name).append("**: ").append(String.join("; ", spikes)).append('\n');
			} else {
				sb.append("- ").append(name).append(t(lang, ": không có ngày đột biến; cao nhất ", ": no spike; highest "))
						.append(dayLabel(top.date(), lang)).append(' ').append(k1(top.amount())).append(" (")
						// làm tròn xuống: 1.94 lần không hiện "2.0 lần" khi ngưỡng là ≥ 2 (test ext-54)
						.append(String.format(Locale.ROOT, "%.1f", Math.floor(topRatio * 10) / 10))
						.append(t(lang, " lần TB ", "× avg "))
						.append(k1(CmText.r1(topAvg))).append(")\n");
			}
		}

		if (lines == 0) {
			return null;
		}

		// 1 khung: không ghi "1/1 khung" (test 2026-11-11 ext-54)
		String head = spikeFrames == 0
				? t(lang, "**Không có ngày chi đột biến**", "**No spending spike**")
				: lines == 1
				? t(lang, "**Có ngày chi đột biến:**", "**Spending spike found:**")
				: t(lang, "**Có ngày chi đột biến ở " + spikeFrames + "/" + lines + " khung:**",
				"**Spending spikes in " + spikeFrames + "/" + lines + " frame(s):**");

		String text = head + "\n" + sb + "\n_" + t(lang, "Đột biến: chi trong ngày ≥ ", "Spike: daily spending ≥ ")
				+ String.format(Locale.ROOT, "%.0f", SPIKE_RATIO)
				+ t(lang, " lần TB các ngày có chi khác và ≥ ", "× the average of other spending days and ≥ ")
				+ String.format(Locale.ROOT, "%.1f", SPIKE_MIN_K) + " K$. "
				+ t(lang, "Số liệu tháng ", "Data for month ") + snapshot.month()
				+ t(lang, ", actual đến ngày ", ", actual up to day ") + snapshot.d() + "._";

		CostMonitoringFocus focus = firstSpike != null ? firstSpike : frames.get(0);
		String name = focus.div() + " " + focus.cost();
		return new Answer(text.trim(), List.of(
				t(lang, "Ngày nào " + name + " chi nhiều nhất?", "Which day did " + name + " spend the most?"),
				t(lang, "Vật tư nào chi nhiều nhất ở " + name + "?", "Which items cost the most in " + name + "?")));
	}

	// =========================================================
	// CHI THEO TUẦN ("tuần này / tuần trước chi bao nhiêu")
	// Tuần = Thứ Hai -> Chủ nhật theo hôm nay (test 2026-11-10 ext-26: LLM lấy 01/11–07/11 cho "tuần này"
	// khi hôm nay là 10/11). Cộng chi trong ngày (dailies) trong tuần, chỉ phần nằm trong tháng đang xem và đã có số.
	// =========================================================

	private Answer weekSpend(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> frames, boolean lastWeek,
							 String lang) {

		LocalDate monday = loader.today().with(java.time.DayOfWeek.MONDAY).minusWeeks(lastWeek ? 1 : 0);
		LocalDate sunday = monday.plusDays(6);
		LocalDate monthStart = snapshot.month().atDay(1);
		LocalDate monthEnd = snapshot.month().atEndOfMonth();
		LocalDate from = monday.isBefore(monthStart) ? monthStart : monday;
		LocalDate to = sunday.isAfter(monthEnd) ? monthEnd : sunday;

		if (to.isBefore(from)) {
			return null;
		}

		String label = lastWeek ? t(lang, "Tuần trước", "Last week") : t(lang, "Tuần này", "This week");
		StringBuilder sb = new StringBuilder();
		sb.append("**").append(label).append("** (").append(dayLabel(monday, lang)).append(" – ")
				.append(dayLabel(sunday, lang)).append("):\n");

		int lines = 0;
		for (CostMonitoringFocus fr : frames) {
			CostChartDto chart = snapshot.find(fr.div(), fr.cost());
			if (chart == null) {
				continue;
			}
			double sum = 0;
			LocalDate lastDay = null;
			for (Daily d : dailies(snapshot, chart)) {
				if (!d.date().isBefore(from) && !d.date().isAfter(to) && d.amount() != null) {
					sum += d.amount();
					lastDay = d.date();
				}
			}
			String name = fr.div() + " " + fr.cost();
			lines++;
			if (lastDay == null) {
				sb.append("- ").append(name).append(": ").append(t(lang, "chưa có số", "no data yet"))
						.append("RM".equals(fr.cost()) ? t(lang, " (RM ghi nhận chậm 1 ngày)", " (RM lags 1 day)") : "")
						.append('\n');
				continue;
			}
			sb.append("- ").append(name).append(": **").append(k1(sum)).append("** (")
					.append(ddmm(from)).append("–").append(ddmm(lastDay)).append(")\n");
		}

		if (lines == 0) {
			return null;
		}

		sb.append('\n').append('_');
		if (monday.isBefore(monthStart)) {
			sb.append(t(lang, "Chỉ tính các ngày thuộc tháng " + snapshot.month() + ". ",
					"Only days in month " + snapshot.month() + " are counted. "));
		}
		sb.append(t(lang, "Tuần tính từ Thứ Hai đến Chủ nhật; cộng chi trong ngày đã có số. ",
						"Week = Monday to Sunday; sum of daily spending with data. "))
				.append(t(lang, "Số liệu tháng ", "Data for month ")).append(snapshot.month())
				.append(t(lang, ", actual đến ngày ", ", actual up to day ")).append(snapshot.d()).append("._");

		CostMonitoringFocus first = frames.get(0);
		String name = first.div() + " " + first.cost();
		return new Answer(sb.toString().trim(), List.of(
				t(lang, "Ngày nào " + name + " chi nhiều nhất?", "Which day did " + name + " spend the most?"),
				t(lang, lastWeek ? "Tuần này " + name + " chi bao nhiêu?" : "Tuần trước " + name + " chi bao nhiêu?",
						lastWeek ? "How much did " + name + " spend this week?" : "How much did " + name + " spend last week?")));
	}

	private Answer daySpend(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> frames, LocalDate day,
							String lang) {

		boolean single = frames.size() == 1;
		List<String> lines = new ArrayList<>();
		int withSpend = 0;
		int withData = 0;
		String singleText = null;

		for (CostMonitoringFocus fr : frames) {

			CostChartDto chart = snapshot.find(fr.div(), fr.cost());

			if (chart == null) {
				continue;
			}

			String name = fr.div() + " " + fr.cost();
			int last = snapshot.lastActualDay(chart);
			Double amount = dayAmount(snapshot, chart, day);
			String value;

			if (last < day.getDayOfMonth() || amount == null) {
				value = t(lang, "chưa có số", "no data yet")
						+ ("RM".equals(fr.cost()) ? t(lang, " (RM ghi nhận chậm 1 ngày)", " (RM lags 1 day)") : "");
			} else {
				withData++;
				if (Math.round(amount * 10) == 0) {
					value = t(lang, "0.0 K$ (không phát sinh)", "0.0 K$ (no spending)");
				} else {
					withSpend++;
					value = "**" + k1(amount) + "**";
					Double avg = averageSpendingDay(snapshot, chart, day);
					if (avg != null) {
						// TB không gồm ngày đang xét -> ghi rõ "các ngày khác" (1303: GUIDE T&SL ghi TB 3.4 / 3.2 / 3.3 ở 3 câu)
					value += t(lang, " (TB các ngày có chi khác ", " (avg of other spending days ") + k1(avg) + ")";
					}
				}
			}

			lines.add("- " + name + ": " + value);

			if (single) {
				singleText = t(lang, "Ngày **", "On **") + dayLabel(day, lang) + t(lang, "** **", "** **")
						+ name + t(lang, "** chi: ", "** spent: ") + value + ".";
			}
		}

		if (lines.isEmpty()) {
			return null;
		}

		StringBuilder sb = new StringBuilder();

		if (single) {
			sb.append(singleText).append('\n');
		} else {
			sb.append(t(lang, "Chi phí ngày **", "Spending on **")).append(dayLabel(day, lang)).append("**: ");
			if (withData == 0) {
				sb.append(t(lang, "chưa có số ở các khung.", "no data yet in any frame."));
			} else if (withSpend == 0) {
				sb.append(t(lang, "**không phát sinh** ở các khung đã có số.", "**no spending** in frames with data."));
			} else {
				sb.append(t(lang, "có phát sinh ở " + withSpend + "/" + lines.size() + " khung.",
						"spending in " + withSpend + "/" + lines.size() + " frames."));
			}
			sb.append('\n');
			lines.forEach(l -> sb.append(l).append('\n'));
		}

		sb.append('\n').append(footer(snapshot, lang));

		CostMonitoringFocus first = frames.get(0);
		String name = first.div() + " " + first.cost();
		List<String> suggestions = List.of(
				t(lang, "Vật tư nào chi nhiều nhất ở " + name + "?", "Which items cost the most in " + name + "?"),
				t(lang, "Có gì bất thường trong tháng này?", "Anything unusual this month?"));

		return new Answer(sb.toString().trim(), suggestions);
	}

	// Trung bình các ngày có chi trong tháng (không gồm ngày đang xét); không có -> null
	private static Double averageSpendingDay(CostMonitoringSnapshot snapshot, CostChartDto chart, LocalDate exclude) {
		double sum = 0;
		int count = 0;
		for (Daily d : dailies(snapshot, chart)) {
			if (!d.date().equals(exclude) && d.amount() != null && Math.round(d.amount() * 10) > 0) {
				sum += d.amount();
				count++;
			}
		}
		return count > 0 ? CmText.r1(sum / count) : null;
	}


	// =========================================================
	// THÁNG CÒN MẤY NGÀY (audit 2026-11-10: qua LLM 28 s)
	// =========================================================

	private Answer remainingDays(CostMonitoringSnapshot snapshot, String lang) {

		LocalDate today = loader.today();

		if (!YearMonth.from(today).equals(snapshot.month())) {
			return null;
		}

		LocalDate end = snapshot.month().atEndOfMonth();
		int after = end.getDayOfMonth() - today.getDayOfMonth();
		Double work = workDays(today, end);

		StringBuilder sb = new StringBuilder();
		sb.append(t(lang, "Tháng ", "Month ")).append(snapshot.month())
				.append(t(lang, " có ", " has ")).append(snapshot.n())
				.append(t(lang, " ngày. Hôm nay **", " days. Today is **")).append(dayLabel(today, lang))
				.append(t(lang, "**, còn **", "**, **")).append(after)
				.append(t(lang, " ngày** sau hôm nay (", " days** left after today ("))
				.append(after + 1).append(t(lang, " ngày nếu tính cả hôm nay)", " including today)"));
		if (work != null) {
			sb.append(t(lang, "; trong đó ", "; ")).append(qty(work))
					.append(t(lang, " ngày nhà máy làm việc (từ hôm nay, theo lịch WD_All)",
							" factory working days (from today, WD_All calendar)"));
		}
		sb.append(".\n\n").append(footer(snapshot, lang));

		return new Answer(sb.toString(), List.of(
				t(lang, "Mỗi ngày còn lại được chi tối đa bao nhiêu để không vượt target?",
						"How much can we spend per remaining day to stay within target?"),
				t(lang, "Tháng này có khung nào dự báo vượt FC+Inven?", "Which frames are forecast to exceed FC+Inven?")));
	}


	// =========================================================
	// CHÀO HỎI
	// =========================================================

	private static Answer greeting(String lang) {

		List<String> samples = List.of(
				t(lang, "Tháng này có khung nào dự báo vượt FC+Inven?", "Which frames are forecast to exceed FC+Inven this month?"),
				t(lang, "Top vật tư PRESS T&SL", "Top items in PRESS T&SL"),
				t(lang, "Hôm qua có gì bất thường không?", "Anything unusual yesterday?"));

		StringBuilder sb = new StringBuilder(t(lang,
				"Xin chào! Mình hỗ trợ xem chi phí OT / T&SL / RM (Actual, FC, FC+Inven, PL) trên màn hình này. Bạn có thể hỏi:",
				"Hello! I can help with OT / T&SL / RM costs (Actual, FC, FC+Inven, PL) on this screen. You can ask:"))
				.append('\n');
		samples.forEach(s -> sb.append("- ").append(s).append('\n'));

		return new Answer(sb.toString().trim(), samples);
	}


	// =========================================================
	// MÃ VẬT TƯ CHUNG GIỮA CÁC KHUNG (audit 2026-11-10: LLM tự so 2 danh sách top 5, dễ bịa)
	// Chỉ xét top COMMON_TOP_N vật tư (theo tổng chi) của mỗi khung.
	// =========================================================

	// "So sánh vật tư X với Y": top 5 vật tư theo tổng chi của từng khung (cùng template top_item 1 khung) rồi mã chung.
	// Không tự kết luận khung nào "tốt hơn" (2 khung khác target / sản phẩm).
	private Answer itemCompare(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> frames, String lang) {

		List<String> parts = new ArrayList<>();
		List<String> heads = new ArrayList<>();

		for (CostMonitoringFocus fr : frames) {
			Answer one = topItem(snapshot, List.of(fr), false, null, TOP_ITEMS_ONE, lang);
			if (one == null) {
				return null;
			}
			String head = topItemHead(snapshot, fr, lang);
			if (head != null) {
				heads.add(head);
			}
			// Bỏ footer "_Chỉ chi phí trực tiếp…_" của từng khung, ghi 1 footer chung ở cuối
			parts.add(one.text().replaceAll("\\n\\n_[^\\n]*_$", "").trim());
		}

		// Câu chốt ở đầu: vật tư tốn tiền nhất của từng khung (test 2026-12-16: 2 danh sách dài, không có kết luận)
		if (heads.size() == frames.size()) {
			parts.add(0, t(lang, "Vật tư tốn tiền nhất: ", "Top item by spending: ") + String.join("; ", heads) + ".");
		}

		Answer common = commonItems(snapshot, frames, lang);
		if (common != null) {
			parts.add(t(lang, "**Mã chung:** ", "**Common codes:** ") + common.text());
		} else {
			parts.add("_" + t(lang, "Chỉ chi phí trực tiếp, chưa gồm phân bổ F2/HT2/HT-G.",
					"Direct cost only, excludes F2/HT2/HT-G allocation.") + "_");
		}

		String first = frames.get(0).div() + " " + frames.get(0).cost();
		return new Answer(String.join("\n\n", parts), List.of(
				t(lang, "So sánh " + String.join(" và ", frames.stream().map(fr -> fr.div() + " " + fr.cost()).toList()),
						"Compare " + String.join(" and ", frames.stream().map(fr -> fr.div() + " " + fr.cost()).toList())),
				t(lang, "Vật tư nào tăng so với tháng trước ở " + first + "?", "Which items increased vs last month in " + first + "?")));
	}

	// "PRESS T&SL là **G.W. … (T0026400)** 5.65 K$": cùng truy vấn với topItem 1 khung (lấy từ cache)
	private String topItemHead(CostMonitoringSnapshot snapshot, CostMonitoringFocus fr, String lang) {

		LocalDate[] r = range(snapshot, fr.cost(), null);

		return r == null ? null : repository.findTopItems(fr.cost(), r[0], r[1],
						CostMonitoringSnapshot.DIV_COST_CENTERS.get(fr.div()), TOP_ITEMS_ONE)
				.stream()
				.filter(i -> i.amountK() != null && i.amountK() > 0)
				.findFirst()
				.map(i -> fr.div() + " " + fr.cost() + t(lang, " là **", " is **")
						+ CmText.itemLabel(i.code(), i.name(), lang) + "** " + k2(i.amountK()))
				.orElse(null);
	}

	private Answer commonItems(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> frames, String lang) {

		List<Map<String, CostTopItemDto>> perFrameItems = perFrame(frames, fr -> {
			LocalDate[] r = range(snapshot, fr.cost(), null);
			Map<String, CostTopItemDto> byCode = new java.util.LinkedHashMap<>();
			if (r != null) {
				repository.findTopItems(fr.cost(), r[0], r[1],
								CostMonitoringSnapshot.DIV_COST_CENTERS.get(fr.div()), COMMON_TOP_N)
						.stream()
						.filter(i -> i.code() != null && !i.code().isBlank() && i.amountK() != null && i.amountK() > 0)
						.forEach(i -> byCode.putIfAbsent(i.code().trim(), i));
			}
			return byCode;
		});

		if (perFrameItems.stream().anyMatch(Map::isEmpty)) {
			return null;
		}

		Set<String> common = new LinkedHashSet<>(perFrameItems.get(0).keySet());
		perFrameItems.forEach(m -> common.retainAll(m.keySet()));

		String names = String.join(t(lang, " và ", " and "),
				frames.stream().map(fr -> fr.div() + " " + fr.cost()).toList());
		StringBuilder sb = new StringBuilder();

		if (common.isEmpty()) {
			sb.append(t(lang, "Không có mã vật tư nào xuất hiện ở cả ", "No item code appears in both "))
					.append(names).append(t(lang, " (trong top " + COMMON_TOP_N + " vật tư mỗi khung).",
							" (within the top " + COMMON_TOP_N + " items of each frame)."));
		} else {
			List<String> sorted = common.stream()
					.sorted(Comparator.comparing((String c) -> perFrameItems.stream()
							.mapToDouble(m -> m.get(c).amountK()).sum()).reversed())
					.toList();

			sb.append(t(lang, "Có **" + common.size() + "** mã vật tư xuất hiện ở cả ",
							"**" + common.size() + "** item code(s) appear in both "))
					.append(names).append(t(lang, " (trong top " + COMMON_TOP_N + " mỗi khung):",
							" (within the top " + COMMON_TOP_N + " of each frame):")).append('\n');

			for (String code : sorted.subList(0, Math.min(sorted.size(), COMMON_MAX_LINES))) {
				CostTopItemDto first = perFrameItems.get(0).get(code);
				sb.append("- **").append(CmText.itemLabel(first.code(), first.name(), lang)).append("**: ");
				List<String> parts = new ArrayList<>();
				for (int i = 0; i < frames.size(); i++) {
					parts.add(frames.get(i).div() + " " + frames.get(i).cost() + " "
							+ k2(perFrameItems.get(i).get(code).amountK()));
				}
				sb.append(String.join("; ", parts)).append('\n');
			}
			if (sorted.size() > COMMON_MAX_LINES) {
				sb.append(t(lang, "- … và " + (sorted.size() - COMMON_MAX_LINES) + " mã khác",
						"- … and " + (sorted.size() - COMMON_MAX_LINES) + " more")).append('\n');
			}
		}

		sb.append('\n').append('_').append(t(lang,
				"Chỉ xét top " + COMMON_TOP_N + " vật tư theo tổng chi của mỗi khung; chỉ chi phí trực tiếp.",
				"Only the top " + COMMON_TOP_N + " items by spending per frame; direct cost only.")).append('_');

		return new Answer(sb.toString().trim(), List.of(
				t(lang, "Top vật tư " + frames.get(0).div() + " " + frames.get(0).cost(),
						"Top items in " + frames.get(0).div() + " " + frames.get(0).cost())));
	}


	// =========================================================
	// SO VỚI THÁNG TRƯỚC (1 khung) – cùng cách tính ComparePreviousMonthTool, render cho người đọc
	// (test 2026-11-10 seed-17: LLM trả "không có dữ liệu" và nhắc tên tool)
	// =========================================================

	private Answer previousMonth(CostMonitoringSnapshot current, CostMonitoringFocus fr, String lang) {

		CostChartDto cur = current.find(fr.div(), fr.cost());

		if (cur == null) {
			return null;
		}

		CostMonitoringSnapshot previous = loader.load(current.month().minusMonths(1).toString(), null);
		CostChartDto prev = previous.find(fr.div(), fr.cost());
		String name = fr.div() + " " + fr.cost();

		if (prev == null) {
			return new Answer(t(lang,
					"Không có dữ liệu tháng " + previous.month() + " của " + name + " để so sánh.",
					"No data for " + previous.month() + " in " + name + " to compare."), List.of());
		}

		int last = current.lastActualDay(cur);
		int d = last > 0 ? Math.min(last, current.d()) : current.d();
		int prevDay = Math.min(d, previous.n());

		Double curAct = current.actAt(cur, d);
		Double prevAct = previous.actAt(prev, prevDay);
		Double curFluct = CostMonitoringSnapshot.fluct(cur);
		Double prevFluct = CostMonitoringSnapshot.fluct(prev);
		Double actDiff = CmText.subR1(curAct, prevAct);
		Double prevActR = CmText.r1(prevAct);
		Double actPct = actDiff == null || prevActR == null || prevActR == 0 ? null : actDiff / prevActR * 100;

		StringBuilder sb = new StringBuilder();
		sb.append("**").append(name).append("** ").append(current.month())
				.append(t(lang, " so với tháng trước ", " vs previous month ")).append(previous.month()).append(":\n");

		// Kỳ so sánh ghi rõ ngày 2 tháng (audit 2026-11-17: LLM ghi "hôm nay (16/11) vs 10/10")
		sb.append(t(lang, "- Kỳ so sánh: ", "- Compared period: "))
				.append(ComparePreviousMonthTool.period(current, d, previous, prevDay));
		if (last > 0 && last < current.d()) {
			sb.append(t(lang, " (" + fr.cost() + " mới có số đến ", " (" + fr.cost() + " has data up to "))
					.append(String.format(Locale.ROOT, "%02d/%02d", d, current.month().getMonthValue())).append(')');
		}
		sb.append('\n');

		String noActual = t(lang, "chưa có số", "no data");
		sb.append(t(lang, "- Actual cùng kỳ: **", "- Actual same period: **"))
				.append(curAct == null ? noActual : k1(curAct)).append("**").append(t(lang, " so với ", " vs "))
				.append(prevAct == null ? noActual : k1(prevAct));
		if (actDiff != null) {
			sb.append(" → ").append(CmText.signedK(actDiff))
					.append(actPct == null ? "" : " (" + CmText.signedPct1(actPct) + ")")
					.append(actDiff > 0 ? t(lang, ", tháng này chi nhiều hơn", ", higher this month")
							: actDiff < 0 ? t(lang, ", tháng này chi ít hơn", ", lower this month") : t(lang, ", bằng nhau", ", equal"));
		}
		sb.append('\n');

		sb.append("- FC: **").append(k1(cur.fcTgt())).append("**").append(t(lang, " so với ", " vs ")).append(k1(prev.fcTgt()))
				.append(" → ").append(CmText.signedK(CmText.subR1(cur.fcTgt(), prev.fcTgt()))).append('\n');
		sb.append("- FC+Inven: **").append(k1(curFluct)).append("**").append(t(lang, " so với ", " vs ")).append(k1(prevFluct))
				.append(" → ").append(CmText.signedK(CmText.subR1(curFluct, prevFluct)));
		Double fluctDiff = CmText.subR1(curFluct, prevFluct);
		if (fluctDiff != null && fluctDiff != 0) {
			sb.append(fluctDiff > 0 ? t(lang, " (target được nâng)", " (target raised)") : t(lang, " (target bị hạ)", " (target cut)"));
		}
		sb.append('\n');

		sb.append(t(lang, "- Actual cả tháng trước: ", "- Previous month full Actual: "))
				.append(prev.actMtdLatest() == null ? noActual : k1(prev.actMtdLatest()));
		Double prevResult = CmText.subR1(prev.actMtdLatest(), prevFluct);
		if (prevResult != null) {
			sb.append(" (").append(CmText.versus("FC+Inven", prevResult, null, lang)).append(')');
		}
		sb.append('\n');

		sb.append('\n').append(footer(current, lang));

		return new Answer(sb.toString().trim(), List.of(
				t(lang, "Vật tư nào làm " + name + " tăng so với tháng trước?", "Which items drove " + name + " up vs last month?"),
				t(lang, "Cuối tháng " + name + " có vượt không?", "Will " + name + " exceed by month-end?")));
	}


	// =========================================================
	// XU HƯỚNG CHI THEO NGÀY (1 khung) – % đã dùng so với % ngày làm việc đã qua, tốc độ chi, ngày cao / thấp nhất
	// (test 2026-11-10 seed-33: LLM mô tả sai "Fluct theo tiến độ tăng liên tục", trộn số dự báo)
	// =========================================================

	private Answer trend(CostMonitoringSnapshot snapshot, CostMonitoringFocus fr, String lang) {

		CostChartDto chart = snapshot.find(fr.div(), fr.cost());

		if (chart == null) {
			return null;
		}

		CostMonitoringAssessment a = CostMonitoringAssessment.of(snapshot, chart);
		String name = fr.div() + " " + fr.cost();

		if (a.act() == null || a.fluct() == null || a.fluct() == 0) {
			return new Answer(t(lang, name + " chưa có Actual tháng này.", name + " has no Actual this month yet."), List.of());
		}

		int actDay = Math.max(1, snapshot.lastActualDay(chart));
		Double usedPct = a.usedPct();
		double timePct = snapshot.elapsedShare(actDay) * 100;
		List<Daily> days = new ArrayList<>(dailies(snapshot, chart));
		days.removeIf(x -> x.amount() == null);
		List<Daily> spending = days.stream().filter(x -> Math.round(x.amount() * 10) > 0).toList();

		StringBuilder sb = new StringBuilder();
		sb.append(t(lang, "Xu hướng chi **", "Spending trend of **")).append(name).append("** ")
				.append(t(lang, "đến ngày ", "up to day ")).append(actDay).append(":\n");

		sb.append(t(lang, "- Đã dùng **", "- Used **")).append(CmText.pct1(usedPct)).append(" FC+Inven** (")
				.append(k1(a.act())).append(" / ").append(k1(a.fluct())).append(t(lang, ") sau ", ") after "))
				.append(CmText.pct1(timePct)).append(t(lang, " số ngày làm việc → ", " of working days → "));
		if (a.excessVsPace() != null) {
			sb.append(CmText.signedK(a.excessVsPace(), t(lang, "chi nhanh hơn tiến độ", "ahead of pace"),
					t(lang, "chi chậm hơn tiến độ", "behind pace")));
		}
		sb.append('\n');

		if (a.currentRate() != null) {
			sb.append(t(lang, "- Tốc độ chi hiện tại **", "- Current rate **")).append(CmText.rate(a.currentRate(), lang)).append("**");
			if (a.targetRate() != null) {
				sb.append(t(lang, " so với nhịp FC+Inven ", " vs FC+Inven pace ")).append(CmText.rate(a.targetRate(), lang));
			}
			sb.append('\n');
		}

		if (!spending.isEmpty()) {
			Daily max = spending.stream().max(Comparator.comparingDouble(Daily::rankValue)).get();
			Daily min = spending.stream().min(Comparator.comparingDouble(Daily::rankValue)).get();
			sb.append(t(lang, "- Ngày chi cao nhất ", "- Highest day ")).append(dayLabel(max.date(), lang)).append(" **")
					.append(k1(max.amount())).append("**");
			if (spending.size() > 1) {
				sb.append(t(lang, "; thấp nhất (có chi) ", "; lowest (with spending) ")).append(dayLabel(min.date(), lang))
						.append(' ').append(k1(min.amount()));
			}
			sb.append(t(lang, "; TB ngày có chi ", "; avg spending day "))
					.append(k1(spending.stream().mapToDouble(Daily::amount).sum() / spending.size()));
			long zero = days.size() - spending.size();
			if (zero > 0) {
				sb.append(t(lang, "; ", "; ")).append(zero).append(t(lang, " ngày không phát sinh", " day(s) with no spending"));
			}
			sb.append('\n');

			// Nửa đầu / nửa sau các ngày có chi: tăng / giảm / ổn định (chênh TB ≥ 20%)
			if (spending.size() >= 4) {
				int half = spending.size() / 2;
				double first = spending.subList(0, half).stream().mapToDouble(Daily::amount).average().orElse(0);
				double second = spending.subList(half, spending.size()).stream().mapToDouble(Daily::amount).average().orElse(0);
				String direction = first <= 0 ? "" : second >= first * 1.2 ? t(lang, "tăng dần", "rising")
						: second <= first * 0.8 ? t(lang, "giảm dần", "falling") : t(lang, "tương đối ổn định", "fairly stable");
				if (!direction.isEmpty()) {
					sb.append(t(lang, "- Nhịp chi theo ngày: **", "- Daily pattern: **")).append(direction).append("** (TB ")
							.append(t(lang, "nửa đầu ", "first half ")).append(k1(first))
							.append(t(lang, ", nửa sau ", ", second half ")).append(k1(second)).append(")\n");
				}
			}
		}

		sb.append(t(lang, "- Dự báo: ", "- Forecast: ")).append(CmText.estimateBrief(a, lang)).append('\n');

		sb.append('\n').append(footer(snapshot, lang));

		return new Answer(sb.toString().trim(), List.of(
				t(lang, "Ngày nào " + name + " chi nhiều nhất?", "Which day did " + name + " spend the most?"),
				t(lang, "Vì sao " + name + " dự báo vượt?", "Why is " + name + " forecast to exceed?")));
	}


	// Xu hướng 2–3 khung (test 2026-11-11 ext-89: "Xu hướng chi T&SL và RM của MOLD" qua LLM 101 s, mô tả sai Fluct):
	// ghép template từng khung, 1 footer chung
	private Answer trendMany(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> frames, String lang) {

		List<String> parts = new ArrayList<>();
		List<String> suggestions = List.of();

		for (CostMonitoringFocus fr : frames) {
			Answer one = trend(snapshot, fr, lang);
			if (one == null || one.text() == null) {
				continue;
			}
			String text = one.text();
			int cut = text.lastIndexOf("\n\n_");
			parts.add(cut > 0 ? text.substring(0, cut) : text);
			if (suggestions.isEmpty()) {
				suggestions = one.suggestions();
			}
		}

		if (parts.isEmpty()) {
			return null;
		}

		return new Answer(String.join("\n\n", parts) + "\n\n" + footer(snapshot, lang), suggestions);
	}


	// =========================================================
	// "KHI NÀO X VƯỢT FC": ngày đầu tiên SAU ngày có Actual cuối mà Estimate (MTD) > FC tháng (exceeds, số gốc).
	// FC cố định cả tháng (không điều chỉnh theo Ratio như Fluct) -> ngày vượt FC có thể khác ngày vượt Fluct.
	// =========================================================

	// pl = true: "Khi nào X vượt PL" – cùng cách tính, mốc là PL TGT tháng (cố định cả tháng như FC)
	private static Answer whenExceedFc(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> frames, boolean pl, String lang) {

		List<String> lines = new ArrayList<>();
		String first = null;
		String label = pl ? "PL" : "FC";

		for (CostMonitoringFocus fr : frames) {

			CostChartDto chart = snapshot.find(fr.div(), fr.cost());
			if (chart == null) {
				continue;
			}

			CostMonitoringAssessment a = CostMonitoringAssessment.of(snapshot, chart);
			String name = fr.div() + " " + fr.cost();
			Double fc = pl ? chart.plTgt() : chart.fcTgt();
			String text;

			if (a.act() == null || fc == null) {
				text = t(lang, "chưa có Actual / " + label, "no Actual / " + label + " yet");
			} else if (CostMonitoringAssessment.exceeds(a.act(), fc)) {
				text = t(lang, "**đã vượt " + label + " thực tế**: Actual ", "**already above " + label + "**: Actual ") + k1(a.act())
						+ " / " + label + " " + k1(fc) + " (" + CmText.signedK(CmText.subR1(a.act(), fc)) + ")";
			} else {
				LocalDate cross = fcCrossDay(chart, fc);
				Double overTarget = pl ? CmText.subR1(a.estimateEom(), fc) : a.estimateOverFc();
				String est = a.estimateEom() == null ? ""
						: t(lang, "; cuối tháng khoảng ", "; month-end about ") + k1(a.estimateEom()) + " ("
						+ CmText.versus(label, overTarget, null, lang) + ")";
				text = cross != null
						? t(lang, "dự kiến vượt " + label + " (" + k1(fc) + ") từ **", "expected to exceed " + label + " (" + k1(fc) + ") from **")
						+ dayLabel(cross, lang) + "**" + CmText.staleCrossNote(chart, cross, lang) + est
						: a.estimateEom() != null
						? t(lang, "dự kiến **không vượt** " + label + " (" + k1(fc) + ") trong tháng", "expected **not to exceed** "
						+ label + " (" + k1(fc) + ") this month") + est
						: t(lang, "chưa có Estimate", "no Estimate yet");
				String fluctCross = CmText.estimateCrossText(chart, lang);
				if (fluctCross != null) {
					text += t(lang, "; mốc FC+Inven: ", "; FC+Inven: ") + fluctCross;
				}
			}

			if (first == null) {
				first = name;
			}
			lines.add((frames.size() == 1 ? "**" + name + "** " : "- **" + name + "**: ") + text);
		}

		if (lines.isEmpty()) {
			return null;
		}

		String note = pl
				? t(lang,
				"Ngày dự kiến vượt PL = ngày đầu tiên Estimate (MTD) vượt PL Simu tháng; PL cố định cả tháng, còn FC+Inven đổi theo Ratio "
						+ "nên mốc PL và mốc FC+Inven có thể khác ngày. ",
				"Expected PL day = first day the Estimate (MTD) exceeds the monthly PL Simu; PL is fixed for the month while FC+Inven "
						+ "moves with the Ratio, so the two dates can differ. ")
				: t(lang,
				"Ngày dự kiến vượt FC = ngày đầu tiên Estimate (MTD) vượt FC tháng; FC cố định cả tháng, còn FC+Inven đổi theo Ratio "
						+ "nên 2 mốc có thể khác ngày. ",
				"Expected FC day = first day the Estimate (MTD) exceeds the monthly FC; FC is fixed for the month while FC+Inven "
						+ "moves with the Ratio, so the two dates can differ. ");
		String body = String.join("\n", lines) + "\n\n_" + note + footer(snapshot, lang).substring(1);

		return new Answer(body, List.of(
				t(lang, "Khi nào " + first + " vượt FC+Inven?", "When will " + first + " exceed FC+Inven?"),
				t(lang, "Vì sao " + first + " dự báo vượt?", "Why is " + first + " forecast to exceed?")));
	}

	// Ngày đầu tiên sau ngày có Actual cuối mà Estimate (MTD) > FC; Actual cuối đã vượt / không vượt -> null
	private static LocalDate fcCrossDay(CostChartDto chart, Double fc) {

		LocalDate lastAct = null;

		for (CostChartPointDto point : chart.points()) {
			if (point.actMtd() != null && point.date() != null && (lastAct == null || point.date().isAfter(lastAct))) {
				lastAct = point.date();
			}
		}

		if (lastAct == null) {
			return null;
		}

		LocalDate cross = null;

		for (CostChartPointDto point : chart.points()) {
			if (point.date() == null || !point.date().isAfter(lastAct) || point.estMtd() == null) {
				continue;
			}
			if (CostMonitoringAssessment.exceeds(point.estMtd(), fc) && (cross == null || point.date().isBefore(cross))) {
				cross = point.date();
			}
		}

		return cross;
	}


	// =========================================================
	// TỐC ĐỘ CHI TUẦN NÀY SO VỚI TUẦN TRƯỚC (K$ / ngày làm việc; không có lịch -> ngày lịch)
	// Tuần = Thứ Hai -> Chủ nhật theo hôm nay; chỉ ngày thuộc tháng đang xem và đã có số của CHÍNH khung.
	// =========================================================

	private Answer weekCompare(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> frames, String lang) {

		LocalDate thisMonday = loader.today().with(java.time.DayOfWeek.MONDAY);
		LocalDate lastMonday = thisMonday.minusWeeks(1);
		LocalDate monthStart = snapshot.month().atDay(1);

		record Span(LocalDate from, LocalDate to, double sum, double days, boolean work) {
		}

		List<String> lines = new ArrayList<>();
		boolean anyWork = false;
		int thisWeekDays = 0;
		String first = null;

		for (CostMonitoringFocus fr : frames) {

			CostChartDto chart = snapshot.find(fr.div(), fr.cost());
			if (chart == null) {
				continue;
			}

			List<Daily> days = dailies(snapshot, chart).stream().filter(d -> d.amount() != null).toList();
			if (days.isEmpty()) {
				continue;
			}
			LocalDate lastData = days.get(days.size() - 1).date();

			Span[] spans = new Span[2];
			LocalDate[] mondays = {thisMonday, lastMonday};

			for (int i = 0; i < 2; i++) {
				LocalDate from = mondays[i].isBefore(monthStart) ? monthStart : mondays[i];
				LocalDate end = mondays[i].plusDays(6);
				LocalDate to = end.isAfter(lastData) ? lastData : end;
				if (to.isBefore(from)) {
					continue;
				}
				double sum = 0;
				for (Daily d : days) {
					if (!d.date().isBefore(from) && !d.date().isAfter(to)) {
						sum += d.amount();
					}
				}
				Double work = workDays(from, to);
				boolean useWork = work != null && work > 0;
				double count = useWork ? work : java.time.temporal.ChronoUnit.DAYS.between(from, to) + 1;
				spans[i] = new Span(from, to, CmText.r1(sum), count, useWork);
			}

			String name = fr.div() + " " + fr.cost();
			if (first == null) {
				first = name;
			}

			if (spans[0] == null || spans[1] == null) {
				lines.add("- **" + name + "**: " + (spans[0] == null
						? t(lang, "tuần này chưa có số", "no data this week yet")
						+ ("RM".equals(fr.cost()) ? t(lang, " (RM ghi nhận chậm 1 ngày)", " (RM lags 1 day)") : "")
						: t(lang, "tuần trước không có số trong tháng này", "no data last week in this month")));
				continue;
			}

			anyWork |= spans[0].work() && spans[1].work();
			thisWeekDays = Math.max(thisWeekDays, (int) (java.time.temporal.ChronoUnit.DAYS.between(spans[0].from(), spans[0].to()) + 1));

			Double cur = CmText.r2(spans[0].sum() / spans[0].days());
			Double prev = CmText.r2(spans[1].sum() / spans[1].days());
			Double diff = CmText.r2(cur - prev);
			Double pct = prev != null && prev > 0 ? diff / prev * 100 : null;

			String verdict = Math.round(diff * 100) == 0 ? t(lang, "**tương đương**", "**about the same**")
					: diff < 0 ? t(lang, "**chậm hơn**", "**slower**") : t(lang, "**nhanh hơn**", "**faster**");

			lines.add("- **" + name + "**: " + t(lang, "tuần này ", "this week ") + "**" + CmText.rate(cur, lang) + "** ("
					+ k1(spans[0].sum()) + " / " + qty(spans[0].days()) + t(lang, " ngày, ", " days, ")
					+ ddmm(spans[0].from()) + "–" + ddmm(spans[0].to()) + t(lang, ") so với tuần trước ", ") vs last week ")
					+ CmText.rate(prev, lang) + " (" + k1(spans[1].sum()) + " / " + qty(spans[1].days())
					+ t(lang, " ngày, ", " days, ") + ddmm(spans[1].from()) + "–" + ddmm(spans[1].to()) + ") → " + verdict
					+ " " + (diff > 0 ? "+" : "") + String.format(Locale.ROOT, "%.2f", diff) + t(lang, " K$/ngày", " K$/day")
					+ (pct == null ? "" : " (" + CmText.signedPct1(pct) + ")"));
		}

		if (lines.isEmpty()) {
			return null;
		}

		StringBuilder sb = new StringBuilder(t(lang, "Tốc độ chi tuần này so với tuần trước (K$ / ngày",
				"Spending rate this week vs last week (K$ per ")).append(anyWork ? t(lang, " làm việc):", " working day):")
				: t(lang, "):", " day):")).append('\n');
		lines.forEach(l -> sb.append(l).append('\n'));
		sb.append('\n').append('_').append(t(lang, "Tuần này mới có " + thisWeekDays + " ngày số liệu nên chưa đủ tuần, chỉ so tốc độ "
								+ "trung bình. ",
						"This week has only " + thisWeekDays + " day(s) of data, so only the average rate is compared. "))
				.append(anyWork ? t(lang, "Ngày làm việc theo lịch nhà máy (WD_All). ", "Working days from the factory calendar (WD_All). ") : "")
				.append(footer(snapshot, lang).substring(1));

		return new Answer(sb.toString().trim(), List.of(
				t(lang, "Tuần trước " + first + " chi bao nhiêu?", "How much did " + first + " spend last week?"),
				t(lang, "Mỗi ngày còn lại " + first + " được chi tối đa bao nhiêu?", "How much can " + first + " spend per remaining day?")));
	}


	// =========================================================
	// GIÁ TRỊ HIỆN TẠI CỦA KHUNG (Actual, FC, Fluct, PL, % đã dùng) – "X tháng này bao nhiêu", "Fluct của X là bao nhiêu"
	// =========================================================

	/*
	 * "So với BP thì tháng này thế nào?": BP TGT tháng (cột bp của chart, cùng nguồn FC / PL) so với Actual đến nay và
	 * dự báo cuối tháng (Estimate). Không khung nào có BP -> nói rõ, không thay BP bằng FC.
	 * Test 2026-11-18 ext-112: LLM 46 s trả "không có dữ liệu BP" vì tool explain_variance không gửi BP.
	 */
	private Answer bpCompare(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> frames, String lang) {

		List<String> lines = new ArrayList<>();
		List<String> overBp = new ArrayList<>();
		int withBp = 0;

		for (CostMonitoringFocus fr : frames) {

			CostChartDto chart = snapshot.find(fr.div(), fr.cost());
			if (chart == null) {
				continue;
			}

			String name = fr.div() + " " + fr.cost();
			Double bp = chart.bp();
			if (bp == null || bp == 0) {
				lines.add("- **" + name + "**: " + t(lang, "chưa có BP", "no BP"));
				continue;
			}
			withBp++;

			CostMonitoringAssessment a = CostMonitoringAssessment.of(snapshot, chart);
			StringBuilder line = new StringBuilder("- **").append(name).append("**: BP ").append(k1(bp));
			if (a.act() != null) {
				line.append("; Actual ").append(k1(a.act())).append(" (")
						.append(CmText.pct1(CmText.r1(CmText.r1(a.act()) / CmText.r1(bp) * 100))).append(" BP)");
			}
			Double est = a.closed() ? a.act() : a.estimateEom();
			if (est != null) {
				Double gap = CmText.subR1(est, bp);
				line.append(a.closed() ? t(lang, "; kết quả tháng ", "; month result ") : t(lang, "; dự báo cuối tháng ", "; month-end forecast "))
						.append(k1(est)).append(" → ").append(CmText.versus("BP", gap, null, lang));
				if (CostMonitoringAssessment.exceeds(est, bp)) {
					overBp.add(name + " " + CmText.signedK(gap));
				}
			}
			lines.add(line.toString());
		}

		if (lines.isEmpty()) {
			return null;
		}

		StringBuilder sb = new StringBuilder();
		if (withBp == 0) {
			sb.append(t(lang, "Dữ liệu tháng " + snapshot.month() + " **chưa có BP TGT** cho các khung được hỏi, nên chưa so với BP được "
							+ "(không thay BP bằng FC). Có thể so với FC / FC+Inven / PL.",
					"Month " + snapshot.month() + " **has no BP TGT** for the asked frames, so it cannot be compared with BP "
							+ "(FC is not used as a substitute). FC / FC+Inven / PL are available."));
			return new Answer(sb.toString(), List.of(
					t(lang, "Tháng này có khung nào dự báo vượt FC+Inven?", "Which frames are forecast to exceed FC+Inven?")));
		}

		String basis = snapshot.monthClosed() ? t(lang, "kết quả tháng", "month result") : t(lang, "dự báo cuối tháng", "month-end forecast");
		sb.append(overBp.isEmpty()
						? t(lang, "Theo " + basis + ", **không khung nào vượt BP**.", "By " + basis + ", **no frame is above BP**.")
						: t(lang, "Theo " + basis + ", **" + overBp.size() + "/" + withBp + " khung vượt BP**: ",
						"By " + basis + ", **" + overBp.size() + "/" + withBp + " frame(s) above BP**: ") + String.join("; ", overBp) + ".")
				.append("\n\n").append(String.join("\n", lines)).append("\n\n_")
				.append(t(lang, "BP = BP TGT tháng (kế hoạch năm), cố định cả tháng; dự báo = Estimate cuối tháng. ",
						"BP = monthly BP TGT (annual plan), fixed for the month; forecast = month-end Estimate. "))
				.append(footer(snapshot, lang).substring(1));

		return new Answer(sb.toString(), List.of(
				t(lang, "Tháng này có khung nào dự báo vượt FC+Inven?", "Which frames are forecast to exceed FC+Inven?"),
				t(lang, "Bộ phận nào đáng lo nhất?", "Which division is the most concerning?")));
	}

	/*
	 * Target mỗi ngày làm việc = target tháng / số ngày làm việc (WD_Office, cùng lịch với target ngày của màn hình chi tiết),
	 * so với mức chi trung bình mỗi ngày làm việc. Màn hình chi tiết: target ngày = chênh lũy kế 2 ngày nên lệch khi Ratio đổi.
	 */
	private static Answer dailyTarget(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> frames, String lang) {

		// Không đọc được lịch nghỉ -> coi mọi ngày là ngày làm việc: gọi đúng là "ngày"
		boolean calendar = !snapshot.nonWorkingDays().isEmpty();
		String dayUnit = calendar ? t(lang, " ngày làm việc", " working days") : t(lang, " ngày", " days");
		int days = snapshot.workingDays();

		StringBuilder sb = new StringBuilder();

		for (CostMonitoringFocus fr : frames) {

			CostChartDto chart = snapshot.find(fr.div(), fr.cost());
			Double fluct = chart == null ? null : CmText.r1(CostMonitoringSnapshot.fluct(chart));

			if (fluct == null) {
				continue;
			}

			Double perDay = CmText.r2(fluct / days);

			sb.append("- ").append(t(lang, "Target mỗi ngày của **", "Daily target of **")).append(fr.div()).append(' ').append(fr.cost())
					.append("**: **").append(CmText.rate(perDay, lang)).append("** (FC+Inven ").append(k1(fluct)).append(" / ")
					.append(days).append(dayUnit).append(')');

			if (chart.fcTgt() != null) {
				sb.append(t(lang, "; tính theo FC: ", "; based on FC: ")).append(CmText.rate(CmText.r1(chart.fcTgt()) / days, lang));
			}

			int actDay = snapshot.lastActualDay(chart);
			int spentDays = snapshot.workingDaysTo(actDay);
			Double act = CmText.r1(chart.actMtdLatest());

			if (act != null && spentDays > 0) {
				Double spend = CmText.r2(act / spentDays);
				Double diff = CmText.r2(spend - perDay);
				sb.append(t(lang, ". Thực chi trung bình ", ". Actual average ")).append(CmText.rate(spend, lang))
						.append(" (").append(k1(act)).append(" / ").append(spentDays).append(dayUnit)
						.append(t(lang, ", đến ngày ", ", up to day ")).append(actDay).append(") → ")
						.append(diff == 0 ? t(lang, "bằng target", "equal to target")
								: (diff > 0 ? t(lang, "cao hơn target **+", "above target by **+")
								: t(lang, "thấp hơn target **-", "below target by **-")) + CmText.rate(Math.abs(diff), lang) + "**");
			}

			// TGT/ngày các ngày còn lại (số trên chart theo ngày của màn hình chi tiết): phần FC+Inven chưa dùng / ngày còn lại
			int left = snapshot.monthClosed() ? 0 : remainingWorkingDays(snapshot, chart);
			Double budget = CmText.subR1(fluct, act);
			if (left > 0 && budget != null) {
				sb.append(t(lang, ". **Các ngày còn lại: ", ". **Remaining days: "))
						.append(CmText.rate(Math.max(0, budget) / left, lang)).append("** (")
						.append(t(lang, "(FC+Inven − Actual) / " + left + dayUnit + " còn lại – TGT/ngày trên chart theo ngày",
								"(FC+Inven − Actual) / " + left + dayUnit + " left – TGT/day on the daily chart"))
						.append(budget <= 0 ? t(lang, "; đã vượt FC+Inven", "; already over FC+Inven") : "")
						.append(')');
			}
			sb.append('\n');
		}

		if (sb.isEmpty()) {
			return null;
		}

		sb.append('\n').append(t(lang,
						"_Target mỗi ngày = mức trung bình cả tháng; chi đúng \"các ngày còn lại\" thì cuối tháng chạm đúng FC+Inven. ",
						"_Daily target = monthly average; spending exactly the \"remaining days\" rate ends the month exactly on FC+Inven. "))
				.append(footer(snapshot, lang).substring(1));

		String name = frames.get(0).div() + " " + frames.get(0).cost();

		return new Answer(sb.toString().trim(), snapshot.monthClosed() ? List.of() : List.of(
				t(lang, "Mỗi ngày còn lại " + name + " được chi tối đa bao nhiêu?", "How much can " + name + " spend per day?"),
				t(lang, "Cuối tháng " + name + " có vượt không?", "Will " + name + " exceed by month-end?")));
	}

	/*
	 * "Chi theo TGT/ngày thì cuối tháng có vượt không":
	 *   TGT/ngày = (FC+Inven − Actual) / ngày làm việc còn lại của khung (≥ 0, như chart theo ngày của màn hình chi tiết)
	 *   -> cuối tháng = Actual + TGT/ngày × ngày còn lại = đúng FC+Inven (không vượt); đã vượt -> TGT/ngày = 0, vẫn vượt.
	 * Kèm: tốc độ đang chi phải giảm bao nhiêu, và nhịp chuẩn FC+Inven / tổng ngày làm việc vẫn vượt khi đã chi lố.
	 */
	private static Answer atDailyTarget(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> frames, String lang) {

		boolean calendar = !snapshot.nonWorkingDays().isEmpty();
		String dayUnit = calendar ? t(lang, " ngày làm việc", " working days") : t(lang, " ngày", " days");

		StringBuilder lines = new StringBuilder();
		int within = 0;
		int over = 0;
		CostMonitoringFocus worst = null;
		double worstCut = 0;

		for (CostMonitoringFocus fr : frames) {

			CostChartDto chart = snapshot.find(fr.div(), fr.cost());
			if (chart == null) {
				continue;
			}

			CostMonitoringAssessment a = CostMonitoringAssessment.of(snapshot, chart);
			Double fluct = CmText.r1(a.fluct());
			Double act = CmText.r1(a.act());
			int days = remainingWorkingDays(snapshot, chart);

			if (fluct == null || act == null || days <= 0) {
				continue;
			}

			Double left = CmText.subR1(fluct, act);
			String name = fr.div() + " " + fr.cost();
			lines.append("- **").append(name).append("**: ");

			if (left <= 0) {
				over++;
				lines.append(t(lang, "đã chi ", "already spent ")).append(k1(act)).append(" > FC+Inven ").append(k1(fluct))
						.append(t(lang, " → TGT/ngày = 0; dù không chi thêm, cuối tháng vẫn **vượt ",
								" → TGT/day = 0; even with no more spending the month **exceeds by "))
						.append(CmText.signedK(-left)).append("**\n");
				if (worst == null) {
					worst = fr;
				}
				continue;
			}

			within++;
			double perDay = left / days;
			lines.append(t(lang, "TGT/ngày **", "TGT/day **")).append(CmText.rate(perDay, lang)).append("** = (FC+Inven ")
					.append(k1(fluct)).append(" − Actual ").append(k1(act)).append(") / ").append(days).append(dayUnit)
					.append(t(lang, " còn lại → cuối tháng **= FC+Inven ", " left → month-end **= FC+Inven "))
					.append(k1(fluct)).append(t(lang, ", không vượt**", ", no overrun**"));

			Double fc = CmText.r1(a.fc());
			if (fc != null) {
				lines.append(t(lang, " (so với FC ", " (vs FC ")).append(k1(fc)).append(": ")
						.append(CmText.signedK(CmText.subR1(fluct, fc))).append(')');
			}

			Double rate = a.currentRate();
			if (rate != null && rate > 0) {
				lines.append(t(lang, ". Đang chi ", ". Currently ")).append(CmText.rate(rate, lang));
				if (rate > perDay) {
					double cut = (1 - perDay / rate) * 100;
					lines.append(t(lang, " → cần giảm **", " → cut **"))
							.append(CmText.rate(CmText.r2(CmText.r2(rate) - CmText.r2(perDay)), lang))
							.append("** (").append(CmText.pct0(cut)).append(')');
					if (cut > worstCut) {
						worstCut = cut;
						worst = fr;
					}
				} else {
					lines.append(t(lang, " → đã trong mức này", " → already within it"));
				}
			}

			// Nhịp chuẩn (FC+Inven / tổng ngày làm việc) cao hơn TGT/ngày = đã chi lố: chi theo nhịp chuẩn vẫn vượt
			Double standard = a.fluctDailyRate();
			if (standard != null && CmText.r2(standard) > CmText.r2(perDay)) {
				Double eom = CmText.r1(act + CmText.r2(standard) * days);
				Double gap = CmText.subR1(eom, fluct);
				if (gap != null && gap > 0) {
					lines.append(t(lang, ". Lưu ý: chi theo nhịp chuẩn ", ". Note: at the standard pace "))
							.append(CmText.rate(standard, lang))
							.append(t(lang, " (FC+Inven / " + snapshot.workingDays() + dayUnit + ") thì cuối tháng ",
									" (FC+Inven / " + snapshot.workingDays() + dayUnit + ") the month ends at "))
							.append(k1(eom)).append(t(lang, " → vẫn vượt ", " → still over by ")).append(CmText.signedK(gap))
							.append(t(lang, " vì đã chi lố trước đó", " because of earlier overspending"));
				}
			}
			lines.append('\n');
		}

		if (within + over == 0) {
			return null;
		}

		String header;
		if (over == 0) {
			header = t(lang,
					"Nếu từ nay mỗi ngày làm việc chi đúng **TGT/ngày** thì cuối tháng **không vượt FC+Inven** – chạm đúng FC+Inven:",
					"Spending exactly **TGT/day** each working day from now ends the month **within FC+Inven** – exactly on it:");
		} else if (within == 0) {
			header = t(lang,
					"Đã vượt FC+Inven nên **TGT/ngày = 0** – chi theo TGT/ngày cuối tháng **vẫn vượt**:",
					"Already above FC+Inven, so **TGT/day = 0** – the month **still exceeds**:");
		} else {
			header = t(lang,
					"Chi đúng **TGT/ngày** từ nay: khung còn ngân sách chạm đúng FC+Inven (không vượt), khung đã vượt thì vẫn vượt:",
					"Spending exactly **TGT/day** from now: frames with budget left end exactly on FC+Inven, frames already over stay over:");
		}

		StringBuilder sb = new StringBuilder(header).append('\n').append(lines).append('\n')
				.append(t(lang,
						"_TGT/ngày = (FC+Inven − Actual) / số ngày làm việc còn lại, giống TGT/ngày ở chart theo ngày của màn hình chi tiết; "
								+ "FC+Inven đổi theo Ratio nên TGT/ngày cũng đổi mỗi ngày. ",
						"_TGT/day = (FC+Inven − Actual) / remaining working days, as on the daily chart of the detail screen; "
								+ "FC+Inven moves with the Ratio, so TGT/day changes daily. "))
				.append(footer(snapshot, lang).substring(1));

		String name = (worst != null ? worst : frames.get(0)).div() + " " + (worst != null ? worst : frames.get(0)).cost();

		return new Answer(sb.toString().trim(), List.of(
				t(lang, "Vật tư nào chi nhiều nhất ở " + name + "?", "Which items cost the most in " + name + "?"),
				t(lang, "Cứ chi như vậy thì " + name + " cuối tháng bao nhiêu?", "At this rate, where does " + name + " end the month?")));
	}

	// Cuối tháng theo 2 cách: dự báo chính (PL) và giữ tốc độ chi hiện tại; chênh = tốc độ hiện tại − PL
	private static Answer forecastBases(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> frames, String lang) {

		StringBuilder sb = new StringBuilder();

		for (CostMonitoringFocus fr : frames) {

			CostChartDto chart = snapshot.find(fr.div(), fr.cost());
			CostMonitoringAssessment a = chart == null ? null : CostMonitoringAssessment.of(snapshot, chart);

			if (a == null || a.act() == null || a.estimateEom() == null || a.linearForecast() == null) {
				continue;
			}

			Double diff = CmText.subR1(a.linearForecast(), a.estimateEom());
			int actDay = snapshot.lastActualDay(chart);

			sb.append("**").append(fr.div()).append(' ').append(fr.cost()).append("** – ")
					.append(Math.round(diff * 10) == 0
							? t(lang, "hai cách cho kết quả bằng nhau", "both methods give the same result")
							: t(lang, "theo tốc độ hiện tại ", "at the current pace, month-end is ")
							+ (diff > 0 ? t(lang, "cao hơn", "higher") : t(lang, "thấp hơn", "lower"))
							+ t(lang, " theo " + a.estimateBase().replace("Fluct", "FC+Inven") + " **",
							" than by " + a.estimateBase().replace("Fluct", "FC+Inven") + " by **") + CmText.signedK(diff) + "**")
					.append(":\n");
			sb.append("- ").append(CmText.forecastBase(a.estimateBase(), lang)).append(": **").append(k1(a.estimateEom())).append("**")
					.append(" (Actual ").append(k1(a.act())).append(t(lang, " + phần còn lại theo kế hoạch ", " + planned remainder "))
					.append(k1(CmText.subR1(a.estimateEom(), a.act()))).append("); ")
					.append(CmText.versus("FC+Inven", a.estimateOver(), null, lang)).append('\n');
			sb.append("- ").append(t(lang, "theo tốc độ chi hiện tại", "at the current pace")).append(": **")
					.append(k1(a.linearForecast())).append("**")
					.append(" (").append(k1(a.act())).append(" / ").append(snapshot.workingDaysTo(actDay)).append(" × ")
					.append(snapshot.workingDays())
					.append(snapshot.nonWorkingDays().isEmpty() ? t(lang, " ngày); ", " days); ")
							: t(lang, " ngày làm việc); ", " working days); "))
					.append(CmText.versus("FC+Inven", a.linearVsFluct(), null, lang)).append("\n\n");
		}

		if (sb.isEmpty()) {
			return null;
		}

		sb.append(t(lang,
						"_Theo PL: các ngày còn lại chi đúng kế hoạch (chưa có PL thì theo FC / FC+Inven) – đây là dự báo chính trên màn hình. "
								+ "Theo tốc độ hiện tại: các ngày làm việc còn lại chi bằng mức trung bình từ đầu tháng. ",
						"_By PL: the remaining days follow the plan (FC / FC+Inven when no PL) – the main forecast on screen. "
								+ "Current pace: the remaining working days spend the month-to-date average. "))
				.append(footer(snapshot, lang).substring(1));

		String name = frames.get(0).div() + " " + frames.get(0).cost();

		return new Answer(sb.toString().trim(), List.of(
				t(lang, "Vì sao " + name + " dự báo vượt?", "Why is " + name + " forecast to exceed?"),
				t(lang, "Target mỗi ngày của " + name + " là bao nhiêu?", "How much is the daily target of " + name + "?")));
	}

	private Answer frameValue(CostMonitoringSnapshot snapshot, List<CostMonitoringFocus> frames, String lang) {

		StringBuilder sb = new StringBuilder();
		int lines = 0;

		for (CostMonitoringFocus fr : frames) {

			CostChartDto chart = snapshot.find(fr.div(), fr.cost());

			if (chart == null) {
				continue;
			}

			String name = fr.div() + " " + fr.cost();
			Double fluct = CostMonitoringSnapshot.fluct(chart);
			lines++;

			sb.append("- **").append(name).append("**: ");
			if (chart.actMtdLatest() == null) {
				sb.append(t(lang, "Actual chưa có", "Actual not available"));
			} else {
				sb.append("Actual **").append(k1(chart.actMtdLatest())).append("**");
				int last = snapshot.lastActualDay(chart);
				if (last > 0) {
					sb.append(t(lang, " (đến ngày ", " (up to day ")).append(last).append(')');
				}
				if (fluct != null && fluct != 0) {
					sb.append(t(lang, ", đã dùng ", ", used ")).append(CmText.pct1(chart.actMtdLatest() / fluct * 100)).append(" FC+Inven");
				}
			}
			sb.append("; FC ").append(k1(chart.fcTgt())).append("; FC+Inven ").append(k1(fluct));
			if (chart.plTgt() != null) {
				sb.append("; PL ").append(k1(chart.plTgt()));
			}
			if (chart.bp() != null) {
				sb.append("; BP ").append(k1(chart.bp()));
			}
			sb.append('\n');
		}

		if (lines == 0) {
			return null;
		}

		sb.append('\n').append(t(lang, "_FC+Inven = FC × (1 + Ratio), thay đổi theo ngày; ", "_FC+Inven = FC × (1 + Ratio), changes daily; "))
				.append(t(lang, "số liệu tháng ", "data for month ")).append(snapshot.month())
				.append(t(lang, ", actual đến ngày ", ", actual up to day ")).append(snapshot.d()).append("._");

		CostMonitoringFocus first = frames.get(0);
		String name = first.div() + " " + first.cost();

		return new Answer(sb.toString().trim(), List.of(
				t(lang, "Cuối tháng " + name + " có vượt không?", "Will " + name + " exceed by month-end?"),
				t(lang, "Vì sao FC+Inven của " + first.div() + " thay đổi?", "Why did " + first.div() + "'s FC+Inven change?")));
	}


	// =========================================================
	// VÌ SAO (1 khung) – nguyên nhân tính bằng code (CostMonitoringAnswerGuide gọi khi câu hỏi không hỏi thêm vật tư /
	// Category / tháng trước). Test 2026-11-10 seed-11: LLM bịa phép tính "54.5 K$/ngày × 9 = 490.5".
	//   Chưa vượt Fluct : chi vượt tiến độ (Actual − Fluct × D/N), 3 ngày chi lớn nhất, khoản lớn ≥ 10% Actual
	//   Đã vượt Fluct   : phần vượt = target bị hạ (FC − Fluct) + chi vượt FC (Actual − FC)
	//   Fluct so với FC : Ratio dương (target được nâng) KHÔNG phải nguyên nhân; Ratio âm góp phần
	// =========================================================

	public AnswerGuide why(CostMonitoringFocus fr, Map<String, String> params, String lang, String match) {
		return why(fr, params, lang, match, false);
	}

	// "X thì sao / thế nào / tình hình X" (FRAME, 1 khung): cùng nội dung, tiêu đề "Chi tiết" thay "Nguyên nhân"
	// (test 2026-11-10 seed-19: "MOLD RM thì sao?" qua LLM 43 s)
	static final String FRAME_STATUS = "frame_status";

	public AnswerGuide frameStatus(CostMonitoringFocus fr, Map<String, String> params, String lang, String match) {
		return why(fr, params, lang, match, true);
	}

	private AnswerGuide why(CostMonitoringFocus fr, Map<String, String> params, String lang, String match, boolean status) {

		Map<String, String> safeParams = params != null ? params : Map.of();
		CostMonitoringSnapshot snapshot = loader.load(safeParams);
		CostChartDto chart = snapshot.find(fr.div(), fr.cost());

		if (chart == null || snapshot.monthClosed()) {
			return null;
		}

		CostMonitoringAssessment a = CostMonitoringAssessment.of(snapshot, chart);
		String name = fr.div() + " " + fr.cost();

		if (a.act() == null || a.fluct() == null) {
			return new AnswerGuide(null, false, WHY_FRAME,
					t(lang, "**" + name + "** chưa có Actual tháng này nên chưa phân tích được nguyên nhân (chưa vượt hay dự báo gì).",
							"**" + name + "** has no Actual this month yet, so there is nothing to explain."),
					List.of(t(lang, "Tình hình chi phí tháng này thế nào?", "How are costs this month?")),
					match + "; lookup=" + WHY_FRAME + "; noActual; template=yes");
		}

		boolean over = a.alreadyOver();
		boolean forecastOver = a.estimateWillExceed();
		boolean ahead = a.excessVsPace() != null && a.excessVsPace() > 0;
		Double fluctVsFc = CmText.subR1(a.fluct(), a.fc());

		// Dự báo vượt Fluct = target bị hạ (FC − Fluct) + dự báo vượt FC (Estimate − FC): 2 phần cộng đúng bằng tổng
		// (đánh giá 2026-11-20: PRESS RM +58.3 = +41.0 target hạ + +17.3 vượt FC, câu cũ gọi "chi nhanh hơn tiến độ" là
		// nguyên nhân chính trong khi tiến độ đó đo theo Fluct đã bị hạ)
		Double targetCut = CmText.subR1(a.fc(), a.fluct());
		Double overFc = a.estimateOverFc();
		boolean split = !over && forecastOver && a.estimateOver() != null && targetCut != null && overFc != null;

		// Ngày actual của CHÍNH khung (RM trễ 1 ngày) – mọi phép tính tiến độ ghi rõ ngày này
		int actDay = Math.max(1, snapshot.lastActualDay(chart));

		StringBuilder sb = new StringBuilder();

		// Câu đầu: kết luận
		if (over) {
			sb.append("**").append(name).append(t(lang, "** đã vượt FC+Inven ", "** is already above FC+Inven "))
					.append(CmText.signedK(CmText.subR1(a.act(), a.fluct()))).append(" (Actual ").append(k1(a.act()))
					.append(", FC+Inven ").append(k1(a.fluct())).append(").\n");
		} else if (split) {
			sb.append("**").append(name).append(t(lang, "** chưa vượt FC+Inven (Actual ", "** is not above FC+Inven yet (Actual "))
					.append(k1(a.act())).append(" / ").append(k1(a.fluct()))
					.append(t(lang, ") nhưng dự báo cuối tháng bằng " + CmText.pct1(a.estimatePctOfFluct()) + " FC+Inven, vượt **",
							") but the month-end forecast is " + CmText.pct1(a.estimatePctOfFluct()) + " of FC+Inven, above by **"))
					.append(CmText.signedK(a.estimateOver())).append("**");
			if (targetCut > 0 && overFc > 0) {
				sb.append(" = **").append(CmText.signedK(targetCut)).append("**")
						.append(t(lang, " do target bị hạ (FC+Inven thấp hơn FC) + **", " from the target cut (FC+Inven below FC) + **"))
						.append(CmText.signedK(overFc)).append("**")
						.append(t(lang, " do dự báo vượt chính FC.", " from the forecast exceeding FC itself."));
			} else if (targetCut > 0) {
				sb.append(t(lang, " – hoàn toàn do target bị hạ ", " – entirely because the target was cut "))
						.append(CmText.signedK(targetCut))
						.append(t(lang, " (FC+Inven thấp hơn FC); so với FC dự báo vẫn ", " (FC+Inven below FC); vs FC the forecast is still "))
						.append(CmText.signedK(overFc)).append('.');
			} else {
				sb.append(t(lang, " – dự báo vượt cả FC ", " – the forecast exceeds FC too, by "))
						.append(CmText.signedK(overFc)).append('.');
			}
			sb.append('\n');
		} else if (forecastOver || ahead) {
			sb.append("**").append(name).append(t(lang, "** chưa vượt FC+Inven (Actual ", "** is not above FC+Inven yet (Actual "))
					.append(k1(a.act())).append(" / ").append(k1(a.fluct())).append(")")
					.append(forecastOver ? t(lang, " nhưng dự báo cuối tháng vượt", " but is forecast to exceed by month-end")
							: t(lang, " nhưng đang chi nhanh hơn tiến độ", " but is spending ahead of pace"))
					.append(".\n");
		} else {
			sb.append("**").append(name).append(t(lang, "** hiện không vượt và không dự báo vượt FC+Inven", "** is neither above nor forecast above FC+Inven"))
					.append(" (Actual ").append(k1(a.act())).append(" / ").append(k1(a.fluct())).append(").\n");
		}

		sb.append('\n').append(status ? t(lang, "**Chi tiết (hệ thống tính):**", "**Details (computed):**")
				: t(lang, "**Nguyên nhân (hệ thống tính):**", "**Causes (computed):**")).append('\n');

		if (over) {
			sb.append(t(lang, "- Phần vượt FC+Inven ", "- Excess over FC+Inven ")).append(CmText.signedK(CmText.subR1(a.act(), a.fluct())))
					.append(t(lang, " = target bị hạ (FC − FC+Inven) ", " = target cut (FC − FC+Inven) "))
					.append(CmText.signedK(CmText.subR1(a.fc(), a.fluct())))
					.append(t(lang, " + chi vượt FC (Actual − FC) ", " + spending above FC (Actual − FC) "))
					.append(CmText.signedK(CmText.subR1(a.act(), a.fc()))).append('\n');
		} else {
			// Cách biết: dự báo = Actual + phần còn lại, so với ngân sách còn lại trong Fluct
			if (forecastOver && a.estimateEom() != null) {
				Double rest = CmText.subR1(a.estimateEom(), a.act());
				Double budgetLeft = CmText.subR1(a.fluct(), a.act());
				sb.append(t(lang, "- Cách biết: dự báo ", "- How we know: forecast ")).append(k1(a.estimateEom()))
						.append(" = Actual ").append(k1(a.act())).append(" + ").append(k1(rest))
						.append(t(lang, " cho " + (snapshot.n() - actDay) + " ngày còn lại (", " for the remaining " + (snapshot.n() - actDay) + " days ("))
						.append(restBasis(a.estimateBase(), lang))
						.append(t(lang, "), trong khi ngân sách còn lại trong FC+Inven chỉ ", "), while the budget left within FC+Inven is only "))
						.append(k1(budgetLeft)).append(t(lang, " → thiếu ", " → short by ")).append(CmText.signedK(a.estimateOver()))
						.append('\n');
			}

			// Tốc độ chi đến ngày actual của khung: so với tiến độ FC và tiến độ Fluct, ghi rõ phép tính
			// ("X thì sao" – status: không gọi là nguyên nhân, eval #60)
			// Tiến độ theo ngày làm việc, khớp "FC+Inven MTD" trên màn hình chi tiết (test 2026-12-16: 78.2 theo ngày lịch vs 77.9)
			Double paceFluct = a.paceTarget();
			Double vsFluct = CmText.subR1(a.act(), paceFluct);
			Double paceFc = CostMonitoringAssessment.paceTarget(a.fc(), a.pace());
			Double vsFc = paceFc != null ? CmText.subR1(a.act(), paceFc) : null;
			if (vsFluct != null) {
				sb.append(t(lang, "- Tốc độ chi đến ngày " + actDay + ": ", "- Spending pace up to day " + actDay + ": "));
				if (vsFc != null) {
					sb.append(t(lang, "so với tiến độ FC (", "vs FC pace ("))
							.append(paceFormula(a.fc(), snapshot, actDay, paceFc, lang))
							.append(") ").append(paceWord(vsFc, lang)).append(' ').append(CmText.signedK(vsFc)).append("; ");
				}
				sb.append(t(lang, "so với tiến độ FC+Inven (", "vs FC+Inven pace ("))
						.append(paceFormula(a.fluct(), snapshot, actDay, paceFluct, lang))
						.append(") ").append(paceWord(vsFluct, lang)).append(' ').append(CmText.signedK(vsFluct));
				if (a.currentRate() != null) {
					sb.append(t(lang, "; đang chi ", "; currently ")).append(CmText.rate(a.currentRate(), lang));
				}
				sb.append('\n');
			}
		}

		// Đã tách "target bị hạ" ở câu đầu (split) -> không lặp dòng Fluct thấp hơn FC
		if (!split && fluctVsFc != null && Math.round(fluctVsFc * 10) < 0) {
			sb.append(t(lang, "- FC+Inven thấp hơn FC ", "- FC+Inven below FC ")).append(CmText.signedK(fluctVsFc))
					.append(t(lang, " (Ratio âm, target bị hạ) → góp phần làm dễ vượt FC+Inven", " (negative Ratio, target cut) → makes exceeding FC+Inven easier"))
					.append('\n');
		} else if (fluctVsFc != null && Math.round(fluctVsFc * 10) > 0) {
			// Khung không vượt / không dự báo vượt (vd PRESS RM 99.2% Fluct): không nói "nguyên nhân vượt" (test 0758 ext-18 / 50 / 69)
			boolean exceeding = over || (a.estimateOver() != null && a.estimateOver() > 0);
			sb.append(t(lang, "- FC+Inven cao hơn FC ", "- FC+Inven above FC ")).append(CmText.signedK(fluctVsFc))
					.append(exceeding
							? t(lang, " (Ratio dương, target được nâng) → không phải nguyên nhân vượt", " (positive Ratio, target raised) → not a cause")
							: t(lang, " (Ratio dương, target được nâng) → giúp khung còn trong FC+Inven", " (positive Ratio, target raised) → helps keep the frame within FC+Inven"))
					.append('\n');
		}

		// 3 ngày chi lớn nhất
		List<Daily> spending = new ArrayList<>(dailies(snapshot, chart));
		spending.removeIf(x -> x.amount() == null || Math.round(x.amount() * 10) <= 0);
		spending.sort(Daily.BY_RAW_DESC);
		if (!spending.isEmpty()) {
			List<String> parts = new ArrayList<>();
			for (Daily d : spending.subList(0, Math.min(3, spending.size()))) {
				parts.add(dayLabel(d.date(), lang) + " " + k1(d.amount()) + " (" + CmText.pct1(CmText.r1(d.amount()) / a.act() * 100) + ")");
			}
			sb.append(t(lang, "- 3 ngày chi lớn nhất (% của Actual): ", "- Top 3 spending days (% of Actual): "))
					.append(String.join("; ", parts)).append('\n');
		}

		// Khoản lớn bất thường trong tháng (1 dòng ≥ 10% Actual)
		List<CostLineDto> unusual = unusualLines(fr, snapshot.month().atDay(1), itemsTo(snapshot, fr.cost()), a.act());
		for (CostLineDto line : unusual) {
			sb.append(t(lang, "- Khoản lớn: ", "- Large line: ")).append(CmText.itemLabel(line.code(), line.name(), lang))
					.append(line.date() != null ? " " + ddmm(line.date()) : "").append(' ').append(k2(line.amountK()))
					.append(" (").append(ExplainVarianceTool.pctOfAct(line.amountK(), a.act())).append(" Actual)")
					.append(t(lang, " – vẫn tính vào ngân sách tháng", " – still counts toward the monthly budget")).append('\n');
		}

		// Tình hình / đánh giá 1 khung: thêm ngân sách mỗi ngày so với tốc độ chi và kịch bản giữ tốc độ
		// (test 2026-11-10 ext-51: LLM nói "đúng tiến độ", "ngân sách 16.93 K$/ngày vẫn đủ" khi đang chi 19.29 K$/ngày)
		if (status && !over) {
			if (a.remainingPerDay() != null && a.remainingPerDay() > 0) {
				sb.append(t(lang, "- Ngân sách còn lại mỗi ngày: ", "- Budget left per day: "))
						.append(CmText.rate(a.remainingPerDay(), lang));
				if (a.currentRate() != null && a.currentRate() > 0) {
					sb.append(t(lang, "; đang chi ", "; currently ")).append(CmText.rate(a.currentRate(), lang));
					if (a.currentRate() > a.remainingPerDay()) {
						sb.append(t(lang, " → cần giảm ", " → needs a ")).append(CmText.pct0((1 - a.remainingPerDay() / a.currentRate()) * 100))
								.append(t(lang, "", " cut"));
					} else {
						sb.append(t(lang, " → trong ngân sách", " → within budget"));
					}
				}
				sb.append('\n');
			}
			if (a.linearForecast() != null) {
				sb.append(t(lang, "- Nếu giữ tốc độ hiện tại: cuối tháng khoảng ", "- At the current rate: month-end about "))
						.append(k1(a.linearForecast())).append("; ")
						.append(CmText.versus("FC+Inven", a.linearVsFluct(), null, lang)).append('\n');
			}
		}

		// Dòng dự báo riêng (trước đây "- cuối tháng …" đứng lẻ, không rõ của khung nào); split: câu đầu + "Cách biết" đã nêu
		if (!split) {
			sb.append('\n').append(t(lang, "**Dự báo:** ", "**Forecast:** ")).append(CmText.estimateBrief(a, lang)).append('\n');
		}
		// Footer theo ngày actual của CHÍNH khung (RM trễ 1 ngày: câu cũ ghi "actual đến ngày 19" khi RM chỉ đến 18)
		sb.append('\n').append(actDay < snapshot.d()
				? "_" + t(lang, "Số liệu tháng ", "Data for month ") + snapshot.month() + "; " + fr.cost()
				+ t(lang, " actual đến ngày " + actDay + " (dữ liệu chung đến ngày " + snapshot.d() + ")._",
				" actual up to day " + actDay + " (overall data up to day " + snapshot.d() + ")._")
				: footer(snapshot, lang));

		// OT không có vật tư: gợi ý theo ngày / dự báo
		List<String> suggestions = COSTS.contains(fr.cost())
				? List.of(
				t(lang, "Vật tư nào chi nhiều nhất ở " + name + "?", "Which items cost the most in " + name + "?"),
				t(lang, "Vật tư nào làm " + name + " tăng so với tháng trước?", "Which items drove " + name + " up vs last month?"),
				t(lang, "Cứ chi như vậy thì " + name + " cuối tháng bao nhiêu?", "At this rate, where will " + name + " end the month?"))
				: List.of(
				t(lang, "Ngày nào " + name + " chi nhiều nhất?", "Which day did " + name + " spend the most?"),
				t(lang, "Ngân sách còn lại mỗi ngày của " + name, "Remaining daily budget of " + name),
				t(lang, "Cứ chi như vậy thì " + name + " cuối tháng bao nhiêu?", "At this rate, where will " + name + " end the month?"));

		String kind = status ? FRAME_STATUS : WHY_FRAME;
		return new AnswerGuide(null, false, kind, sb.toString().trim(), suggestions,
				match + "; lookup=" + kind + "; template=yes");
	}

	// =========================================================
	// VÌ SAO 1 NGÀY CHI CAO / THẤP (1 khung) – "Vì sao PRESS T&SL ngày 14/12 chi cao?" (test 2026-12-16: trả nguyên nhân
	// dự báo vượt của cả tháng). Nội dung: chi ngày đó, thứ hạng trong tháng, so trung bình các ngày có chi khác,
	// vật tư tốn tiền nhất hôm đó + tỷ trọng trong chi phí TRỰC TIẾP của ngày (tổng ngày gồm cả phân bổ).
	// =========================================================

	static final String WHY_DAY = "why_day";

	// Ngày chỉ là mốc ("tính đến ngày 14/12", "từ ngày 26/12") hoặc hỏi vượt / dự báo / target -> nguyên nhân cả tháng
	private static final Pattern WHY_DAY_EXCLUDE = CostMonitoringQuestion.word(
			"(?:den|tu|truoc|sau|het) (?:ngay|hom|\\d{1,2}/\\d{1,2})|ke tu|tinh den|until|up to|since|before|after|from"
					+ "|vuot|du bao|du kien|exceed|exceeds|exceeded|forecast|over|target|fluct|fluc|fc|pl|ratio|inven|tien do");
	private static final Pattern RELATIVE_DAY = CostMonitoringQuestion.word("hom qua|hom kia|yesterday");
	// Tổng các vật tư đã liệt kê dưới mức này (% chi phí trực tiếp của ngày) -> "chi dàn trải" (cùng mốc 50% trong rules.md)
	private static final double DAY_SPREAD_PCT = 50.0;

	static boolean asksWhyDay(String question, String f) {
		return singleDay(question, f) && !WHY_DAY_EXCLUDE.matcher(f).find();
	}

	public AnswerGuide whyDay(CostMonitoringFocus fr, String question, String f, Map<String, String> params, String lang,
							  String match) {

		// So 2 ngày: template day_compare đã xét trước (guide); còn lại (khoảng ngày, 3 ngày…) -> LLM
		if (DAY_NUMBER.matcher(f).results().count() + RELATIVE_DAY.matcher(f).results().count() > 1) {
			return null;
		}

		LocalDate today = loader.today();
		CostMonitoringSnapshot snapshot = loader.load(params != null ? params : Map.of());
		YearMonth asked = monthOfDay(f, snapshot.month(), today);

		// "ngày 14/11" khi đang xem tháng 12: lấy số của tháng 11
		if (!asked.equals(snapshot.month())) {
			snapshot = loader.load(asked.toString(), null);
		}

		CostChartDto chart = snapshot.find(fr.div(), fr.cost());

		if (chart == null || snapshot.d() < 1) {
			return null;
		}

		String name = fr.div() + " " + fr.cost();
		LocalDate future = futureDay(f, snapshot.month(), today);

		if (future != null) {
			Answer answer = futureDayAnswer(snapshot, List.of(fr), future, lang);
			return new AnswerGuide(null, false, WHY_DAY, answer.text(), answer.suggestions(),
					match + "; lookup=" + WHY_DAY + "; day=" + future + " (future); template=yes");
		}

		LocalDate day = resolveDay(question, f, snapshot.month(), today);

		if (day == null) {
			return null;
		}

		// Số của ngày = số gốc làm tròn 1 chữ số, giống top_day
		List<Daily> days = dailies(snapshot, chart).stream()
				.map(d -> d.raw() == null ? d : new Daily(d.date(), CmText.r1(d.raw()), d.raw()))
				.toList();
		Daily own = days.stream().filter(d -> d.date().equals(day)).findFirst().orElse(null);
		String head = "**" + name + "** " + t(lang, "ngày **", "on **") + dayLabel(day, lang) + "** ";
		StringBuilder sb = new StringBuilder(head);

		if (snapshot.lastActualDay(chart) < day.getDayOfMonth() || own == null || own.amount() == null) {
			sb.append(t(lang, "chưa có số nên chưa phân tích được.", "has no data yet, so it cannot be explained."));
		} else if (own.shownValue() <= 0) {
			sb.append(t(lang, "không phải ngày chi cao: ghi nhận **", "was not a high-spending day: **"))
					.append(k1(own.amount())).append("**.");
		} else {
			appendWhyDay(sb, snapshot, chart, fr, days, own, lang);
		}

		sb.append("\n\n").append(footer(snapshot, lang));

		List<String> suggestions = new ArrayList<>();
		suggestions.add(t(lang, "Ngày nào " + name + " chi nhiều nhất?", "Which day did " + name + " spend the most?"));
		if (COSTS.contains(fr.cost())) {
			suggestions.add(t(lang, "Vật tư nào chi nhiều nhất ở " + name + "?", "Which items cost the most in " + name + "?"));
		}

		return new AnswerGuide(null, false, WHY_DAY, sb.toString().trim(), suggestions,
				match + "; lookup=" + WHY_DAY + "; day=" + day + "; template=yes");
	}

	private void appendWhyDay(StringBuilder sb, CostMonitoringSnapshot snapshot, CostChartDto chart, CostMonitoringFocus fr,
							  List<Daily> days, Daily own, String lang) {

		List<Daily> spending = days.stream().filter(d -> d.amount() != null && d.shownValue() > 0).toList();
		long rank = 1 + spending.stream().filter(d -> d.shownValue() > own.shownValue()).count();
		Double avg = averageSpendingDay(snapshot, chart, own.date());
		Double diff = CmText.subR1(own.amount(), avg);

		sb.append(t(lang, "chi **", "spent **")).append(k1(own.amount())).append("**")
				.append(rank == 1 ? t(lang, ", cao nhất trong ", ", the highest of ")
						: t(lang, ", cao thứ " + rank + " trong ", ", ranked " + rank + " of "))
				.append(spending.size()).append(t(lang, " ngày có chi của tháng", " spending days this month"));

		if (diff != null) {
			long shown = Math.round(diff * 10);
			sb.append(shown > 0 ? t(lang, "; cao hơn trung bình các ngày có chi khác (", "; above the average of other spending days (")
							: shown < 0 ? t(lang, "; thấp hơn trung bình các ngày có chi khác (", "; below the average of other spending days (")
							: t(lang, "; bằng trung bình các ngày có chi khác (", "; equal to the average of other spending days ("))
					.append(k1(avg)).append(')');
			if (shown != 0) {
				sb.append(" **").append(k1(Math.abs(diff))).append("**");
			}
		}
		sb.append(".\n\n");

		if (!COSTS.contains(fr.cost())) {
			sb.append(t(lang, "OT không có chi tiết vật tư nên không xác định được nguyên nhân từ dữ liệu trên màn hình.",
					"OT has no item details, so the cause cannot be determined from the data on screen."));
			return;
		}

		List<CostTopItemDto> items;
		Double direct;
		List<String> centers = CostMonitoringSnapshot.DIV_COST_CENTERS.get(fr.div());

		try {
			items = repository.findTopItems(fr.cost(), own.date(), own.date(), centers, TOP_ITEMS_ONE).stream()
					.filter(i -> i.amountK() != null && i.amountK() > 0)
					.toList();
			direct = CmText.r2(repository.findTotal(fr.cost(), own.date(), own.date(), centers));
		} catch (RuntimeException e) {
			log.warn("Assistant lookup: cannot load day items error={}", e.getClass().getSimpleName());
			sb.append(t(lang, "Chưa đọc được chi tiết vật tư của ngày này, bạn hỏi lại sau.",
					"Item details for this day could not be loaded, please ask again later."));
			return;
		}

		// Tổng ngày = trực tiếp + phân bổ, điều chỉnh (số 1 chữ số, giống day_compare). Test 2026-12-16: cột ngày 11.9 K$
		// nhưng bảng giao dịch chỉ có 7.21 K$, câu trả lời cũ không nói phần chênh là gì
		Double directShown = direct == null ? Double.valueOf(0.0) : CmText.r1(direct);
		Double rest = CmText.subR1(own.amount(), directShown);
		sb.append(t(lang, "Trong đó:", "Of which:")).append('\n')
				.append(t(lang, "- Chi phí trực tiếp (vật tư xuất kho): **", "- Direct cost (issued items): **")).append(k1(directShown)).append("**\n")
				.append(t(lang, "- Phân bổ F2/HT2/HT-G + điều chỉnh: **", "- F2/HT2/HT-G allocation + adjustments: **")).append(k1(rest)).append("**");
		if (rest > 0 && rest <= own.amount()) {
			sb.append(" (").append(CmText.pct1(rest / own.amount() * 100)).append(t(lang, " tổng ngày)", " of the day total)"));
		}
		sb.append("\n\n");

		if (items.isEmpty()) {
			sb.append(t(lang, "Không có dòng xuất vật tư trực tiếp nào trong ngày này.", "No direct item lines on this day."));
			return;
		}

		sb.append(t(lang, "**Vật tư tốn tiền nhất hôm đó:**", "**Top items by spending that day:**")).append('\n');
		int i = 0;
		for (CostTopItemDto item : items) {
			sb.append(++i).append(". ").append(itemLine(item, null, false, true, lang)).append('\n');
		}

		// Tổng / tỷ trọng từ số hiển thị (2 chữ số); có dòng trả lại làm tổng ngày nhỏ hơn tổng top -> không ghi tỷ trọng
		Double top = CmText.r2(items.stream().mapToDouble(x -> CmText.r2(x.amountK())).sum());
		if (direct != null && direct > 0 && top <= direct) {
			double pct = top / direct * 100;
			sb.append('\n').append(t(lang, items.size() + " vật tư này = ", "These " + items.size() + " items = "))
					.append(k2(top)).append(t(lang, ", chiếm **", ", **")).append(CmText.pct1(pct))
					.append(t(lang, "** chi phí trực tiếp của ngày (", "** of that day's direct cost (")).append(k2(direct)).append(')')
					.append(pct < DAY_SPREAD_PCT
							? t(lang, " → chi dàn trải ở nhiều vật tư, không phải do một món lớn.",
							" → spending was spread over many items, not one large item.") : ".")
					.append('\n');
		}

		sb.append('\n').append('_').append(t(lang,
				"Danh sách vật tư và bảng giao dịch chỉ gồm chi phí trực tiếp.",
				"The item list and the transaction table are direct cost only.")).append('_');
	}

	// =========================================================
	// SO 2 NGÀY (1 khung) – "Vì sao PRESS T&SL ngày 14/12 chi cao hơn ngày 1/12?", "So sánh ngày 14/12 với ngày 1/12"
	// (test 2026-12-16: explain_variance chỉ có vật tư của ngày chi cao nhất nên LLM không giải thích được).
	//   Chênh = chênh chi phí trực tiếp + chênh (phân bổ F2/HT2/HT-G + điều chỉnh): tính từ số 1 chữ số nên cộng đúng
	//   Vật tư chênh nhiều nhất mỗi chiều: số 2 chữ số, chỉ chi phí trực tiếp
	// =========================================================

	static final String DAY_COMPARE = "day_compare";
	private static final Pattern DAY_COMPARE_WORD = CostMonitoringQuestion.word(
			"hon|so voi|voi|so sanh|khac|chenh|chenh lech|vs|versus|than|compare|compared|difference");
	// "ngày 10-14/12", "ngày 10 đến 14": khoảng ngày, không phải so 2 ngày
	private static final Pattern DAY_RANGE = Pattern.compile("\\d\\s*(?:-|–|den|to)\\s*(?:ngay\\s+)?\\d");
	private static final Pattern DAY_TOKEN = Pattern.compile(
			"(?<![\\p{L}\\p{N}])(?:(hom qua|yesterday)|(hom kia)"
					+ "|ngay\\s+(\\d{1,2})(?:(?:/|\\s+thang\\s+)(\\d{1,2}))?|(\\d{1,2})/(\\d{1,2}))(?![\\p{L}\\p{N}])");
	private static final int DAY_COMPARE_ITEMS = 3;

	// Đúng 2 ngày khác nhau, theo thứ tự trong câu; không phải câu so 2 ngày / ngày không hợp lệ -> rỗng
	static List<LocalDate> comparedDays(String f, YearMonth viewed, LocalDate today) {

		if (!DAY_COMPARE_WORD.matcher(f).find() || DAY_RANGE.matcher(f).find() || WHY_DAY_EXCLUDE.matcher(f).find()
				|| PREV_MONTH_REF.matcher(f).find()) {
			return List.of();
		}

		List<LocalDate> days = new ArrayList<>();
		java.util.regex.Matcher m = DAY_TOKEN.matcher(f);

		while (m.find()) {
			if (m.group(1) != null) {
				days.add(today.minusDays(1));
			} else if (m.group(2) != null) {
				days.add(today.minusDays(2));
			} else {
				int d = Integer.parseInt(m.group(3) != null ? m.group(3) : m.group(5));
				YearMonth month = askedMonth(m.group(3) != null ? m.group(4) : m.group(6), viewed, today);
				if (d < 1 || d > month.lengthOfMonth()) {
					return List.of();
				}
				days.add(month.atDay(d));
			}
		}

		return days.size() == 2 && !days.get(0).equals(days.get(1)) ? days : List.of();
	}

	private AnswerGuide dayCompare(String question, String f, Map<String, String> params, String lang) {

		// Hỏi theo Category / máy / cost center -> LLM
		if (dimension(question, f) != null) {
			return null;
		}

		CostMonitoringFocus fr = CostMonitoringQuestion.frame(question, params);
		List<LocalDate> days = fr == null ? List.of() : comparedDays(f, loader.month(params), loader.today());

		if (days.isEmpty()) {
			return null;
		}

		LocalDate a = days.get(0);
		LocalDate b = days.get(1);
		String name = fr.div() + " " + fr.cost();
		CostMonitoringSnapshot viewed = loader.load(params);
		Double totalA = dayTotal(viewed, fr, a);
		Double totalB = dayTotal(viewed, fr, b);
		StringBuilder sb = new StringBuilder();

		if (totalA == null || totalB == null) {
			String missing = String.join(t(lang, " và ", " and "), java.util.stream.Stream
					.of(totalA == null ? a : null, totalB == null ? b : null)
					.filter(java.util.Objects::nonNull).map(d -> "**" + dayLabel(d, lang) + "**").toList());
			sb.append("**").append(name).append("** ").append(t(lang, "chưa có số ngày ", "has no data yet for "))
					.append(missing).append(t(lang, " nên chưa so sánh được.", ", so the days cannot be compared."));
		} else {
			appendDayCompare(sb, fr, a, b, totalA, totalB, lang);
		}

		return new AnswerGuide(null, false, DAY_COMPARE, sb.toString().trim(), List.of(
				t(lang, "Vì sao " + name + " ngày " + ddmm(a) + " chi cao?", "Why was " + name + " spending high on " + ddmm(a) + "?"),
				t(lang, "Ngày nào " + name + " chi nhiều nhất?", "Which day did " + name + " spend the most?")),
				"lookup=" + DAY_COMPARE + "; days=" + a + "," + b + "; frames=" + name + "; template=yes");
	}

	// Chi trong ngày (số gốc làm tròn 1 chữ số, giống why_day / top_day); ngày chưa có số -> null
	private Double dayTotal(CostMonitoringSnapshot viewed, CostMonitoringFocus fr, LocalDate day) {

		YearMonth month = YearMonth.from(day);
		CostMonitoringSnapshot snapshot = month.equals(viewed.month()) ? viewed : loader.load(month.toString(), null);
		CostChartDto chart = snapshot.find(fr.div(), fr.cost());

		if (chart == null || snapshot.d() < 1 || snapshot.lastActualDay(chart) < day.getDayOfMonth()) {
			return null;
		}

		return dailies(snapshot, chart).stream().filter(d -> d.date().equals(day)).findFirst()
				.map(d -> d.raw() != null ? CmText.r1(d.raw()) : d.amount()).orElse(null);
	}

	private void appendDayCompare(StringBuilder sb, CostMonitoringFocus fr, LocalDate a, LocalDate b, Double totalA,
								  Double totalB, String lang) {

		Double diff = CmText.subR1(totalA, totalB);
		long shown = Math.round(diff * 10);

		sb.append("**").append(fr.div()).append(' ').append(fr.cost()).append("**: ")
				.append(t(lang, "ngày **", "**")).append(dayLabel(a, lang)).append(t(lang, "** chi **", "** spent **")).append(k1(totalA))
				.append(t(lang, "**, ngày **", "**, **")).append(dayLabel(b, lang)).append(t(lang, "** chi **", "** spent **")).append(k1(totalB))
				.append("** → ").append(t(lang, "ngày ", "")).append(ddmm(a));
		if (shown == 0) {
			sb.append(t(lang, " bằng ngày ", " equals ")).append(ddmm(b));
		} else {
			sb.append(shown > 0 ? t(lang, " cao hơn **", " is higher by **") : t(lang, " thấp hơn **", " is lower by **"))
					.append(k1(Math.abs(diff))).append("**");
			if (totalB > 0) {
				sb.append(" (").append(CmText.signedPct1(diff / totalB * 100)).append(')');
			}
		}
		sb.append(".\n\n");

		if (!COSTS.contains(fr.cost())) {
			sb.append(t(lang, "OT không có chi tiết vật tư nên không xác định được nguyên nhân từ dữ liệu trên màn hình.",
					"OT has no item details, so the cause cannot be determined from the data on screen."));
			return;
		}

		List<String> centers = CostMonitoringSnapshot.DIV_COST_CENTERS.get(fr.div());
		Map<String, Double> itemsA;
		Map<String, Double> itemsB;
		Double directA;
		Double directB;

		try {
			itemsA = amounts(null, fr.cost(), a, a, centers, lang);
			itemsB = amounts(null, fr.cost(), b, b, centers, lang);
			directA = directTotal(fr.cost(), a, centers);
			directB = directTotal(fr.cost(), b, centers);
		} catch (RuntimeException e) {
			log.warn("Assistant lookup: cannot load day compare items error={}", e.getClass().getSimpleName());
			sb.append(t(lang, "Chưa đọc được chi tiết vật tư của 2 ngày này, bạn hỏi lại sau.",
					"Item details for these days could not be loaded, please ask again later."));
			return;
		}

		Double restA = CmText.subR1(totalA, directA);
		Double restB = CmText.subR1(totalB, directB);
		Double directDiff = CmText.subR1(directA, directB);
		Double restDiff = CmText.subR1(restA, restB);

		sb.append(t(lang, "**Chênh đến từ đâu** (", "**Where the gap comes from** (")).append(ddmm(a))
				.append(t(lang, " so với ", " vs ")).append(ddmm(b)).append("):\n");
		appendGapLine(sb, t(lang, "Chi phí trực tiếp", "Direct cost"), directA, directB, directDiff, lang);
		appendGapLine(sb, t(lang, "Phân bổ F2/HT2/HT-G + điều chỉnh", "F2/HT2/HT-G allocation + adjustments"), restA, restB, restDiff, lang);

		// Phần cùng chiều với mức chênh và lớn hơn phần còn lại
		if (shown != 0) {
			double byDirect = directDiff * Math.signum(diff);
			double byRest = restDiff * Math.signum(diff);
			long gap = Math.round((byDirect - byRest) * 10);
			sb.append(gap == 0 ? t(lang, "→ Hai phần góp như nhau vào mức chênh.", "→ Both parts contribute equally to the gap.")
					: gap > 0 ? t(lang, "→ Chênh chủ yếu do **chi phí trực tiếp**.", "→ The gap is mainly from **direct cost**.")
					: t(lang, "→ Chênh chủ yếu do **phần phân bổ + điều chỉnh**, không phải do vật tư mua trực tiếp.",
					"→ The gap is mainly from **allocation + adjustments**, not directly issued items.")).append('\n');
		}

		Set<String> labels = new LinkedHashSet<>(itemsA.keySet());
		labels.addAll(itemsB.keySet());
		List<Change> changes = labels.stream()
				.map(l -> new Change(CmText.clean(l), CmText.r2(itemsA.getOrDefault(l, 0.0)), CmText.r2(itemsB.getOrDefault(l, 0.0))))
				.sorted(Comparator.comparingDouble(Change::diff).reversed())
				.toList();

		appendDayItems(sb, a, b, changes.stream().filter(c -> c.diff() > 0).limit(DAY_COMPARE_ITEMS).toList(), false, lang);
		appendDayItems(sb, b, a, changes.stream().filter(c -> c.diff() < 0)
				.sorted(Comparator.comparingDouble(Change::diff)).limit(DAY_COMPARE_ITEMS).toList(), true, lang);

		sb.append("\n_").append(t(lang, "Danh sách vật tư chỉ tính chi phí trực tiếp; đây là các mục chênh nhiều nhất nên cộng lại không bằng mức chênh.",
				"Items are direct cost only; these are the largest differences, so they do not add up to the gap.")).append('_');
	}

	// Chi phí trực tiếp của 1 ngày, 1 chữ số; không có dòng nào -> 0
	private Double directTotal(String cost, LocalDate day, List<String> centers) {
		Double total = repository.findTotal(cost, day, day, centers);
		return total == null ? 0.0 : CmText.r1(total);
	}

	private static void appendGapLine(StringBuilder sb, String label, Double a, Double b, Double diff, String lang) {
		sb.append("- ").append(label).append(": ").append(k1(a)).append(t(lang, " so với ", " vs ")).append(k1(b))
				.append(" (").append(CmText.signedK(diff)).append(")\n");
	}

	// Vật tư chi nhiều hơn ở ngày high so với ngày low; reversed: high = previous của Change
	private static void appendDayItems(StringBuilder sb, LocalDate high, LocalDate low, List<Change> items, boolean reversed,
									   String lang) {

		if (items.isEmpty()) {
			return;
		}

		sb.append('\n').append(t(lang, "**Vật tư chi nhiều hơn ở ngày ", "**Items with higher spending on ")).append(ddmm(high)).append(":**\n");
		int i = 0;
		for (Change c : items) {
			sb.append(++i).append(". **").append(c.label()).append("**: ")
					.append(k2(reversed ? c.previous() : c.current())).append(t(lang, ", ngày ", ", on ")).append(ddmm(low))
					.append(t(lang, " là ", " ")).append(k2(reversed ? c.current() : c.previous()))
					.append(t(lang, " → hơn **", " → **")).append(k2(Math.abs(c.diff()))).append(t(lang, "**\n", "** more\n"));
		}
	}

	// Tháng của "ngày N/M": M ghi trong câu (lần gần nhất không sau tháng hiện tại); không ghi -> tháng đang xem
	private static YearMonth monthOfDay(String f, YearMonth viewed, LocalDate today) {

		java.util.regex.Matcher n = DAY_NUMBER.matcher(f);
		return askedMonth(!n.find() ? null : n.group(1) != null ? n.group(2) : n.group(4), viewed, today);
	}

	private static YearMonth askedMonth(String mm, YearMonth viewed, LocalDate today) {

		if (mm == null || Integer.parseInt(mm) < 1 || Integer.parseInt(mm) > 12
				|| Integer.parseInt(mm) == viewed.getMonthValue()) {
			return viewed;
		}

		YearMonth month = YearMonth.of(viewed.getYear(), Integer.parseInt(mm));
		return month.isAfter(YearMonth.from(today)) ? month.minusYears(1) : month;
	}

	// Cơ sở phần dự báo còn lại (CostMonitoringAssessment.estimateBase). Estimate theo lịch nhà máy (WD_All), khác lịch văn phòng
	// (WD_Office) của tiến độ -> ghi rõ để không lẫn với "13/27 ngày làm việc"
	private static String restBasis(String base, String lang) {
		if ("PL".equals(base)) {
			return t(lang, "phân bổ PL Simu theo lịch nhà máy", "PL Simu spread by the factory calendar");
		}
		if ("FC".equals(base)) {
			return t(lang, "phân bổ FC theo lịch nhà máy (chưa có PL)", "FC spread by the factory calendar (no PL)");
		}
		return t(lang, "theo nhịp FC+Inven", "at FC+Inven pace");
	}

	// "161.7 × 13/27 ngày làm việc = 77.9"; không có ngày nghỉ trong lịch -> "508.2 × 18/30 = 304.9"
	private static String paceFormula(Double target, CostMonitoringSnapshot snapshot, int day, Double result, String lang) {
		return String.format(Locale.ROOT, "%.1f × %d/%d%s = %.1f", CmText.r1(target), snapshot.workingDaysTo(day),
				snapshot.workingDays(),
				snapshot.workingDays() < snapshot.n() ? t(lang, " ngày làm việc", " working days") : "", result);
	}

	// Chênh so với tiến độ: dương = nhanh hơn
	private static String paceWord(double diff, String lang) {
		return Math.round(diff * 10) > 0 ? t(lang, "nhanh hơn", "ahead by")
				: Math.round(diff * 10) < 0 ? t(lang, "chậm hơn", "behind by") : t(lang, "đúng tiến độ", "on pace");
	}

	// Khoản lớn ≥ 10% Actual trong khoảng ngày (tối đa MAX_UNUSUAL)
	private List<CostLineDto> unusualLines(CostMonitoringFocus fr, LocalDate from, LocalDate to, Double act) {

		// OT không có dòng xuất kho
		if (act == null || act <= 0 || to.isBefore(from) || !COSTS.contains(fr.cost())) {
			return List.of();
		}

		try {
			List<CostLineDto> lines = repository.findUnusualLines(fr.cost(), from, to,
					CostMonitoringSnapshot.DIV_COST_CENTERS.get(fr.div()), act * UNUSUAL_SHARE, MAX_UNUSUAL);
			return lines == null ? List.of()
					: lines.stream().filter(l -> l.amountK() != null && l.amountK() >= act * UNUSUAL_SHARE).toList();
		} catch (RuntimeException e) {
			log.warn("Assistant lookup: cannot load unusual lines error={}", e.getClass().getSimpleName());
			return List.of();
		}
	}


	// =========================================================
	// CHUNG
	// =========================================================

	// amount: số hiển thị (1 chữ số, dùng cho tổng / hiển thị); raw: số chưa làm tròn, chỉ dùng để xếp hạng
	// (chênh 2 số cộng dồn đã làm tròn có thể đảo thứ tự, vd 3.18 vs 3.16 -> 3.1 vs 3.2)
	record Daily(LocalDate date, Double amount, Double raw) {

		// Giảm dần theo số hiển thị (1 chữ số), bằng nhau thì theo số chưa làm tròn: thứ tự luôn khớp số người đọc thấy
		// (test 2026-11-18 ext-52: sắp theo raw nhưng hiển thị hiệu MTD làm tròn -> "0.9; 0.8; 0.9")
		static final Comparator<Daily> BY_RAW_DESC = Comparator.comparingLong(Daily::shownValue)
				.thenComparingDouble(Daily::rankValue).reversed();

		long shownValue() {
			return amount != null ? Math.round(amount * 10) : raw != null ? Math.round(raw * 10) : Long.MIN_VALUE;
		}

		double rankValue() {
			return raw != null ? raw : amount != null ? amount : Double.NEGATIVE_INFINITY;
		}

		// Bằng nhau sau khi làm tròn hiển thị
		boolean sameShown(Daily other) {
			return other != null && amount != null && other.amount() != null
					&& Math.round(amount * 10) == Math.round(other.amount() * 10);
		}
	}

	// Chi trong ngày = Act MTD hôm đó − Act MTD gần nhất trước đó: amount trên số 1 chữ số (câu trả lời template, giống màn
	// hình chi tiết), raw trên số gốc (get_daily_series, explain_variance)
	static List<Daily> dailies(CostMonitoringSnapshot snapshot, CostChartDto chart) {

		LocalDate until = snapshot.month().atDay(snapshot.d());
		List<Daily> result = new ArrayList<>();
		Double lastMtd = 0.0;

		for (CostChartPointDto point : chart.points()) {

			if (point.date() == null || point.date().isAfter(until)
					|| !YearMonth.from(point.date()).equals(snapshot.month())) {
				continue;
			}

			if (point.actMtd() != null) {
				result.add(new Daily(point.date(), CmText.subR1(point.actMtd(), lastMtd), point.actMtd() - lastMtd));
				lastMtd = point.actMtd();
			}
		}

		return result;
	}

	private static String footer(CostMonitoringSnapshot snapshot, String lang) {
		return "_" + t(lang, "Số liệu tháng ", "Data for month ") + snapshot.month()
				+ t(lang, ", actual đến ngày ", ", actual up to day ") + snapshot.d() + "._";
	}

	// "02/11 (T2)"
	private static String dayLabel(LocalDate date, String lang) {
		return ddmm(date) + " (" + DailySeriesTool.weekday(date.getDayOfWeek(), lang) + ")";
	}

	private static String ddmm(LocalDate date) {
		return String.format(Locale.ROOT, "%02d/%02d", date.getDayOfMonth(), date.getMonthValue());
	}

	private static String k1(Double value) {
		return CmText.k1(value);
	}

	private static String k2(Double value) {
		return value == null ? "" : String.format(Locale.ROOT, "%.2f K$", value);
	}

	// Bỏ số 0 thừa, tối đa 2 chữ số
	private static String qty(Double value) {
		return java.math.BigDecimal.valueOf(value).setScale(2, java.math.RoundingMode.HALF_UP)
				.stripTrailingZeros().toPlainString();
	}
}
