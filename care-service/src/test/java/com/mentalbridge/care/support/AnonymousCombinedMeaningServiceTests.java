package com.mentalbridge.care.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import com.mentalbridge.care.assessment.AssessmentService;
import com.mentalbridge.care.assessment.AssessmentService.AssessmentView;
import com.mentalbridge.care.assessment.AssessmentService.ResultView;
import com.mentalbridge.care.assessment.SafetyStatus;
import com.mentalbridge.care.assessment.ScreeningLevel;
import com.mentalbridge.care.shared.ApiException;
import com.mentalbridge.care.support.SupportEvaluationRepository.Guidance;

class AnonymousCombinedMeaningServiceTests {

	private static final String SOURCE_POLICY = "mb-support-routing-capstone-v1";
	private final AssessmentService assessments = mock(AssessmentService.class);
	private final SupportEvaluationRepository evaluations = mock(SupportEvaluationRepository.class);
	private final SupportRoutingPolicy routing = new SupportRoutingPolicy();
	private final DraftCombinedScreeningMeaningCatalog catalog = new DraftCombinedScreeningMeaningCatalog();
	private final AnonymousCombinedMeaningService service = new AnonymousCombinedMeaningService(assessments,
			evaluations, routing, catalog, new CombinedScreeningMeaningService(evaluations, routing, catalog, new DraftScreeningBandExplanationCatalog()));
	private final UUID sessionId = UUID.randomUUID();
	private final UUID phq9Id = UUID.randomUUID();
	private final UUID gad7Id = UUID.randomUUID();

	@BeforeEach
	void policy() {
		when(evaluations.currentPolicyVersion()).thenReturn(Optional.of(SOURCE_POLICY));
		when(evaluations.isEligible(anyString(), any(), anyString(), anyString(), anyString())).thenReturn(true);
		for (var tier : SupportTier.values()) {
			when(evaluations.guidance(SOURCE_POLICY, tier)).thenReturn(Optional.of(new Guidance("NEXT_" + tier,
					"copy-v1", "Approved next step", "Boundary",
					tier == SupportTier.SAFETY_FOLLOW_UP_RECOMMENDED ? "Reviewed safety guidance" : null)));
		}
	}

	@Test
	void appliesTheSignedInRoutingAndCatalogueToTheSessionsOwnPair() {
		take("PHQ9", phq9Id, ScreeningLevel.MILD, SafetyStatus.NEGATIVE_SAFETY_SCREEN);
		take("GAD7", gad7Id, ScreeningLevel.MODERATE, SafetyStatus.NOT_APPLICABLE);
		var result = service.get(sessionId, "token", phq9Id, gad7Id);
		assertThat(result.baseMeaning().code()).isEqualTo("PHQ9_MILD_GAD7_MODERATE");
		assertThat(result.supportTier()).isEqualTo(SupportTier.PROFESSIONAL_SUPPORT_RECOMMENDED);
		assertThat(result.presentationPriority())
				.isEqualTo(CombinedScreeningMeaningService.PresentationPriority.PROFESSIONAL_SUPPORT);
		assertThat(result.evidence()).extracting(CombinedScreeningMeaningService.EvidenceView::assessmentId)
				.containsExactly(phq9Id, gad7Id);
		assertThat(result.sourcePolicyVersion()).isEqualTo(SOURCE_POLICY);
		assertThat(result.safetyGuidance()).isNull();
		assertThat(result.evidence().getFirst().bandExplanationContentVersion())
				.isEqualTo(DraftScreeningBandExplanationCatalog.CONTENT_VERSION);
		assertThat(result.evidence().getFirst().answerHighlights().frequent()).isEmpty();
		org.mockito.Mockito.verify(evaluations).findAnonymousAnswers(sessionId, phq9Id);
		org.mockito.Mockito.verify(evaluations).findAnonymousAnswers(sessionId, gad7Id);
	}

	@Test
	void positivePhq9SafetyTakesPrecedenceWithoutChangingTheBaseMeaning() {
		take("PHQ9", phq9Id, ScreeningLevel.MINIMAL, SafetyStatus.POSITIVE_SAFETY_SCREEN);
		take("GAD7", gad7Id, ScreeningLevel.MINIMAL, SafetyStatus.NOT_APPLICABLE);
		var result = service.get(sessionId, "token", phq9Id, gad7Id);
		assertThat(result.supportTier()).isEqualTo(SupportTier.SAFETY_FOLLOW_UP_RECOMMENDED);
		assertThat(result.presentationPriority()).isEqualTo(CombinedScreeningMeaningService.PresentationPriority.SAFETY);
		assertThat(result.baseMeaning().code()).isEqualTo("PHQ9_MINIMAL_GAD7_MINIMAL");
		assertThat(result.safetyGuidance()).isEqualTo("Reviewed safety guidance");
	}

	@Test
	void swappedOrIneligibleEvidenceIsUnavailable() {
		take("GAD7", phq9Id, ScreeningLevel.MILD, SafetyStatus.NOT_APPLICABLE);
		take("PHQ9", gad7Id, ScreeningLevel.MILD, SafetyStatus.NEGATIVE_SAFETY_SCREEN);
		assertUnavailable();

		take("PHQ9", phq9Id, ScreeningLevel.MILD, SafetyStatus.NEGATIVE_SAFETY_SCREEN);
		take("GAD7", gad7Id, ScreeningLevel.MILD, SafetyStatus.NOT_APPLICABLE);
		when(evaluations.isEligible(anyString(), any(), anyString(), anyString(), anyString())).thenReturn(false);
		assertUnavailable();
	}

	@Test
	void anUnsupportedCurrentPolicyIsUnavailable() {
		take("PHQ9", phq9Id, ScreeningLevel.MILD, SafetyStatus.NEGATIVE_SAFETY_SCREEN);
		take("GAD7", gad7Id, ScreeningLevel.MILD, SafetyStatus.NOT_APPLICABLE);
		when(evaluations.currentPolicyVersion()).thenReturn(Optional.of("mb-support-routing-capstone-v2"));
		assertUnavailable();
	}

	private void take(String instrument, UUID id, ScreeningLevel level, SafetyStatus safety) {
		var score = level == ScreeningLevel.MINIMAL ? 2 : level == ScreeningLevel.MILD ? 6 : 11;
		when(assessments.getAnonymous(sessionId, "token", id)).thenReturn(new AssessmentView(id, UUID.randomUUID(),
				instrument, "v1", "privacy-v1", Instant.parse("2026-12-04T08:00:00Z"), null,
				new ResultView(score, level, "scoring-v1", safety, "PHQ9".equals(instrument) ? "safety-v1" : null,
						"SCREENING_NOT_DIAGNOSIS"),
				Instant.parse("2026-12-05T08:00:00Z")));
	}

	private void assertUnavailable() {
		assertThatThrownBy(() -> service.get(sessionId, "token", phq9Id, gad7Id)).isInstanceOfSatisfying(
				ApiException.class, error -> assertThat(error.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
	}
}
