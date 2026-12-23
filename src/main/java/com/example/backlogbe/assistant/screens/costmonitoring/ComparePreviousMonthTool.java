package com.example.backlogbe.assistant.screens.costmonitoring;

import com.example.backlogbe.assistant.core.tool.AssistantTool;
import com.example.backlogbe.dto.costmonitoring.CostChartDto;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Map;

import static com.example.backlogbe.assistant.screens.costmonitoring.CmText.t;
import static com.example.backlogbe.assistant.screens.costmonitoring.CostMonitoringSnapshot.fluct;
import static com.example.backlogbe.assistant.screens.costmonitoring.CostMonitoringSnapshot.fmt;

// =========================================================
// TOOL compare_previous_month(div, cost)
//
// Tháng trước (so với tháng đang xem): FC, Fluct, Act cuối tháng,
// Act cùng kỳ (ngày D, không quá số ngày tháng trước).
// Kèm số tháng này để model so sánh.
// "[Mức vượt FC+Inven]": tháng trước (Actual cả tháng) và tháng này (dự báo chính; tháng đã kết thúc: Actual), nguyên nhân
//   (CmText.overCause) và kết luận tháng nào vượt nhiều hơn theo K$ và theo % – test 2026-12-23 open-32: model nói tháng 11
//   "còn nặng hơn" chỉ vì đã vượt thực tế, trong khi +21.1 K$ (+13.5%) thấp hơn dự báo tháng 12 +24.2 K$ (+14.8%).
// =========================================================
@Component
@RequiredArgsConstructor
public class ComparePreviousMonthTool implements AssistantTool {

	private final CostMonitoringSnapshotLoader loader;

	@Override
	public String name() {
		return "compare_previous_month";
	}

	@Override
	public String description() {
		return "So sánh 1 khung với tháng trước: FC, FC+Inven, Actual cuối tháng trước và Actual cùng kỳ "
				+ "(cùng ngày D) tháng trước, kèm số tháng này. Dùng khi hỏi so với tháng trước.";
	}

	@Override
	public Map<String, Object> parameters() {
		return CostMonitoringToolArgs.divCostSchema(CostMonitoringSnapshot.COSTS, Map.of());
	}

	@Override
	public String execute(Map<String, Object> args, Map<String, String> screenParams, String lang) {

		String div = CostMonitoringToolArgs.div(args, screenParams);
		String cost = CostMonitoringToolArgs.cost(args, CostMonitoringSnapshot.COSTS, screenParams);

		CostMonitoringSnapshot current = loader.load(screenParams);
		// PL TGT không dùng ở đây -> tháng trước để SP tự chọn tuần Simu
		CostMonitoringSnapshot previous = loader.load(current.month().minusMonths(1).toString(), null);

		CostChartDto cur = current.find(div, cost);
		CostChartDto prev = previous.find(div, cost);

		// Ngày có actual mới nhất của CHÍNH khung này (RM chậm hơn T&SL 1 ngày) – audit 2026-11-10: MOLD RM lấy ngày D
		// của T&SL nên "Actual đến ngày D" trống
		int last = cur != null ? current.lastActualDay(cur) : 0;
		int d = last > 0 ? Math.min(last, current.d()) : current.d();
		int prevDay = Math.min(d, previous.n());

		StringBuilder sb = new StringBuilder();

		String noData = t(lang, "Không có dữ liệu", "No data");

		sb.append(div).append(' ').append(cost).append(t(lang, "|Đơn vị=K$", "|Unit=K$")).append('\n');

		// Tháng đang xem
		// Kỳ so sánh ghi rõ ngày đầu–cuối 2 tháng (audit 2026-11-17: nhãn "Đến ngày (D)" bị model lẫn với D chung
		// của màn hình, trả "hôm nay (16/11) vs 10/10" trong khi tool tính 01–10 của cả 2 tháng)
		sb.append(t(lang, "Kỳ so sánh=", "Compared period=")).append(period(current, d, previous, prevDay)).append('\n');

		sb.append(t(lang, "[Tháng này] ", "[This month] ")).append(current.month())
				.append(t(lang, "|Số ngày trong tháng (N)=", "|Days in month (N)=")).append(current.n());
		if (cur == null) {
			sb.append('|').append(noData).append('\n');
		} else {
			sb.append("|FC=").append(fmt(cur.fcTgt()))
					.append("|FC+Inven=").append(fmt(fluct(cur)))
					.append(t(lang, "|Actual cùng kỳ=", "|Actual same period=")).append(fmt(current.actAt(cur, d)))
					.append('\n');
		}

		// Tháng trước: Actual cả tháng và Actual cùng kỳ (đến cùng ngày)
		sb.append(t(lang, "[Tháng trước] ", "[Previous month] ")).append(previous.month())
				.append(t(lang, "|Số ngày trong tháng=", "|Days in month=")).append(previous.n());
		if (prev == null) {
			sb.append('|').append(noData);
		} else {
			sb.append("|FC=").append(fmt(prev.fcTgt()))
					.append("|FC+Inven=").append(fmt(fluct(prev)))
					.append(t(lang, "|Actual cả tháng=", "|Actual full month=")).append(fmt(prev.actMtdLatest()))
					.append(t(lang, "|Actual cùng kỳ=", "|Actual same period="))
					.append(fmt(previous.actAt(prev, prevDay)));
		}

		// Chênh tính sẵn (từ số đã làm tròn 1 chữ số) – audit 2026-11-10: model tự trừ FC, không nêu chênh cùng kỳ
		if (cur != null && prev != null) {
			Double curAct = current.actAt(cur, d);
			Double prevAct = previous.actAt(prev, prevDay);
			Double actDiff = CmText.subR1(curAct, prevAct);
			Double prevActR = CmText.r1(prevAct);
			Double actPct = actDiff == null || prevActR == null || prevActR == 0 ? null : actDiff / prevActR * 100;

			sb.append('\n').append(t(lang, "[Chênh tháng này − tháng trước]", "[This month − previous month]"))
					.append("|FC=").append(CmText.signedK(CmText.subR1(cur.fcTgt(), prev.fcTgt())))
					.append("|FC+Inven=").append(CmText.signedK(CmText.subR1(fluct(cur), fluct(prev))))
					.append(t(lang, "|Actual cùng kỳ=", "|Actual same period=")).append(CmText.signedK(actDiff))
					.append(actPct == null ? "" : " (" + CmText.signedPct1(actPct) + ")")
					.append(t(lang, "|Kết luận cùng kỳ=", "|Same-period conclusion="))
					.append(actDiff == null ? ""
							: actDiff > 0 ? t(lang, "tháng này chi nhiều hơn", "spending higher this month")
							: actDiff < 0 ? t(lang, "tháng này chi ít hơn", "spending lower this month")
							: t(lang, "bằng nhau", "equal"));

			appendExcess(sb, CostMonitoringAssessment.of(previous, prev), CostMonitoringAssessment.of(current, cur), lang);
		}

		return sb.toString().trim();
	}

