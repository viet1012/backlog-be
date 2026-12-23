package com.example.backlogbe.assistant.core.screen;

import com.example.backlogbe.assistant.core.prefetch.PrefetchRule;
import com.example.backlogbe.assistant.core.suggestion.SuggestionCondition;
import com.example.backlogbe.assistant.core.tool.AssistantTool;

import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

// =========================================================
// 1 MÀN HÌNH CỦA TRỢ LÝ
//
// Thêm màn hình mới: sao chép screens/_template (Java + resources/assistant/screens/_template),
// đổi screenKey, đánh dấu @Component. ScreenRegistry tự gom mọi bean ScreenModule.
//
// Văn bản theo màn hình (đọc khi khởi động, thiếu file thì bỏ qua):
//   resources/assistant/screens/{screenKey}/knowledge.md   kiến thức nghiệp vụ (system prompt)
//   resources/assistant/screens/{screenKey}/rules.md       quy tắc riêng màn hình (nối sau quy tắc chung)
//   resources/assistant/screens/{screenKey}/codes.json     mã nội bộ -> nhãn vi/en (hậu xử lý câu trả lời)
//   resources/assistant/screens/{screenKey}/suggestions.json  câu gợi ý (tĩnh / động)
//   resources/assistant/screens/{screenKey}/glossary-ja.json  từ tiếng Nhật -> từ khóa tiếng Anh (JapaneseQuestionNormalizer)
//   resources/assistant/screens/{screenKey}/eval.json      bộ câu hỏi kiểm tra (profile dev)
// Lõi (core) không chứa từ khóa nghiệp vụ: mọi thứ riêng màn hình đi qua interface này.
// =========================================================
public interface ScreenModule {

	// Trùng screenKey FE gửi lên (vd "cost-monitoring"); dạng ^[a-z0-9-]{1,50}$
	String screenKey();

	// Tham số màn hình hợp lệ (tên + định dạng). Dùng để:
	//   - controller /suggestions lấy đúng các query param này,
	//   - ScreenRegistry log WARN khi param lạ / sai định dạng (không chặn request).
	default List<ParamSpec> paramSpec() {
		return List.of();
	}

	// Context "Dữ liệu hiện tại" cho prompt. params không null; lang "vi" | "en"
	String buildContext(Map<String, String> params, String lang);

	// Như trên, kèm câu hỏi gốc: module có thể thu gọn context theo câu hỏi (vd chỉ gửi đối tượng được hỏi
	// để giảm token). ChatOrchestrator gọi hàm này; mặc định bỏ qua câu hỏi.
	default String buildContext(Map<String, String> params, String lang, String question) {
		return buildContext(params, lang);
	}

	// Tool model được gọi trên màn hình này (thứ tự giữ nguyên khi gửi cho LLM)
	default List<AssistantTool> tools() {
		return List.of();
	}

	// Quy tắc tự chạy tool trước khi gọi LLM
	default List<PrefetchRule> prefetchRules() {
		return List.of();
	}

	// Hướng dẫn trả lời tính sẵn cho câu hỏi (khối kết luận + pre-fetch đã đủ hay chưa), xem AnswerGuide.
	// params: params tháng đang xem. Chỉ gọi khi câu hỏi không nhắc tháng khác tháng đang xem.
	// null = không có (mặc định). Lỗi -> ChatOrchestrator bỏ qua (log WARN), trả lời như bình thường.
	default AnswerGuide answerGuide(String question, Map<String, String> params, String lang) {
		return null;
	}

	// Như trên, kèm các câu người dùng đã hỏi trước trong hội thoại (cũ -> mới, rỗng = câu đầu tiên): module nhận ra câu nối
	// tiếp ("phần đó", "tóm lại"…) để không trả template tính như câu độc lập. ChatOrchestrator gọi hàm này;
	// mặc định bỏ qua lượt trước.
	default AnswerGuide answerGuide(String question, List<String> previousQuestions, Map<String, String> params, String lang) {
		return answerGuide(question, params, lang);
	}

