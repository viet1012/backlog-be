package com.example.backlogbe.assistant.core.chat;

import com.example.backlogbe.assistant.core.screen.ScreenRegistry;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.text.Normalizer;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

// =========================================================
// CÂU HỎI TIẾNG NHẬT -> BẢN TỪ KHÓA NỘI BỘ
//
// Các bước nhận diện (tháng, loại câu hỏi, pre-fetch) chỉ biết từ khóa tiếng Việt / Anh. normalize() tạo 1 bản của câu
// hỏi dùng RIÊNG cho các bước đó; LLM và audit vẫn nhận câu gốc.
//   1. NFKC: chữ / số toàn khổ -> thường ("ＰＲＥＳＳ" -> "PRESS").
//   2. Ngày kiểu Nhật (tháng trước, ngày sau) -> ngày/tháng: "12/1", "12月1日" -> "1/12"; "12月" -> "tháng 12";
//      "直近3ヶ月" -> "last 3 months". Số đầu > 12 ("14/12") không phải tháng -> giữ nguyên.
//   3. Từ chung (WORDS) + từ riêng màn hình (resources/assistant/screens/{screenKey}/glossary-ja.json, không bắt buộc)
//      -> từ khóa tiếng Anh. Từ dài được xét trước.
//   4. Chèn khoảng trắng giữa chữ Latin / số và chữ Nhật ("T&SLは" -> "T&SL は"): từ khóa khớp nguyên từ.
// =========================================================
@Slf4j
@Component
@RequiredArgsConstructor
public class JapaneseQuestionNormalizer {

	private static final String GLOSSARY_PATH = "assistant/screens/%s/glossary-ja.json";

	private static final String JAPANESE = "\\p{IsHiragana}\\p{IsKatakana}\\p{IsHan}ー々";
	private static final Pattern JAPANESE_CHAR = Pattern.compile("[" + JAPANESE + "]");

	private static final Pattern BOUNDARY = Pattern.compile(
			"(?<=[A-Za-z0-9%])(?=[" + JAPANESE + "])|(?<=[" + JAPANESE + "])(?=[A-Za-z0-9])");

	private static final String Y = "(20\\d{2})";
	private static final String M = "(1[0-2]|0?[1-9])";
	private static final String D = "(3[01]|[12]\\d|0?[1-9])";

	// 1 lượt duy nhất: kết quả đã đổi ("1/12") không bị đổi lại. Nhóm theo thứ tự các nhánh trong replaceDate
	private static final Pattern DATE = Pattern.compile(
			"(?<!\\d)" + Y + "(?:年|/)\\s*" + M + "(?:月|/)\\s*" + D + "(?:日|(?!\\d))"                  // 1-3
					+ "|(?<!\\d)" + Y + "年\\s*" + M + "月"                                              // 4-5
					+ "|(?<!\\d)" + M + "月\\s*" + D + "日"                                              // 6-7
					+ "|(?<!\\d)" + M + "月?\\s*(?:から|〜|~|-|–)\\s*" + M + "月(?:まで)?"                 // 8-9
					+ "|(?<!\\d)" + M + "月(?:以降|から)"                                                 // 10
					+ "|(?<!\\d)" + M + "月"                                                             // 11
					+ "|(?<![\\d/.])" + M + "/" + D + "(?![\\d/])"                                       // 12-13
					+ "|(今後|次の|向こう)?(?:過去|直近|最近|ここ|この)?の?(?<!\\d)(\\d{1,2})\\s*[ヶケかカヵ箇個]月(?!前)" // 14-15
					+ "|(?<!\\d)" + D + "日(?!間|あたり|当たり|目|まで|以降|から)"                           // 16
	);

	// Từ chung, không thuộc nghiệp vụ màn hình nào
	private static final Map<String, String> WORDS = Map.ofEntries(
			Map.entry("なぜ", "why"), Map.entry("何故", "why"), Map.entry("どうして", "why"),
			Map.entry("理由", "why"), Map.entry("原因", "why"), Map.entry("要因", "why"),
			Map.entry("比較", "compare"), Map.entry("比べ", "compare"),
			Map.entry("一番", "most"), Map.entry("最も", "most"), Map.entry("最大", "most"), Map.entry("最多", "most"),
			Map.entry("最高", "highest"),
			Map.entry("いくら", "how much"), Map.entry("どのくらい", "how much"), Map.entry("どれくらい", "how much"),
			Map.entry("どれだけ", "how much"),
			Map.entry("いつも", ""), Map.entry("いつ", "when"), Map.entry("もし", "if"), Map.entry("仮に", "if"),
			Map.entry("要約", "summary"), Map.entry("まとめ", "summary"), Map.entry("概要", "summary"),
			Map.entry("推移", "trend"), Map.entry("傾向", "trend"), Map.entry("トレンド", "trend"),
			Map.entry("残り", "remaining"),
			Map.entry("今日", "today"), Map.entry("本日", "today"), Map.entry("昨日", "yesterday"),
			Map.entry("今週", "this week"), Map.entry("先週", "last week"),
			Map.entry("今月", "this month"), Map.entry("当月", "this month"),
			Map.entry("先月", "last month"), Map.entry("前月", "last month"), Map.entry("来月", "next month"),
			Map.entry("月末", "end of month"), Map.entry("今四半期", "this quarter"), Map.entry("前四半期", "last quarter"),
			Map.entry("今年", "this year"), Map.entry("年初から", "year to date"), Map.entry("年初来", "year to date"),
			Map.entry("1日あたり", "per day"), Map.entry("1日当たり", "per day"),
			Map.entry("毎日", "daily"), Map.entry("日別", "daily"), Map.entry("日ごと", "daily")
	);

