package com.mentalbridge.care.support;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.mentalbridge.care.assessment.ScreeningLevel;

@Component
class DraftScreeningBandExplanationCatalog {

	static final String CONTENT_VERSION = "mb-screening-band-explanation-vi-vn-v1-draft.1";

	private static final Map<String, Map<ScreeningLevel, String>> EXPLANATIONS = Map.of(
			"PHQ9", Map.of(
					ScreeningLevel.MINIMAL, "Trong 2 tuần qua, dấu hiệu trầm cảm thường ít xuất hiện hoặc chỉ thoáng qua. Sinh hoạt hằng ngày thường ít bị xáo trộn bởi những cảm giác này.",
					ScreeningLevel.MILD, "Trong 2 tuần qua, dấu hiệu trầm cảm có thể xuất hiện vào vài ngày, như buồn hoặc mệt mỏi. Việc học, làm việc, ăn ngủ thường vẫn duy trì được dù đôi lúc cần thêm sức.",
					ScreeningLevel.MODERATE, "Trong 2 tuần qua, dấu hiệu trầm cảm thường xuất hiện nhiều ngày hơn, như buồn, ít hứng thú hoặc thiếu năng lượng. Những việc quen thuộc như học, làm việc hay giữ nếp ăn ngủ có thể trở nên khó hơn.",
					ScreeningLevel.MODERATELY_SEVERE, "Trong 2 tuần qua, dấu hiệu trầm cảm thường xuất hiện khá thường xuyên và rõ hơn. Việc bắt đầu hoặc duy trì học tập, công việc và sinh hoạt có thể mất nhiều sức, nhiều việc dễ bị gián đoạn.",
					ScreeningLevel.SEVERE, "Trong 2 tuần qua, nhiều dấu hiệu trầm cảm thường xuất hiện gần như mỗi ngày. Những việc hằng ngày như ra khỏi giường, ăn ngủ, học hay làm việc có thể trở nên rất khó duy trì."),
			"GAD7", Map.of(
					ScreeningLevel.MINIMAL, "Trong 2 tuần qua, dấu hiệu lo âu thường ít xuất hiện hoặc chỉ thoáng qua. Những lo lắng này thường ít làm gián đoạn sinh hoạt hằng ngày.",
					ScreeningLevel.MILD, "Trong 2 tuần qua, dấu hiệu lo âu có thể xuất hiện vào vài ngày, như lo lắng hoặc khó thư giãn. Việc học, làm việc và nghỉ ngơi thường vẫn duy trì được dù đôi lúc thấy căng thẳng.",
					ScreeningLevel.MODERATE, "Trong 2 tuần qua, dấu hiệu lo âu thường xuất hiện nhiều ngày hơn, như khó dừng lo lắng hoặc khó thư giãn. Những cảm giác này có thể khiến việc tập trung, học, làm việc hay nghỉ ngơi khó hơn.",
					ScreeningLevel.SEVERE, "Trong 2 tuần qua, nhiều dấu hiệu lo âu thường xuất hiện rất thường xuyên, có thể gần như mỗi ngày. Lo lắng, bồn chồn hoặc căng thẳng có thể làm gián đoạn rõ rệt việc học, làm việc và nghỉ ngơi."));

	private static final Map<String, List<String>> ITEM_LABELS = Map.of(
			"PHQ9", List.of("ít hứng thú, ít niềm vui", "buồn, chán nản, vô vọng",
					"khó ngủ hoặc ngủ quá nhiều", "mệt mỏi, thiếu năng lượng", "kém ăn hoặc ăn quá nhiều",
					"cảm giác tồi tệ về bản thân", "khó tập trung", "chậm chạp hoặc bồn chồn hơn thường ngày"),
			"GAD7", List.of("hồi hộp, lo lắng hoặc cáu kỉnh", "khó dừng hoặc kiểm soát lo lắng",
					"lo quá nhiều về nhiều việc", "khó thư giãn", "bồn chồn, khó ngồi yên", "dễ bực mình, cáu kỉnh",
					"sợ điều tồi tệ xảy ra"));

	String explanation(String instrument, ScreeningLevel level) {
		var levels = EXPLANATIONS.get(instrument);
		if (levels == null || !levels.containsKey(level)) throw new IllegalArgumentException("Unsupported screening band");
		return levels.get(level);
	}

	AnswerHighlights highlights(String instrument, List<Answer> answers) {
		var labels = ITEM_LABELS.get(instrument);
		if (labels == null) throw new IllegalArgumentException("Unsupported screening instrument");
		var ordered = answers.stream().filter(answer -> answer.itemNumber() > 0 && answer.itemNumber() <= labels.size())
				.sorted(Comparator.comparingInt(Answer::itemNumber)).toList();
		return new AnswerHighlights(
				ordered.stream().filter(answer -> answer.value() == 2 || answer.value() == 3).limit(4)
						.map(answer -> labels.get(answer.itemNumber() - 1)).toList(),
				ordered.stream().filter(answer -> answer.value() == 0).limit(4)
						.map(answer -> labels.get(answer.itemNumber() - 1)).toList());
	}

	record Answer(int itemNumber, int value) { }
	public record AnswerHighlights(List<String> frequent, List<String> fine) { }
}
