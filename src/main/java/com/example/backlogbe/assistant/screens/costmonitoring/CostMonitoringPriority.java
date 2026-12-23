package com.example.backlogbe.assistant.screens.costmonitoring;

import com.example.backlogbe.dto.costmonitoring.CostChartDto;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static com.example.backlogbe.assistant.screens.costmonitoring.CmText.t;

// =========================================================
// KHUNG NÊN TẬP TRUNG (câu "chỉ được chọn 1 khung thì chọn khung nào")
//
// Chọn bằng code để mọi ngôn ngữ / mọi lần hỏi ra cùng 1 khung (test câu mở 2026-12-23: tiếng Việt chọn PRESS T&SL,
// tiếng Anh chọn PRESS RM). Tiêu chí người dùng đồng ý 2026-12-23:
//   mức vượt K$ lớn nhất trong các khung chưa vượt thực tế và cần giảm ≤ 50% phần dự kiến còn chi (bằng K$ -> % nhỏ hơn trước).
//   Không khung nào ≤ 50%        -> khung cần giảm ít % nhất.
//   Mọi khung vượt đã vượt thực tế -> khung có mức vượt K$ lớn nhất.
// =========================================================
final class CostMonitoringPriority {

	static final double MAX_CUT_PCT = 50.0;

	private CostMonitoringPriority() {
	}

	private record Row(String name, double over, double cutPct) {
	}

	/*
	 * 1 dòng context; không có khung dự báo vượt -> null:
	 *   "Khung nên tập trung (mức vượt lớn nhất trong các khung cần giảm không quá 50% phần dự kiến còn chi)=PRESS T&SL
	 *    (cần giảm 24.2 K$, bằng 44.6% phần dự kiến còn chi; còn kéo về được nhưng khó)|Đứng thứ hai=…
	 *    |Cần giảm trên 50%=MOLD RM (…)|Đã vượt thực tế, không kéo về được=PRESS OT, GUIDE OT"
	 */
	static String line(CostMonitoringSnapshot snapshot, String lang) {

		List<Row> within = new ArrayList<>();
		List<Row> beyond = new ArrayList<>();
		List<Row> already = new ArrayList<>();

		for (CostChartDto chart : snapshot.response().charts()) {

			CostMonitoringAssessment a = CostMonitoringAssessment.of(snapshot, chart);
			String name = CostMonitoringSnapshot.divName(chart.div()) + " " + chart.chart();

			if (a.alreadyOver()) {
				Double over = CmText.subR1(a.act(), a.fluct());
				already.add(new Row(name, over != null ? over : 0, 0));
				continue;
			}

			Double over = a.estimateOver();
			Double pct = CmText.r1(a.cutNeededPct());

			if (over != null && over > 0 && pct != null) {
				(pct <= MAX_CUT_PCT ? within : beyond).add(new Row(name, over, pct));
			}
		}

		within.sort(Comparator.comparingDouble(Row::over).reversed().thenComparingDouble(Row::cutPct));
		beyond.sort(Comparator.comparingDouble(Row::cutPct));
		already.sort(Comparator.comparingDouble(Row::over).reversed());

		List<Row> ranked = new ArrayList<>(within);
		ranked.addAll(beyond);

		if (ranked.isEmpty() && already.isEmpty()) {
			return null;
		}

		StringBuilder sb = new StringBuilder(t(lang, "Khung nên tập trung (", "Frame to focus on ("));

		if (ranked.isEmpty()) {
			return sb.append(t(lang, "mọi khung vượt đều đã vượt thực tế, chọn mức vượt lớn nhất)=",
							"every frame above is already over, largest excess)="))
					.append(already.get(0).name()).append(t(lang, " (đã vượt ", " (already over by ")).append(CmText.k1(already.get(0).over()))
					.append(t(lang, ", giảm chi chỉ làm mức vượt nhỏ lại)", ", cutting only makes the excess smaller)")).toString();
		}

		sb.append(within.isEmpty()
						? t(lang, "không khung nào cần giảm dưới 50%, chọn khung cần giảm ít % nhất)=",
						"no frame needs a cut under 50%, smallest % cut)=")
						: t(lang, "mức vượt lớn nhất trong các khung cần giảm không quá 50% phần dự kiến còn chi)=",
						"largest excess among frames needing a cut of at most 50% of expected remaining spending)="))
				.append(text(ranked.get(0), lang));

		if (ranked.size() > 1) {
			sb.append(t(lang, "|Đứng thứ hai=", "|Second=")).append(text(ranked.get(1), lang));
		}

		List<Row> hard = beyond.stream().filter(r -> ranked.indexOf(r) > 1).toList();
		if (!hard.isEmpty()) {
			sb.append(t(lang, "|Cần giảm trên 50%=", "|Cut above 50%="))
					.append(String.join(", ", hard.stream().map(r -> text(r, lang)).toList()));
		}

		if (!already.isEmpty()) {
			sb.append(t(lang, "|Đã vượt thực tế, không kéo về được=", "|Already over, no longer recoverable="))
					.append(String.join(", ", already.stream().map(Row::name).toList()));
		}

		return sb.toString();
	}

	private static String text(Row r, String lang) {
		return r.name() + t(lang, " (cần giảm ", " (cut needed ") + CmText.k1(r.over()) + t(lang, ", bằng ", ", ")
				+ CmText.pct1(r.cutPct()) + t(lang, " phần dự kiến còn chi; ", " of expected remaining spending; ")
				+ CmText.recoverLevel(r.cutPct(), lang) + ")";
	}
}
