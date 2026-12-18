package com.mentalbridge.care.support;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.mentalbridge.care.assessment.ScreeningLevel;

@Component
class DraftScreeningBandExplanationCatalog {

	static final String CONTENT_VERSION = "mb-screening-band-explanation-vi-vn-v1-draft.2";

	private static final Map<String, Map<ScreeningLevel, String>> EXPLANATIONS = Map.of(
			"PHQ9", Map.of(
					ScreeningLevel.MINIMAL, "Trong 2 tuần qua, kết quả ghi nhận ít dấu hiệu liên quan đến trầm cảm. Một số thay đổi về tâm trạng, giấc ngủ hoặc năng lượng vẫn có thể xuất hiện, nhưng tổng mức độ triệu chứng ở mức thấp.",
					ScreeningLevel.MILD, "Bạn có thể trải qua những thay đổi như buồn chán, giảm hứng thú, mệt mỏi hoặc khó ngủ. Các dấu hiệu này có thể xuất hiện rải rác hoặc lặp lại thường xuyên ở một vài khía cạnh, khiến sinh hoạt đôi lúc cần nhiều nỗ lực hơn.",
					ScreeningLevel.MODERATE, "Kết quả cho thấy mức độ triệu chứng đáng kể hơn, với một số dấu hiệu có thể lặp lại nhiều ngày hoặc nhiều dấu hiệu cùng xuất hiện. Những thay đổi về tâm trạng, động lực, giấc ngủ và khả năng tập trung có thể khiến học tập, công việc hoặc sinh hoạt trở nên khó khăn hơn.",
					ScreeningLevel.MODERATELY_SEVERE, "Kết quả phản ánh nhiều dấu hiệu trầm cảm và tần suất triệu chứng tương đối cao. Những khó khăn về năng lượng, hứng thú hoặc tâm trạng có thể ảnh hưởng rõ rệt đến việc bắt đầu và duy trì các hoạt động thường ngày.",
					ScreeningLevel.SEVERE, "Kết quả ghi nhận nhiều dấu hiệu trầm cảm, trong đó có những biểu hiện xuất hiện rất thường xuyên. Việc duy trì sinh hoạt, học tập, làm việc, chăm sóc bản thân hoặc các mối quan hệ có thể trở nên đặc biệt khó khăn."),
			"GAD7", Map.of(
					ScreeningLevel.MINIMAL, "Trong 2 tuần qua, kết quả ghi nhận ít dấu hiệu lo âu. Cảm giác lo lắng, căng thẳng hoặc bất an vẫn có thể xuất hiện, nhưng tổng mức độ triệu chứng ở mức thấp.",
					ScreeningLevel.MILD, "Bạn có thể trải qua những lúc lo lắng, căng thẳng, khó thư giãn hoặc bồn chồn. Những cảm giác này có thể xuất hiện rải rác hoặc lặp lại ở một vài khía cạnh của cuộc sống.",
					ScreeningLevel.MODERATE, "Kết quả phản ánh mức độ lo âu đáng kể hơn, có thể liên quan đến việc khó kiểm soát suy nghĩ lo lắng, khó thư giãn hoặc thường xuyên căng thẳng. Những cảm giác này có thể ảnh hưởng đến khả năng tập trung, nghỉ ngơi và thực hiện các công việc thường ngày.",
					ScreeningLevel.SEVERE, "Kết quả ghi nhận nhiều dấu hiệu lo âu với tần suất cao. Những cảm giác như lo lắng khó kiểm soát, bất an hoặc bồn chồn có thể khiến việc học tập, làm việc, nghỉ ngơi và tham gia các hoạt động thường ngày trở nên khó khăn hơn đáng kể."));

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
