package com.example.backlogbe.assistant.core.api.dto;

// POST /api/assistant/translate
//   text: bản dịch (Markdown); lang: ngôn ngữ đích
public record AssistantTranslateResponse(
		String text,
		String lang
) {
}
