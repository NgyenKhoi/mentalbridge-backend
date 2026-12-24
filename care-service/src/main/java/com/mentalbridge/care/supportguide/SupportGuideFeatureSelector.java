package com.mentalbridge.care.supportguide;

import static com.mentalbridge.care.supportguide.SupportGuideResourceMap.ANXIETY;
import static com.mentalbridge.care.supportguide.SupportGuideResourceMap.ANXIETY_SIGNS;
import static com.mentalbridge.care.supportguide.SupportGuideResourceMap.DEPRESSION;
import static com.mentalbridge.care.supportguide.SupportGuideResourceMap.DEPRESSION_SIGNS;
import static com.mentalbridge.care.supportguide.SupportGuideResourceMap.GROUNDING;
import static com.mentalbridge.care.supportguide.SupportGuideResourceMap.SLOW_BREATHING;
import static com.mentalbridge.care.supportguide.SupportGuideResourceMap.SMALL_ACTIVITY;
import static com.mentalbridge.care.supportguide.SupportGuideResourceMap.WORRY_TIME;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SequencedSet;
import java.util.function.Predicate;

import com.mentalbridge.care.assessment.ScreeningLevel;
import com.mentalbridge.care.supportguide.SupportGuideResourceMap.Candidate;

/**
 * Support Guide resource map v2 (docs/policies/support-guide-resource-map-v2.md): when both domains are
 * MINIMAL/MILD, candidates follow the item features that score, which of them dropped since the previous
 * episode, and the latest reassessment self-report. Pairs with a MODERATE+ domain keep the v1 row.
 */
final class SupportGuideFeatureSelector {

	static final String VERSION = "mb-support-guide-resource-map-v2";

	static final Candidate NAME_AND_REFOCUS = new Candidate("00000000-0000-4000-8000-000000000203", "0", ANXIETY);
	static final Candidate STEP_BY_STEP = new Candidate("00000000-0000-4000-8000-000000000209", "0", ANXIETY);
	static final Candidate THOUGHT_QUESTIONS = new Candidate("00000000-0000-4000-8000-000000000210", "0", DEPRESSION);
	static final Candidate MINDFUL_BREATHING_VIDEO = new Candidate("00000000-0000-4000-8000-000000000213", "0", ANXIETY);
	static final Candidate THOUGHTS_VIDEO = new Candidate("00000000-0000-4000-8000-000000000214", "0", DEPRESSION);

	// Depressive fallback first, one per domain, so an all-zero pair gets one resource each.
	private static final List<Candidate> FALLBACK = List.of(SMALL_ACTIVITY, SLOW_BREATHING, DEPRESSION_SIGNS,
			ANXIETY_SIGNS);

	// PHQ-9 item 9 is never a feature input; GAD-7 items never infer risk.
	enum Feature {
		ACTIVITY(DEPRESSION, List.of(1, 4, 8), List.of(SMALL_ACTIVITY)),
		SELF_VIEW(DEPRESSION, List.of(2, 6), List.of(THOUGHT_QUESTIONS, THOUGHTS_VIDEO)),
		BODY_RHYTHM(DEPRESSION, List.of(3, 5), List.of(SMALL_ACTIVITY, DEPRESSION_SIGNS)),
		FOCUS(DEPRESSION, List.of(7), List.of(DEPRESSION_SIGNS)),
		WORRY(ANXIETY, List.of(2, 3, 7), List.of(WORRY_TIME, STEP_BY_STEP)),
		TENSION(ANXIETY, List.of(1, 4, 5), List.of(SLOW_BREATHING, MINDFUL_BREATHING_VIDEO)),
		IRRITABILITY(ANXIETY, List.of(6), List.of(NAME_AND_REFOCUS, GROUNDING));

		final String domain;
		final List<Integer> items;
		final List<Candidate> candidates;

		Feature(String domain, List<Integer> items, List<Candidate> candidates) {
			this.domain = domain;
			this.items = items;
			this.candidates = candidates;
		}

