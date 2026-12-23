package com.example.backlogbe.assistant.core.api.dto;

import java.util.List;
import java.util.Map;

/*
 * POST /api/assistant/chat
 * screenKey: màn hình đang mở (vd "cost-monitoring"), quyết định knowledge + context.
 * params: tham số màn hình (theo ScreenModule.paramSpec của screenKey).
 * question: câu hỏi.
 * history: các lượt trước (role user|assistant), chỉ giữ 6 lượt cuối.
 * lang: ngôn ngữ trả lời "vi" | "en" | "ja" (bỏ trống = "vi"). Câu hỏi rõ ràng bằng tiếng Anh / Nhật thì trả lời theo
 *   ngôn ngữ câu hỏi (PromptGuard.effectiveLang).
 * engine: bỏ trống / "auto" = như người dùng (Claude nếu được phép, không thì LLM nội bộ); "local" = chỉ LLM nội bộ
 *   (tab Bộ test dùng để so 2 LLM). Không có giá trị ép dùng Claude: điều kiện gửi dữ liệu ra ngoài do ClaudeProvider quyết.
 *   Câu trả lời template không phụ thuộc engine.
 */
public record AssistantChatRequest(
		String screenKey,
		Map<String, String> params,
		String question,
		List<ChatMessage> history,
		String lang,
		String engine
) {
}
