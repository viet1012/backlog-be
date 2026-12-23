package com.example.backlogbe.assistant.screens.costmonitoring;

import com.example.backlogbe.assistant.core.screen.AnswerGuide;

import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.example.backlogbe.assistant.screens.costmonitoring.CmText.t;

// =========================================================
// CÂU HỎI NỐI TIẾP (có lượt trước trong hội thoại)
//
// Test câu mở 2026-12-23: "Vật tư nào góp nhiều nhất vào phần đó?" (sau câu về PRESS RM) bị template vật tư trả cho mọi khung,
// "Tóm lại trong 1 câu để tôi báo sếp" (sau câu về MOLD RM) bị template tóm tắt trả cho cả nhà máy. Template chỉ đọc câu hiện
// tại, nên câu phụ thuộc lượt trước phải qua LLM (có lịch sử hội thoại), kèm khung đang nói tới do code xác định.
//
// Nối tiếp = KHÔNG nêu đủ khung (bộ phận + loại chi phí) VÀ có 1 trong các dấu hiệu:
//   REF    "phần đó", "việc thứ hai", "vừa nói", "that item"…
//   LIKE   "có bị như vậy không" (trừ "cứ chi như vậy": dự báo theo tốc độ chi, câu độc lập)
//   BARE   cả câu chỉ là "Vì sao vậy?", "Nguyên nhân chính là gì?"
//   SHORT  "tóm lại", "ngắn gọn hơn" (trừ khi nêu phạm vi: "tóm lại tình hình tháng này")
//   OTHER  "còn GUIDE thì sao?": 1 nửa khung ở câu này, nửa kia ở lượt trước; không ghép đủ khung -> xử lý như câu độc lập
// Câu tự đủ nghĩa vẫn dùng template dù hội thoại đã có lượt trước.
// =========================================================
final class CostMonitoringFollowUp {

	static final String FOLLOW_UP = "open_follow_up";

	private CostMonitoringFollowUp() {
	}

	// Có dấu: "phần đó" khác "phần do" (bỏ dấu thì trùng nhau)
	private static final Pattern REF = CostMonitoringQuestion.word(
			"(?:phần|khoản|khung|việc|cái|món|số|ngày|bộ phận|loại|vật tư|máy|mục|chỗ|nguyên nhân|điều) (?:đó|đấy|ấy|kia)"
					+ "|(?:việc|món|khoản) này"
					+ "|(?:vừa|mới) (?:nói|nêu|kể|đề xuất|phân tích)|(?:ở|bên) trên");
	// Câu gõ không dấu / tiếng Anh
	private static final Pattern REF_FOLDED = CostMonitoringQuestion.word(
			"(?:phan|khoan|viec|cai|mon|vat tu|khung) do(?=\\s*\\??$)"
					+ "|(?:viec|y|muc|mon|cai|buoc|de xuat) thu (?:nhat|hai|ba|tu|[1-4])"
					+ "|(?:that|those|this) (?:part|item|one|amount|frame|chart|action|step)s?"
					+ "|(?:second|third|first) (?:one|action|item|step)|you (?:just )?(?:said|mentioned|suggested)");
	private static final Pattern LIKE = CostMonitoringQuestion.word(
			"(?<!chi )(?<!tieu )(?<!xai )(?<!cu )(?<!giu )(?<!toc do )nhu (?:vay|the)(?! nao)|like that");
	private static final Pattern BARE = Pattern.compile(
			"^(?:vi sao|tai sao|sao|why)(?: (?:vay|the|lai the|lai vay|a|is that|so))?\\s*\\??$"
					+ "|^(?:the |vay )?nguyen nhan(?: chinh)?(?: (?:la gi|do dau|la do dau|o dau))?\\s*\\??$");
	private static final Pattern SHORT = CostMonitoringQuestion.word(
			"tom lai|noi gon(?: lai)?|ngan gon hon|gon hon|rut gon lai|tom gon(?: lai)?|tom tat lai|in short|sum (?:it|that) up|to sum up|shorter");
	// Nêu phạm vi rộng: không còn nói về khung của lượt trước
	private static final Pattern SCOPE = CostMonitoringQuestion.word(
			"thang nay|thang truoc|tat ca|toan bo|nhamay|cac khung|cac bo phan|moi khung|(?:3|ba) bo phan|tinh hinh|chi phi|this month|all|every|overall");
	private static final Pattern ONE_SENTENCE = CostMonitoringQuestion.word("(?:1|mot) cau|(?:1|one|a single) sentence");
	private static final Pattern OTHER = CostMonitoringQuestion.word("con .+? thi sao|(?:what|how) about .+");