		int score(Map<Integer, Integer> answers) {
			return items.stream().mapToInt(item -> answers.getOrDefault(item, 0)).sum();
		}
	}

	/**
	 * Answers map item number to answer value. Empty previous maps mean no previous episode; feedback is the
	 * latest self-report experience code or null.
	 */
	record Inputs(Map<Integer, Integer> phq9, Map<Integer, Integer> gad7, Map<Integer, Integer> previousPhq9,
			Map<Integer, Integer> previousGad7, Set<String> previousResourceIds, String feedback) { }

	private record Scored(Feature feature, int score, boolean improved) { }

	private SupportGuideFeatureSelector() {
	}

	static boolean applies(ScreeningLevel phq9, ScreeningLevel gad7) {
		return selfGuided(phq9) && selfGuided(gad7);
	}

	/** Chosen candidates first, then backups in rank order, so an ineligible result falls through. */
	static List<Candidate> candidates(Inputs inputs) {
		var depressive = ranked(DEPRESSION, inputs.phq9(), inputs.previousPhq9());
		var anxiety = ranked(ANXIETY, inputs.gad7(), inputs.previousGad7());
		var domains = new ArrayList<List<Scored>>();
		if (!depressive.isEmpty()) domains.add(depressive);
		if (!anxiety.isEmpty()) domains.add(anxiety);
		if (domains.size() == 2 && anxiety.getFirst().score() > depressive.getFirst().score()) {
			domains = new ArrayList<>(List.of(anxiety, depressive));
		}

		SequencedSet<Candidate> ordered = new LinkedHashSet<>();
		if (domains.size() == 2) {
			add(ordered, pick(domains.get(0).getFirst(), ordered, inputs));
			add(ordered, pick(domains.get(1).getFirst(), ordered, inputs));
		}
		else if (domains.size() == 1) {
			var only = domains.getFirst();
			add(ordered, pick(only.getFirst(), ordered, inputs));
			add(ordered, pick(only.size() > 1 ? only.get(1) : only.getFirst(), ordered, inputs));
		}
		domains.forEach(domain -> domain.forEach(scored -> ordered.addAll(scored.feature().candidates)));
		ordered.addAll(FALLBACK);
		return List.copyOf(ordered);
	}

	private static List<Scored> ranked(String domain, Map<Integer, Integer> answers, Map<Integer, Integer> previous) {
		return Arrays.stream(Feature.values()).filter(feature -> feature.domain.equals(domain))
				.map(feature -> new Scored(feature, feature.score(answers),
						!previous.isEmpty() && feature.score(answers) < feature.score(previous)))
				.filter(scored -> scored.score() > 0)
				// stable sort: ties keep the table order
				.sorted(Comparator.comparing(Scored::improved)
						.thenComparing(Comparator.comparingInt(Scored::score).reversed()))
				.toList();
	}

	private static Candidate pick(Scored scored, Set<Candidate> chosen, Inputs inputs) {
		var candidates = scored.feature().candidates;
		var previous = inputs.previousResourceIds();
		if (!scored.improved()) {
			// BETTER keeps a resource that is helping; any other answer swaps to one not tried yet.
			Candidate preferred = "BETTER".equals(inputs.feedback())
					? first(candidates, candidate -> previous.contains(candidate.resourceId()) && !chosen.contains(candidate))
					: first(candidates, candidate -> !previous.contains(candidate.resourceId()) && !chosen.contains(candidate));
			if (preferred != null) return preferred;
		}
		return first(candidates, candidate -> !chosen.contains(candidate));
	}

	private static Candidate first(List<Candidate> candidates, Predicate<Candidate> filter) {
		return candidates.stream().filter(filter).findFirst().orElse(null);
	}

	private static void add(Set<Candidate> ordered, Candidate candidate) {
		if (candidate != null) ordered.add(candidate);
	}

	private static boolean selfGuided(ScreeningLevel level) {
		return level == ScreeningLevel.MINIMAL || level == ScreeningLevel.MILD;
	}
}
