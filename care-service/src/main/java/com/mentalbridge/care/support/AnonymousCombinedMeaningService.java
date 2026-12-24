package com.mentalbridge.care.support;

import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mentalbridge.care.assessment.AssessmentService;
import com.mentalbridge.care.assessment.AssessmentService.AssessmentView;
import com.mentalbridge.care.assessment.SafetyStatus;
import com.mentalbridge.care.assessment.ScreeningLevel;
import com.mentalbridge.care.support.CombinedScreeningMeaningService.BaseMeaningView;
import com.mentalbridge.care.support.CombinedScreeningMeaningService.EvidenceView;
import com.mentalbridge.care.support.CombinedScreeningMeaningService.PresentationPriority;

/**
 * Combined meaning for a PHQ-9/GAD-7 pair taken in one anonymous session. Nothing is saved: the tier comes
 * from the same routing policy a signed-in SupportEvaluation uses, applied to the session's own pair.
 */
@Service
public class AnonymousCombinedMeaningService {

	private final AssessmentService assessments;
	private final SupportEvaluationRepository evaluations;
	private final SupportRoutingPolicy routing;
	private final DraftCombinedScreeningMeaningCatalog catalog;
	private final CombinedScreeningMeaningService meanings;

	public AnonymousCombinedMeaningService(AssessmentService assessments, SupportEvaluationRepository evaluations,
			SupportRoutingPolicy routing, DraftCombinedScreeningMeaningCatalog catalog,
			CombinedScreeningMeaningService meanings) {
		this.assessments = assessments;
		this.evaluations = evaluations;
		this.routing = routing;
		this.catalog = catalog;
		this.meanings = meanings;
	}

	@Transactional
	public AnonymousCombinedMeaningView get(UUID sessionId, String sessionToken, UUID phq9AssessmentId,
			UUID gad7AssessmentId) {
		var phq9 = assessments.getAnonymous(sessionId, sessionToken, phq9AssessmentId);
		var gad7 = assessments.getAnonymous(sessionId, sessionToken, gad7AssessmentId);
		var policyVersion = evaluations.currentPolicyVersion()
				.filter(CombinedScreeningMeaningService.SUPPORTED_SOURCE_POLICIES::contains)
				.orElseThrow(meanings::unavailable);
		if (!usable(phq9, "PHQ9", policyVersion) || !usable(gad7, "GAD7", policyVersion)
				|| phq9.result().safetyStatus() == SafetyStatus.NOT_APPLICABLE
				|| gad7.result().safetyStatus() != SafetyStatus.NOT_APPLICABLE
				|| gad7.result().screeningLevel() == ScreeningLevel.MODERATELY_SEVERE) throw meanings.unavailable();
		var tier = routing.resolve(phq9.result().screeningLevel(), phq9.result().safetyStatus(),
				gad7.result().screeningLevel()).tier();
		var base = catalog.resolve(phq9.result().screeningLevel(), gad7.result().screeningLevel());
		var guidance = meanings.guidance(policyVersion, tier);
		return new AnonymousCombinedMeaningView(policyVersion,
				DraftCombinedScreeningMeaningCatalog.PRESENTATION_POLICY_VERSION,
				DraftCombinedScreeningMeaningCatalog.CONTENT_VERSION,
				DraftCombinedScreeningMeaningCatalog.REFERENCE_PERIOD_DAYS,
				List.of(meanings.withBandDetails(view(phq9), evaluations.findAnonymousAnswers(sessionId, phq9AssessmentId)),
						meanings.withBandDetails(view(gad7), evaluations.findAnonymousAnswers(sessionId, gad7AssessmentId))), tier,
				new BaseMeaningView(base.code(), base.text(), base.rationale(), base.supportTier()),
				meanings.priority(tier),
				new SupportEvaluationService.NextStep(guidance.code(), guidance.contentVersion(), guidance.text(),
						guidance.boundary()), guidance.safetyGuidance(), SupportEvaluationService.DISCLAIMER_CODE,
				SupportEvaluationService.DISCLAIMER_TEXT);
	}

	private boolean usable(AssessmentView assessment, String instrument, String policyVersion) {
		var result = assessment.result();
		return instrument.equals(assessment.instrument()) && assessment.voidedAt() == null && result != null
				&& result.screeningLevel() != null && result.safetyStatus() != null
				&& evaluations.isEligible(policyVersion, assessment.questionnaireDefinitionId(), instrument,
						assessment.questionnaireVersion(), result.scoringVersion());
	}

	private EvidenceView view(AssessmentView assessment) {
		var result = assessment.result();
		return new EvidenceView(assessment.assessmentId(), assessment.instrument(), assessment.questionnaireVersion(),
				result.scoringVersion(), result.totalScore(), result.screeningLevel(), result.safetyStatus());
	}

	public record AnonymousCombinedMeaningView(String sourcePolicyVersion, String presentationPolicyVersion,
			String contentVersion, int referencePeriodDays, List<EvidenceView> evidence, SupportTier supportTier,
			BaseMeaningView baseMeaning, PresentationPriority presentationPriority,
			SupportEvaluationService.NextStep nextStep, String safetyGuidance, String disclaimerCode,
			String disclaimer) { }
}