	// previousQuestions: các câu người dùng đã hỏi (cũ -> mới). null = không phải câu nối tiếp
	static AnswerGuide guide(String question, List<String> previousQuestions, Map<String, String> params, String lang) {

		if (question == null || previousQuestions == null || previousQuestions.isEmpty()) {
			return null;
		}

		String f = CostMonitoringIntentClassifier.fold(question);
		List<String> divs = CostMonitoringQuestion.divs(f);
		List<String> costs = CostMonitoringQuestion.costs(f);

		if ((!divs.isEmpty() && !costs.isEmpty()) || divs.size() > 1 || costs.size() > 1) {
			return null;
		}

		boolean partial = !divs.isEmpty() || !costs.isEmpty();
		Matcher other = OTHER.matcher(f);
		String sign = REF.matcher(CostMonitoringQuestion.normalize(question)).find() || REF_FOLDED.matcher(f).find() ? "ref"
				: LIKE.matcher(f).find() ? "like"
				: BARE.matcher(f).find() ? "bare"
				: SHORT.matcher(f).find() && !SCOPE.matcher(f).find() ? "short"
				: partial && other.find() ? "other" : null;

		if (sign == null) {
			return null;
		}

		CostMonitoringFocus frame = frame(previousQuestions, divs, costs, params);

		if (frame == null && "other".equals(sign)) {
			return null;
		}

		String name = frame == null ? null : frame.div() + " " + frame.cost();
		String conclusion = t(lang, "[Câu hỏi nối tiếp lượt trước", "[Follow-up to the previous turn")
				+ (name == null ? "" : t(lang, "; khung đang nói tới: ", "; frame in question: ") + name) + "]\n"
				+ t(lang,
				"Chỉ thị: hiểu câu hỏi theo hội thoại phía trên, trả lời đúng phần đang nói tới"
						+ (name == null ? "" : " của " + name)
						+ "; không chuyển sang mọi khung, không hỏi lại khung nào. Cần số chưa có thì gọi tool. Số lấy theo dữ liệu "
						+ "hiện tại; khác số ở lượt trước thì nói rõ dữ liệu vừa cập nhật.",
				"Instruction: read the question in light of the conversation above and answer exactly the part in question"
						+ (name == null ? "" : " for " + name)
						+ "; do not switch to all frames, do not ask which frame. Call tools for missing numbers. Use current data; if a "
						+ "number differs from the previous turn, say the data has just been updated.")
				// Test 2026-12-23 open-31: đúng 1 câu nhưng 9 con số, không báo sếp được
				+ (!ONE_SENTENCE.matcher(f).find() ? "" : t(lang,
				" Viết đúng 1 câu, khoảng 35 từ trở xuống, TỐI ĐA 2 con số: mức vượt / dự báo vượt (hoặc còn dư) so với FC+Inven theo K$, "
						+ "và 1 số nữa nếu cần (ngày dự kiến vượt hoặc % vượt). Nguyên nhân, mức khó kéo về chỉ nói bằng lời. "
						+ "KHÔNG kèm Actual, FC, FC+Inven, số cuối tháng hay số tách nguyên nhân. "
						// Lượt 11:01: "dự báo vượt +23.6 K$ từ 24/12" -> đọc thành vượt 23.6 K$ ngay ngày 24/12
						+ "Mức dự báo vượt là số ở CUỐI THÁNG, ngày dự kiến vượt là ngày BẮT ĐẦU vượt: nêu cả 2 thì tách rõ "
						+ "(\"dự báo cuối tháng vượt FC+Inven … K$, bắt đầu vượt từ ngày …\"), CẤM viết \"vượt … K$ từ ngày …\".",
				" Write exactly 1 sentence, about 30 words at most, with AT MOST 2 numbers: the excess / forecast excess (or headroom) vs "
						+ "FC+Inven in K$, plus one more if needed (expected crossing date or % over). State cause and difficulty in words "
						+ "only. Do NOT add Actual, FC, FC+Inven, the month-end total or the cause split. The forecast excess is the MONTH-END "
						+ "amount and the crossing date is when the excess STARTS: if you give both, keep them apart (\"forecast to end the "
						+ "month … K$ over FC+Inven, crossing it from …\"); never write \"over by … K$ from <date>\"."));

		return new AnswerGuide(conclusion, false, FOLLOW_UP, null, List.of(),
				"open=" + FOLLOW_UP + "; sign=" + sign + "; frame=" + (name == null ? "-" : name) + "; template=no");
	}

	// Khung đang nói tới: đi từ câu cũ tới câu mới, mỗi câu thay phần nó nêu (bộ phận / loại chi phí); câu về nhiều khung
	// hoặc cả tháng -> bỏ khung cũ. Bắt đầu từ ô drawer (nếu có). Không đủ 2 phần -> null
	private static CostMonitoringFocus frame(
			List<String> previousQuestions, List<String> divs, List<String> costs, Map<String, String> params) {

		CostMonitoringFocus drawer = CostMonitoringFocus.from(params);
		String div = drawer == null ? null : drawer.div();
		String cost = drawer == null ? null : drawer.cost();

		for (String previous : previousQuestions) {

			String f = CostMonitoringIntentClassifier.fold(previous);
			List<String> d = CostMonitoringQuestion.divs(f);
			List<String> c = CostMonitoringQuestion.costs(f);

			if (d.size() > 1 || c.size() > 1 || CostMonitoringQuestion.asksOtherFrames(CostMonitoringQuestion.normalize(previous))
					|| (d.isEmpty() && c.isEmpty() && SCOPE.matcher(f).find())) {
				div = null;
				cost = null;
				continue;
			}

			div = d.isEmpty() ? div : d.get(0);
			cost = c.isEmpty() ? cost : c.get(0);
		}

		div = divs.isEmpty() ? div : divs.get(0);
		cost = costs.isEmpty() ? cost : costs.get(0);

		return div == null || cost == null ? null : new CostMonitoringFocus(div, cost);
	}
}
