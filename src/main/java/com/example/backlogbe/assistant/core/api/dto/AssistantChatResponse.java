package com.example.backlogbe.assistant.core.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/*
 * answer       : câu trả lời
 * sources      : các tool đã gọi thành công [{tool, div, cost, month}], không trùng (khác month = khác phần tử),
 *                theo thứ tự gọi (pre-fetch trước)
 * answeredMonth: yyyy-MM khi câu trả lời dùng dữ liệu tháng khác tháng đang xem
 *                (câu hỏi nhắc tháng khác và đã dựng context tháng đó); không có -> bỏ khỏi JSON
 * suggestions  : câu hỏi gợi ý tiếp theo [{text, kind}] (hiện chỉ có ở câu trả lời template, AnswerGuide.suggestions);
 *                rỗng -> bỏ khỏi JSON
 * charts       : biểu đồ kèm câu trả lời (ScreenModule.answerCharts – số do code tính, không do LLM); rỗng -> bỏ khỏi JSON
 * card         : thẻ tóm tắt đầu câu trả lời (ScreenModule.answerCard); null -> bỏ khỏi JSON
 * answeredBy   : nguồn câu trả lời (tab Bộ test hiển thị / lọc); null -> bỏ khỏi JSON
 */
public record AssistantChatResponse(
		String answer,
		List<AssistantSource> sources,
		@JsonInclude(JsonInclude.Include.NON_NULL) String answeredMonth,
		@JsonInclude(JsonInclude.Include.NON_EMPTY) List<AssistantSuggestion> suggestions,
		@JsonInclude(JsonInclude.Include.NON_EMPTY) List<AssistantChart> charts,
		@JsonInclude(JsonInclude.Include.NON_NULL) AssistantCard card,
		@JsonInclude(JsonInclude.Include.NON_NULL) AnsweredBy answeredBy
) {

	/*
	 * engine  : "template" (code trả lời, không gọi LLM) | "claude" | "local" (LLM nội bộ)
	 * model   : model của lần gọi LLM cuối; null với template
	 * fallback: true = Claude lỗi giữa chừng nên trả lời lại bằng LLM nội bộ
	 */
	public record AnsweredBy(
			String engine,
			@JsonInclude(JsonInclude.Include.NON_NULL) String model,
			boolean fallback
	) {
	}

	public AssistantChatResponse {
		charts = charts == null ? List.of() : List.copyOf(charts);
	}

	public AssistantChatResponse withAnsweredBy(AnsweredBy by) {
		return new AssistantChatResponse(answer, sources, answeredMonth, suggestions, charts, card, by);
	}

	public AssistantChatResponse(String answer, List<AssistantSource> sources, String answeredMonth,
								 List<AssistantSuggestion> suggestions, List<AssistantChart> charts, AssistantCard card) {
		this(answer, sources, answeredMonth, suggestions, charts, card, null);
	}

	public AssistantChatResponse(String answer, List<AssistantSource> sources, String answeredMonth,
								 List<AssistantSuggestion> suggestions, List<AssistantChart> charts) {
		this(answer, sources, answeredMonth, suggestions, charts, null, null);
	}

	public AssistantChatResponse(String answer, List<AssistantSource> sources, String answeredMonth,
								 List<AssistantSuggestion> suggestions) {
		this(answer, sources, answeredMonth, suggestions, List.of(), null, null);
	}

	public AssistantChatResponse(String answer, List<AssistantSource> sources) {
		this(answer, sources, null, List.of(), List.of(), null, null);
	}

	public AssistantChatResponse(String answer, List<AssistantSource> sources, String answeredMonth) {
		this(answer, sources, answeredMonth, List.of(), List.of(), null, null);
	}
}