	private final ScreenRegistry screenRegistry;
	private final ObjectMapper objectMapper;

	private record Glossary(Pattern pattern, Map<String, String> words) {
	}

	private final Glossary common = glossary(Map.of());
	private final Map<String, Glossary> byScreen = new HashMap<>();

	@PostConstruct
	void loadGlossaries() throws IOException {

		for (String screenKey : screenRegistry.screenKeys()) {

			ClassPathResource resource = new ClassPathResource(GLOSSARY_PATH.formatted(screenKey));

			if (!resource.exists()) {
				continue;
			}

			try (InputStream in = resource.getInputStream()) {
				Map<String, String> words = objectMapper.readValue(in, new TypeReference<LinkedHashMap<String, String>>() {
				});
				if (words != null) {
					byScreen.put(screenKey, glossary(words));
				}
			}
		}

		log.info("Assistant Japanese glossaries loaded: {}", byScreen.keySet());
	}

	private static Glossary glossary(Map<String, String> screenWords) {

		Map<String, String> words = new HashMap<>(WORDS);
		screenWords.forEach((ja, keyword) -> words.put(nfkc(ja), keyword));

		return new Glossary(Pattern.compile(words.keySet().stream()
				.sorted(Comparator.comparingInt(String::length).reversed())
				.map(JapaneseQuestionNormalizer::wordRegex)
				.collect(Collectors.joining("|"))), words);
	}

	// "月末" trong "12月末", "1日あたり" trong "11日あたり": số đứng trước thuộc về ngày / tháng
	private static String wordRegex(String word) {
		boolean partOfDate = word.startsWith("月") || Character.isDigit(word.charAt(0));
		return (partOfDate ? "(?<!\\d)" : "") + Pattern.quote(word);
	}

	static boolean hasJapanese(String text) {
		return text != null && JAPANESE_CHAR.matcher(text).find();
	}

	/**
	 * @return bản từ khóa của câu tiếng Nhật; câu không có chữ Nhật -> nguyên câu
	 */
	public String normalize(String question, String screenKey) {

		if (!hasJapanese(question)) {
			return question;
		}

		Glossary glossary = screenKey != null ? byScreen.getOrDefault(screenKey, common) : common;

		// "1日あたり" có số ngày giả -> đổi từ trước, ngày sau
		String q = glossary.pattern().matcher(nfkc(question))
				.replaceAll(m -> Matcher.quoteReplacement(" " + glossary.words().get(m.group()) + " "));
		q = DATE.matcher(q).replaceAll(m -> Matcher.quoteReplacement(" " + replaceDate(m) + " "));
		q = BOUNDARY.matcher(q).replaceAll(" ");

		return q.replaceAll("\\s+", " ").trim();
	}

	private static String replaceDate(MatchResult m) {

		if (m.group(1) != null) {
			return m.group(3) + "/" + m.group(2) + "/" + m.group(1);
		}
		if (m.group(4) != null) {
			return m.group(5) + "/" + m.group(4);
		}
		if (m.group(6) != null) {
			return m.group(7) + "/" + m.group(6);
		}
		if (m.group(8) != null) {
			return "tháng " + m.group(8) + " đến tháng " + m.group(9);
		}
		if (m.group(10) != null) {
			return "từ tháng " + m.group(10);
		}
		if (m.group(11) != null) {
			return "tháng " + m.group(11);
		}
		if (m.group(12) != null) {
			return m.group(13) + "/" + m.group(12);
		}
		if (m.group(15) != null) {
			return (m.group(14) != null ? "next " : "last ") + m.group(15) + " months";
		}
		return "ngày " + m.group(16);
	}

	private static String nfkc(String text) {
		return Normalizer.normalize(text, Normalizer.Form.NFKC);
	}
}
