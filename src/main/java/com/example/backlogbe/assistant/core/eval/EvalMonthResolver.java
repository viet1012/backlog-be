package com.example.backlogbe.assistant.core.eval;

import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/*
 * Đổi tháng / biến theo tháng của 1 case eval sang giá trị thật, để case về "tháng đang chạy" không hỏng khi sang tháng mới.
 *   month = "current" -> tháng lúc chạy eval; yyyy-MM -> giữ nguyên; trống -> không gửi tháng
 *   Biến trong question / mustContain / mustNotContain, tính theo tháng của case (vd 2026-12):
 *     {{month}} = 2026-12, {{prevMonth}} = 2026-11, {{mm}} = 12, {{lastDay}} = 31
 * Tháng sai dạng / biến không có -> IllegalArgumentException (case đó báo lỗi, không âm thầm so chuỗi "{{...}}").
 */
final class EvalMonthResolver {

	static final String CURRENT = "current";

	private static final Pattern VARIABLE = Pattern.compile("\\{\\{\\s*(\\w+)\\s*}}");

	private EvalMonthResolver() {
	}

	static EvalCase resolve(EvalCase c, YearMonth current) {

		YearMonth month = month(c.month(), current);
		Map<String, String> variables = month == null ? Map.of() : Map.of(
				"month", month.toString(),
				"prevMonth", month.minusMonths(1).toString(),
				"mm", "%02d".formatted(month.getMonthValue()),
				"lastDay", String.valueOf(month.lengthOfMonth())
		);

		return new EvalCase(
				fill(c.question(), variables),
				month == null ? null : month.toString(),
				c.params(),
				fill(c.mustContain(), variables),
				fill(c.mustNotContain(), variables),
				c.llmCallCount(),
				c.answerSource(),
				c.answerIntent(),
				c.group(),
				fill(c.checklist(), variables)
		);
	}

	private static YearMonth month(String value, YearMonth current) {

		if (value == null || value.isBlank()) {
			return null;
		}
		if (CURRENT.equals(value.trim())) {
			return current;
		}
		try {
			return YearMonth.parse(value.trim());
		} catch (java.time.format.DateTimeParseException e) {
			throw new IllegalArgumentException("Invalid eval month (yyyy-MM or \"" + CURRENT + "\"): " + value, e);
		}
	}

	private static List<String> fill(List<String> values, Map<String, String> variables) {
		return values == null ? List.of() : values.stream().map(v -> fill(v, variables)).toList();
	}

	private static String fill(String text, Map<String, String> variables) {

		if (text == null) {
			return null;
		}

		return VARIABLE.matcher(text).replaceAll(m -> {
			String value = variables.get(m.group(1));
			if (value == null) {
				throw new IllegalArgumentException("Unknown eval variable (or case has no month): " + m.group());
			}
			return Matcher.quoteReplacement(value);
		});
	}
}
