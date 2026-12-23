package com.example.backlogbe.assistant.core.api.dto;

/*
 * POST /api/assistant/translate
 * screenKey: màn hình của câu trả lời (quyết định có được dùng Claude không + nhãn thay mã nội bộ).
 * text: câu trả lời của trợ lý cần dịch (Markdown).
 * lang: ngôn ngữ đích "vi" | "en" | "ja" (bắt buộc).
 */
public record AssistantTranslateRequest(
		String screenKey,
		String text,
		String lang
) {
}