	// Mức vượt FC+Inven có dấu (âm = còn trong FC+Inven): k = K$, pct = % so với FC+Inven
	private record Excess(Double k, Double pct) {

		// Tháng đã kết thúc: Actual; tháng đang diễn ra: dự báo chính
		static Excess of(CostMonitoringAssessment a) {
			return a.closed()
					? new Excess(CmText.subR1(a.act(), a.fluct()), a.actOverPct())
					: new Excess(a.estimateOver(), a.estimateOverPct());
		}

		boolean known() {
			return k != null && pct != null;
		}

		String text() {
			return CmText.signedK(k) + " (" + CmText.signedPct1(pct) + ")";
		}
	}

	private static void appendExcess(
			StringBuilder sb, CostMonitoringAssessment prev, CostMonitoringAssessment cur, String lang) {

		// Tháng trước chưa kết thúc (đang xem tháng tương lai) hoặc thiếu số: không so
		Excess p = prev.closed() ? Excess.of(prev) : new Excess(null, null);
		Excess c = Excess.of(cur);

		if (!p.known() || !c.known()) {
			return;
		}

		sb.append('\n').append(t(lang, "[Mức vượt FC+Inven] Tháng trước (Actual cả tháng)=",
						"[Excess over FC+Inven] Previous month (Actual, full month)=")).append(p.text())
				.append(cause(prev, lang))
				.append(cur.closed()
						? t(lang, "|Tháng này (Actual cả tháng)=", "|This month (Actual, full month)=")
						: t(lang, "|Tháng này (dự báo cuối tháng, chưa phải Actual)=", "|This month (month-end forecast, not Actual)="))
				.append(c.text())
				// Khung đã vượt giữa tháng: overCause tính trên Actual, không khớp số dự báo ở dòng này
				.append(cur.closed() || !cur.alreadyOver() ? cause(cur, lang) : "")
				.append(t(lang, "|Kết luận mức vượt=", "|Excess conclusion=")).append(verdict(p, c, lang));
	}

	private static String cause(CostMonitoringAssessment a, String lang) {
		String cause = CmText.overCause(a, lang);
		return cause == null ? "" : t(lang, ", nguyên nhân: ", ", cause: ") + cause;
	}

	private static String verdict(Excess prev, Excess cur, String lang) {

		boolean prevOver = prev.k() > 0;
		boolean curOver = cur.k() > 0;

		if (!prevOver || !curOver) {
			return !prevOver && !curOver ? t(lang, "cả hai tháng đều không vượt", "neither month is above FC+Inven")
					: prevOver ? t(lang, "chỉ tháng trước vượt", "only the previous month is above FC+Inven")
					: t(lang, "chỉ tháng này vượt", "only this month is above FC+Inven");
		}

		int byK = Double.compare(cur.k(), prev.k());
		int byPct = Double.compare(cur.pct(), prev.pct());

		if (byK == byPct) {
			return t(lang, "cả hai tháng đều vượt; ", "both months are above FC+Inven; ") + heavier(byK, lang)
					+ t(lang, " (cả K$ và %)", " (both K$ and %)");
		}

		return t(lang, "cả hai tháng đều vượt; theo K$: ", "both months are above FC+Inven; by K$: ") + heavier(byK, lang)
				+ t(lang, "; theo %: ", "; by %: ") + heavier(byPct, lang);
	}

	private static String heavier(int compare, String lang) {
		return compare > 0 ? t(lang, "tháng này vượt nhiều hơn", "this month is further above")
				: compare < 0 ? t(lang, "tháng trước vượt nhiều hơn", "the previous month was further above")
				: t(lang, "hai tháng vượt bằng nhau", "both months are equally above");
	}

	// "01–10/11 vs 01–10/10" (tháng này vs tháng trước, cùng số ngày)
	static String period(CostMonitoringSnapshot current, int d, CostMonitoringSnapshot previous, int prevDay) {
		return String.format(Locale.ROOT, "01–%02d/%02d vs 01–%02d/%02d",
				d, current.month().getMonthValue(), prevDay, previous.month().getMonthValue());
	}
}
