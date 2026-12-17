package com.mentalbridge.care.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.mentalbridge.care.assessment.ScreeningLevel;
import com.mentalbridge.care.support.DraftScreeningBandExplanationCatalog.Answer;

class DraftCombinedScreeningMeaningBandExplanationTests {

	private final DraftScreeningBandExplanationCatalog catalog = new DraftScreeningBandExplanationCatalog();

	static Stream<Arguments> bands() {
		return Stream.of("PHQ9", "GAD7").flatMap(instrument -> Stream.of(ScreeningLevel.values())
				.filter(level -> !instrument.equals("GAD7") || level != ScreeningLevel.MODERATELY_SEVERE)
				.map(level -> Arguments.of(instrument, level)));
	}

	@ParameterizedTest
	@MethodSource("bands")
	void everyLegalBandHasVersionedDraftCopyMatchingThePolicy(String instrument, ScreeningLevel level) throws Exception {
		var text = catalog.explanation(instrument, level);
		assertThat(text).contains("Trong 2 tuần qua", instrument.equals("PHQ9") ? "dấu hiệu trầm cảm" : "dấu hiệu lo âu")
				.doesNotContain("bạn bị", "chẩn đoán", "rối loạn", "bạn nên", "hãy ", "/27", "/21", "\uFFFD");
		assertThat(text.split("[.!?]+\\s*")).hasSizeBetween(1, 2);
		var policy = Files.readString(Path.of("..", "docs", "policies", "combined-screening-meaning-draft-v1.md"));
		assertThat(policy).contains(DraftScreeningBandExplanationCatalog.CONTENT_VERSION,
				"| " + instrument + " | " + level + " | " + text + " |");
	}

	@Test
	void gad7HasNoModeratelySevereBand() {
		assertThatThrownBy(() -> catalog.explanation("GAD7", ScreeningLevel.MODERATELY_SEVERE))
				.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void thresholdsFollowQuestionOrderAndOmitAnswerOne() {
		var highlights = catalog.highlights("PHQ9", List.of(new Answer(8, 3), new Answer(7, 0), new Answer(6, 1),
				new Answer(5, 2), new Answer(4, 3), new Answer(3, 0), new Answer(2, 1), new Answer(1, 2)));
		assertThat(highlights.frequent()).containsExactly("ít hứng thú, ít niềm vui", "mệt mỏi, thiếu năng lượng",
				"kém ăn hoặc ăn quá nhiều", "chậm chạp hoặc bồn chồn hơn thường ngày");
		assertThat(highlights.fine()).containsExactly("khó ngủ hoặc ngủ quá nhiều", "khó tập trung");
	}

	@ParameterizedTest
	@ValueSource(ints = { 0, 1, 2, 3 })
	void phq9ItemNineNeverHasALabelOrAppearsInEitherList(int answer) {
		var highlights = catalog.highlights("PHQ9", List.of(new Answer(9, answer)));
		assertThat(highlights.frequent()).isEmpty();
		assertThat(highlights.fine()).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(strings = { "PHQ9", "GAD7" })
	void allZeroAnswersGiveOnlyTheFirstFourFineItemsAndFrequentListsAreAlsoCapped(String instrument) {
		int count = instrument.equals("PHQ9") ? 9 : 7;
		var zeros = catalog.highlights(instrument, IntStream.rangeClosed(1, count).mapToObj(n -> new Answer(n, 0)).toList());
		var frequent = catalog.highlights(instrument, IntStream.rangeClosed(1, count).mapToObj(n -> new Answer(n, 3)).toList());
		assertThat(zeros.frequent()).isEmpty();
		assertThat(zeros.fine()).hasSize(4).isEqualTo(frequent.frequent());
		assertThat(frequent.fine()).isEmpty();
	}

	@Test
	void everyOrdinaryItemHasOneFaithfulLabelAndThePolicyContainsTheFullReferenceTable() throws Exception {
		var policy = Files.readString(Path.of("..", "docs", "policies", "combined-screening-meaning-draft-v1.md"));
		for (var instrument : List.of("PHQ9", "GAD7")) {
			int count = instrument.equals("PHQ9") ? 8 : 7;
			for (int n = 1; n <= count; n++) {
				var labels = catalog.highlights(instrument, List.of(new Answer(n, 2))).frequent();
				assertThat(labels).hasSize(1);
				assertThat(policy).contains("| " + instrument + " | " + n + " | " + labels.getFirst() + " |");
			}
		}
	}
}