	// Câu hỏi về KHOẢNG nhiều tháng (QuestionMonthDetector.range: "trong 3 tháng", "quý này", "từ tháng 8 đến 10"…):
	// màn hình tự trả lời bằng template tính theo cả khoảng (params = params tháng đang xem). Chỉ nhận AnswerGuide có
	// directAnswer (kết luận tính theo 1 tháng không áp dụng). null = không (mặc định) -> LLM với context các tháng
	// trong khoảng + rangeNote. Không trả template tính theo 1 tháng cho câu hỏi khoảng.
	default AnswerGuide answerGuideForRange(String question, Map<String, String> params,
											com.example.backlogbe.assistant.core.month.QuestionMonthDetector.MonthRange range, String lang) {
		return null;
	}

	// Câu hỏi nhắc ĐÚNG 1 tháng khác tháng đang xem (vd "Tháng 9 có gì bất thường?"): màn hình tự trả lời bằng template
	// cho tháng đó nếu được (params = params tháng đang xem). null = không (mặc định) -> LLM với context tháng được hỏi.
	default AnswerGuide answerGuideForOtherMonth(String question, Map<String, String> params, String lang) {
		return null;
	}

	// Biểu đồ kèm câu trả lời theo intent (AnswerGuide.intent) – số do code tính từ dữ liệu màn hình, không do LLM.
	// params: params tháng đang xem; chỉ gọi khi câu trả lời theo tháng đang xem (không khoảng / tháng khác).
	// Rỗng = không vẽ (mặc định). Lỗi -> ChatOrchestrator bỏ qua (log WARN), câu trả lời vẫn trả bình thường.
	default List<com.example.backlogbe.assistant.core.api.dto.AssistantChart> answerCharts(
			String intent, String question, Map<String, String> params, String lang) {
		return List.of();
	}

	// Thẻ tóm tắt đầu câu trả lời (như answerCharts, thêm điều kiện: câu trả lời là template). null = không có (mặc định).
	// FE gập phần chữ dưới thẻ -> chỉ trả thẻ khi thẻ trả lời ĐÚNG câu hỏi.
	default com.example.backlogbe.assistant.core.api.dto.AssistantCard answerCard(
			String intent, String question, Map<String, String> params, String lang) {
		return null;
	}

	// Điều kiện cho câu gợi ý động. null = màn hình không có gợi ý động / greeting.
	// Tham số sai -> IllegalArgumentException (400); lỗi khác (vd DB) -> engine bỏ câu động, log WARN.
	default List<SuggestionCondition> suggestionConditions(Map<String, String> params) {
		return null;
	}

	// Câu chào theo các điều kiện đã tính; null = không có greeting
	default String suggestionGreeting(List<SuggestionCondition> conditions, String lang) {
		return null;
	}

	// Màn hình có khái niệm "tháng đang xem" (param "month"; không có = tháng hiện tại) và
	// cho phép trả lời câu hỏi về tháng khác (dựng thêm context rút gọn cho tháng được hỏi).
	default boolean supportsMonthQuestions() {
		return false;
	}

	// Context rút gọn cho tháng được hỏi (khác tháng đang xem). null = tháng đó chưa có dữ liệu.
	// Chỉ gọi khi supportsMonthQuestions() = true.
	default String buildCompactContext(YearMonth month, String lang) {
		return null;
	}

	// Params màn hình khi chạy tool cho tháng khác tháng đang xem (tham số tool "month").
	// Mặc định: giữ params, đổi "month". Màn hình có param phụ thuộc tháng thì override để bỏ / đổi.
	default Map<String, String> paramsForMonth(Map<String, String> params, YearMonth month) {

		Map<String, String> result = new HashMap<>(params);
		result.put("month", month.toString());

		return result;
	}
}
