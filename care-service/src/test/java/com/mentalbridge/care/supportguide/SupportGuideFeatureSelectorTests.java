package com.mentalbridge.care.supportguide;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.mentalbridge.care.assessment.ScreeningLevel;
import com.mentalbridge.care.supportguide.SupportGuideFeatureSelector.Feature;
import com.mentalbridge.care.supportguide.SupportGuideFeatureSelector.Inputs;
import com.mentalbridge.care.supportguide.SupportGuideResourceMap.Candidate;

class SupportGuideFeatureSelectorTests {

	// Owner demo user A (brief itemres, 2026-12-20).
	private static final Map<Integer, Integer> DAY1_PHQ9 = answers(1, 1, 1, 1, 1, 2, 1, 0, 0);
	private static final Map<Integer, Integer> DAY1_GAD7 = answers(2, 2, 1, 1, 0, 1, 0);
	private static final Map<Integer, Integer> REASSESSMENT_PHQ9 = answers(1, 1, 1, 1, 0, 1, 1, 0, 0);
	private static final Map<Integer, Integer> REASSESSMENT_GAD7 = answers(2, 2, 1, 1, 0, 1, 0);
	private static final Set<String> SELF_GUIDED_PRIMARY = Set.of(
			"201:ANXIETY_SYMPTOMS", "202:ANXIETY_SYMPTOMS", "203:ANXIETY_SYMPTOMS", "205:DEPRESSIVE_SYMPTOMS",
			"206:ANXIETY_SYMPTOMS", "208:DEPRESSIVE_SYMPTOMS", "209:ANXIETY_SYMPTOMS", "210:DEPRESSIVE_SYMPTOMS",
			"211:ANXIETY_SYMPTOMS", "213:ANXIETY_SYMPTOMS", "214:DEPRESSIVE_SYMPTOMS");

	@Test
	void dayOneLeadsWithTheHighestFeatureOfEachDomain() {
		var candidates = SupportGuideFeatureSelector.candidates(
				new Inputs(DAY1_PHQ9, DAY1_GAD7, Map.of(), Map.of(), Set.of(), null));

		// SELF_VIEW 3 and WORRY 3 tie on score; DEPRESSIVE goes first.
		assertThat(firstTwo(candidates)).containsExactly("210", "211");
	}

	@Test
	void reassessmentWithBetterKeepsTheHelpingWorryResourceAndMovesMoodToActivity() {
		assertThat(firstTwo(reassessment("BETTER"))).containsExactly("211", "208");
	}

	@Test
	void reassessmentWithoutBetterSwapsWorryToAnUntriedResource() {
		assertThat(firstTwo(reassessment("ABOUT_THE_SAME"))).containsExactly("209", "208");
		assertThat(firstTwo(reassessment("MORE_DIFFICULT"))).containsExactly("209", "208");
		assertThat(firstTwo(reassessment("UNSURE"))).containsExactly("209", "208");
		assertThat(firstTwo(reassessment(null))).containsExactly("209", "208");
	}

	@Test
	void phq9ItemNineNeverChangesTheSelection() {
		var withItemNine = new HashMap<>(DAY1_PHQ9);
		withItemNine.put(9, 3);

		assertThat(SupportGuideFeatureSelector.candidates(
				new Inputs(withItemNine, DAY1_GAD7, Map.of(), Map.of(), Set.of(), null)))
				.isEqualTo(SupportGuideFeatureSelector.candidates(
						new Inputs(DAY1_PHQ9, DAY1_GAD7, Map.of(), Map.of(), Set.of(), null)));
		assertThat(Feature.values()).allSatisfy(feature -> assertThat(feature.items).doesNotContain(9));
	}

	@Test
	void allZeroAnswersUseOneFallbackPerDomain() {
		var candidates = SupportGuideFeatureSelector.candidates(
				new Inputs(answers(0, 0, 0, 0, 0, 0, 0, 0, 0), answers(0, 0, 0, 0, 0, 0, 0), Map.of(), Map.of(),
						Set.of(), null));

		assertThat(ids(candidates)).containsExactly("208", "201", "205", "206");
	}

	@Test
	void oneScoringDomainFillsBothSlotsFromItsNextFeature() {
		var candidates = SupportGuideFeatureSelector.candidates(
				new Inputs(answers(0, 0, 0, 0, 0, 0, 0, 0, 0), DAY1_GAD7, Map.of(), Map.of(), Set.of(), null));

		// WORRY 3 then TENSION 3 (table order on the tie).
		assertThat(firstTwo(candidates)).containsExactly("211", "201");
	}

	@Test
	void onlyBothSelfGuidedBandsUseTheFeatureMap() {
		assertThat(SupportGuideFeatureSelector.applies(ScreeningLevel.MILD, ScreeningLevel.MINIMAL)).isTrue();
		assertThat(SupportGuideFeatureSelector.applies(ScreeningLevel.MODERATE, ScreeningLevel.MILD)).isFalse();
		assertThat(SupportGuideFeatureSelector.applies(ScreeningLevel.MILD, ScreeningLevel.SEVERE)).isFalse();
		// A MODERATE PHQ-9 domain keeps the v1 professional list.
		assertThat(SupportGuideResourceMap.candidates(ScreeningLevel.MODERATE, ScreeningLevel.MILD))
				.containsExactly(SupportGuideResourceMap.DEPRESSION_SIGNS, SupportGuideResourceMap.SMALL_ACTIVITY);
	}

	@Test
	void everyCandidateIsAReviewedSelfGuidedPrimaryResourceForItsDomain() {
		var everyCandidate = new java.util.ArrayList<Candidate>();
		for (Feature feature : Feature.values()) {
			assertThat(feature.candidates).allSatisfy(candidate -> assertThat(candidate.domain()).isEqualTo(feature.domain));
			everyCandidate.addAll(feature.candidates);
		}
		everyCandidate.addAll(SupportGuideFeatureSelector.candidates(
				new Inputs(Map.of(), Map.of(), Map.of(), Map.of(), Set.of(), null)));

		assertThat(everyCandidate).allSatisfy(candidate -> {
			assertThat(SELF_GUIDED_PRIMARY).contains(shortId(candidate) + ":" + candidate.domain());
			assertThat(candidate.contentVersion()).isEqualTo("201".equals(shortId(candidate)) ? "1" : "0");
		});
	}

	private static List<Candidate> reassessment(String feedback) {
		return SupportGuideFeatureSelector.candidates(new Inputs(REASSESSMENT_PHQ9, REASSESSMENT_GAD7, DAY1_PHQ9,
				DAY1_GAD7, Set.of(SupportGuideFeatureSelector.THOUGHT_QUESTIONS.resourceId(),
						SupportGuideResourceMap.WORRY_TIME.resourceId()), feedback));
	}

	private static List<String> firstTwo(List<Candidate> candidates) {
		return ids(candidates).subList(0, 2);
	}

	private static List<String> ids(List<Candidate> candidates) {
		return candidates.stream().map(SupportGuideFeatureSelectorTests::shortId).toList();
	}

	private static String shortId(Candidate candidate) {
		return candidate.resourceId().substring(candidate.resourceId().length() - 3);
	}

	private static Map<Integer, Integer> answers(int... values) {
		var answers = new HashMap<Integer, Integer>();
		for (int index = 0; index < values.length; index++) answers.put(index + 1, values[index]);
		return answers;
	}
}
