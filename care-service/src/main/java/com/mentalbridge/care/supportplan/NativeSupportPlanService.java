package com.mentalbridge.care.supportplan;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.mentalbridge.care.assessment.SafetyStatus;
import com.mentalbridge.care.entitlement.CurrentEntitlementResponse;
import com.mentalbridge.care.entitlement.CurrentEntitlementResponse.ServicePackage;
import com.mentalbridge.care.entitlement.EntitlementClient;
import com.mentalbridge.care.reassessment.ReassessmentSummaryService;
import com.mentalbridge.care.reassessment.ReassessmentSummaryView;
import com.mentalbridge.care.resourceeligibility.ResourceEligibilityClient;
import com.mentalbridge.care.screeningepisode.ScreeningEpisodeService;
import com.mentalbridge.care.shared.ApiException;
import com.mentalbridge.care.support.SupportEvaluationV2Service;
import com.mentalbridge.care.supportplan.NativeSupportPlanWriter.Snapshot;
import com.mentalbridge.care.supportplan.SupportPlanPersonalizationService.ActivityMode;
import com.mentalbridge.care.supportplan.SupportPlanPolicy.SelectedResource;
import com.mentalbridge.care.supportplan.SupportPlanWriter.Revalidation;

@Service
@Transactional(propagation = Propagation.NEVER)
public class NativeSupportPlanService {
	private final NativeSupportPlanWriter writer;
	private final SupportPlanWriter legacy;
	private final SupportPlanRepository plans;
	private final SupportPlanV3Service views;
	private final EntitlementClient entitlements;
	private final SupportEvaluationV2Service evaluations;
	private final ScreeningEpisodeService episodes;
	private final SupportPlanPersonalizationService preferences;
	private final SupportPlanPolicy policy;
	private final ResourceEligibilityClient eligibility;
	private final ReassessmentSummaryService summaries;
	private final Clock clock;

	public NativeSupportPlanService(NativeSupportPlanWriter writer, SupportPlanWriter legacy, SupportPlanRepository plans,
			SupportPlanV3Service views, EntitlementClient entitlements, SupportEvaluationV2Service evaluations,
			ScreeningEpisodeService episodes, SupportPlanPersonalizationService preferences, SupportPlanPolicy policy,
			ResourceEligibilityClient eligibility, ReassessmentSummaryService summaries, Clock clock) {
		this.writer = writer;
		this.legacy = legacy;
		this.plans = plans;
		this.views = views;
		this.entitlements = entitlements;
		this.evaluations = evaluations;
		this.episodes = episodes;
		this.preferences = preferences;
		this.policy = policy;
		this.eligibility = eligibility;
		this.summaries = summaries;
		this.clock = clock;
	}

	public SupportPlanV3Service.SupportPlanV3View propose(UUID userId, UUID evaluationId, String bearer,
			String key, UUID correlationId) {
		String hash = hash("NATIVE_PROPOSE\n" + evaluationId);
		var existing = plans.findRequest(userId, key).orElse(null);
		if (existing != null) {
			if (!hash.equals(existing.getRequestHash())) throw idempotencyConflict();
			writer.required(userId, existing.getPlanId());
			return views.get(userId, existing.getPlanId());
		}
		var personalization = preferences.currentSnapshot(userId).orElse(null);
		var entitlement = paid(userId, bearer, correlationId);
		var evaluation = evaluations.getCurrentCompatible(userId, evaluationId);
		episodes.requiredEvaluationContext(userId, evaluationId);
		requireSafeProposal(evaluation);
		var template = policy.template(evaluation, personalization);
		var request = policy.request(template,
				eligibility.currentVersions(template.resourceIds(), bearer, correlationId));
		var proposal = policy.composeNative(request, eligibility.resolve(request.batch(), bearer, correlationId),
				personalization);
		UUID id = writer.propose(userId, key, hash, evaluation, entitlement, proposal, personalization,
				"STANDARD_SAFETY_REMINDER",
				"Nếu bạn cảm thấy không an toàn, hãy chủ động tìm hỗ trợ trực tiếp phù hợp tại khu vực bạn đã chọn.",
				clock.instant());
		return views.get(userId, id);
	}

	public SupportPlanV3Service.SupportPlanV3View activate(UUID userId, UUID draftId, long version,
			String bearer, String key, UUID correlationId) {
		String hash = hash("NATIVE_ACTIVATE\n" + draftId + "\n" + version);
		var replay = writer.replay(userId, key, hash, "ACTIVATE");
		if (replay != null) return views.get(userId, replay);
		var draft = draft(userId, draftId, version);
		requireAdaptiveConfirmation(draft.plan());
		var evidence = revalidate(userId, bearer, correlationId, draft, paid(userId, bearer, correlationId));
		UUID activated = writer.activate(userId, draftId, version, key, hash, evidence, correlationId, clock.instant());
		return views.get(userId, activated);
	}

	SupportPlanV3Service.SupportPlanV3View proposeReviewed(UUID userId, UUID currentId, long currentVersion, UUID evaluationId,
			SupportPlanPolicy.Proposal proposal, SupportPlanPersonalizationService.PersonalizationSnapshot personalization,
			String bearer, String key, String requestHash, UUID correlationId, Runnable guard) {
		var replay = writer.reviewedReplay(userId, key, requestHash);
		if (replay != null) return views.get(userId, replay.planId());
		var entitlement = paid(userId, bearer, correlationId);
		var evaluation = evaluations.getCurrentCompatible(userId, evaluationId);
		episodes.requiredEvaluationContext(userId, evaluationId);
		requireSafeProposal(evaluation);
		var selections = proposal.slots().stream().map(slot -> new SelectedResource(slot.slotId(),
				slot.selectedResource().resourceId(), slot.selectedResource().contentVersion())).toList();
		var request = policy.revalidationRequest(evaluation, selections, proposal.symptomMapping());
		if (proposal.symptomMapping() != null && (!proposal.symptomMapping().matches(proposal.slots())
				|| proposal.symptomMapping().resourceReasons().stream().anyMatch(reason ->
						!reason.eligibilityPolicyVersion().equals(proposal.resourcePolicyVersion())))) throw stale();
		if (!proposal.families().stream().map(family -> family.family() + ":" + family.targetDomain()).sorted().toList()
				.equals(request.families().stream().map(family -> family.family() + ":" + family.targetDomain()).sorted().toList())
				|| proposal.slots().size() > 5
				|| selections.stream().map(SelectedResource::slotId).distinct().count() != selections.size()
				|| selections.stream().map(selection -> selection.resourceId() + ":" + selection.contentVersion()).distinct().count() != selections.size()
				|| request.slots().stream().filter(slot -> "CORE".equals(slot.kind())).anyMatch(slot ->
						proposal.slots().stream().noneMatch(selected -> selected.slotId().equals(slot.slotId())))
				|| proposal.slots().stream().anyMatch(selected -> request.slots().stream().noneMatch(slot ->
						slot.slotId().equals(selected.slotId()) && slot.kind().equals(selected.kind())
								&& slot.targetDomain().equals(selected.targetDomain()) && slot.purposeCode().equals(selected.purposeCode())))) throw stale();
		policy.validate(request, eligibility.resolve(request.batch(), bearer, correlationId));
		UUID id = writer.proposeReviewed(userId, currentId, currentVersion, key, requestHash, evaluation, entitlement, proposal, personalization,
				"STANDARD_SAFETY_REMINDER",
				"Nếu bạn cảm thấy không an toàn, hãy chủ động tìm hỗ trợ trực tiếp phù hợp tại khu vực bạn đã chọn.", clock.instant(), guard);
		return views.get(userId, id);
	}

	Revalidation revalidateCurrent(UUID userId, UUID planId, String bearer, UUID correlationId) {
		return revalidateCurrent(userId, planId, bearer, correlationId, null);
	}

	private Revalidation revalidateCurrent(UUID userId, UUID planId, String bearer, UUID correlationId,
			CurrentEntitlementResponse entitlement) {
		var plan = plans.findByIdAndUserId(planId, userId).orElseThrow(() ->
				new ApiException(HttpStatus.NOT_FOUND, "SUPPORT_PLAN_NOT_FOUND", "SupportPlan was not found"));
		return plan.modelVersion() == 3
				? revalidate(userId, bearer, correlationId, writer.required(userId, planId), entitlement)
				: revalidateLegacy(userId, bearer, correlationId, plan);
	}

	public PreferenceRefreshReview reviewPreferenceRefresh(UUID userId, UUID planId, long version,
			long personalizationRevision, String bearer, UUID correlationId) {
		return preparePreferenceRefresh(userId, planId, version, personalizationRevision, bearer, correlationId).view();
	}

	public SupportPlanV3Service.SupportPlanV3View applyPreferenceRefresh(UUID userId, UUID planId, long version,
			long personalizationRevision, String bearer, String key, UUID correlationId) {
		String hash = hash("NATIVE_PREFERENCE_REFRESH\n" + planId + "\n" + version + "\n" + personalizationRevision);
		var replay = writer.preferenceRefreshReplay(userId, key, hash);
		if (replay != null) return views.get(userId, replay);
		var refresh = preparePreferenceRefresh(userId, planId, version, personalizationRevision, bearer, correlationId);
		return views.get(userId, writer.applyPreferenceRefresh(userId, planId, version, personalizationRevision,
				key, hash, refresh, clock.instant()));
	}

	private NativeSupportPlanWriter.PreferenceRefresh preparePreferenceRefresh(UUID userId, UUID planId, long version,
			long personalizationRevision, String bearer, UUID correlationId) {
		var snapshot = writer.required(userId, planId);
		requirePreferenceRefreshable(snapshot.plan(), version, clock.instant());
		var personalization = preferences.currentSnapshot(userId).orElse(null);
		if ((personalization == null ? 0L : personalization.revision()) != personalizationRevision) {
			throw conflict("SUPPORT_PLAN_PREFERENCES_STALE", "The requested personalization revision is no longer current");
		}
		var entitlement = paid(userId, bearer, correlationId);
		var evaluation = evaluations.getCurrentCompatible(userId, snapshot.plan().supportEvaluationId());
		episodes.requiredEvaluationContext(userId, evaluation.supportEvaluationId());
		requireSafeProposal(evaluation);
		var template = policy.template(evaluation, personalization, snapshot.plan().checklistProvenance());
		var request = policy.request(template, eligibility.currentVersions(template.resourceIds(), bearer, correlationId));
		var proposal = policy.composeNative(request, eligibility.resolve(request.batch(), bearer, correlationId), personalization);
		var refresh = writer.preparePreferenceRefresh(snapshot, evaluation, proposal, personalization, clock.instant());
		revalidate(userId, bearer, correlationId, new Snapshot(snapshot.plan(), snapshot.families(), refresh.candidates()),
				entitlement, personalization);
		return refresh;
	}

	static void requirePreferenceRefreshable(SupportPlanEntity plan, long version, java.time.Instant now) {
		if (plan.version() != version) throw new ApiException(HttpStatus.PRECONDITION_FAILED,
				"SUPPORT_PLAN_VERSION_MISMATCH", "SupportPlan version does not match If-Match");
		if (!"ACTIVE".equals(plan.status())) throw new ApiException(HttpStatus.CONFLICT,
				"SUPPORT_PLAN_NOT_ACTIVE", "Preference refresh requires an active SupportPlan");
		if (!SupportPlanCycle.applies(plan)) throw new ApiException(HttpStatus.CONFLICT,
				"SUPPORT_PLAN_MODEL_VERSION_UNSUPPORTED", "Preference refresh requires a native proposal cycle");
		if ("REVIEW_DUE".equals(SupportPlanCycle.view(plan, now).state())) throw new ApiException(HttpStatus.CONFLICT,
				"SUPPORT_PLAN_REASSESSMENT_REQUIRED", "Use the cycle reassessment and continuation path for a review-due plan");
	}

	public record PreferenceRefreshAction(UUID actionId, String actionType, String title, UUID focusId) { }
	public record PreferenceRefreshReview(String outcome, java.time.LocalDate effectiveFrom, String timeZone,
			List<PreferenceRefreshAction> endedActions, List<PreferenceRefreshAction> addedActions,
			List<PreferenceRefreshAction> rescheduledActions, List<PreferenceRefreshAction> keptActions) { }

	public ReplacementReview reviewReplacement(UUID userId, UUID draftId, long version, String bearer,
			SupportPlanService.ReplacePlanCommand command, UUID correlationId) {
		var reviewed = prepareReplacement(userId, draftId, version, bearer, command, correlationId);
		return reviewed.view();
	}

	public SupportPlanV3Service.SupportPlanV3View replace(UUID userId, UUID draftId, long version, String bearer,
			String key, SupportPlanService.ReplacePlanCommand command, UUID correlationId) {
		String hash = hash("NATIVE_REPLACE\n" + draftId + "\n" + version + "\n" + command.currentSupportPlanId()
				+ "\n" + command.currentVersion() + "\n" + command.reassessmentSummaryId());
		var replay = writer.replay(userId, key, hash, "REPLACE");
		if (replay != null) return views.get(userId, replay);
		requireAdaptiveConfirmation(draft(userId, draftId, version).plan());
		var reviewed = prepareReplacement(userId, draftId, version, bearer, command, correlationId);
		if ("CURRENT_PLAN_VALID_NO_BETTER_ALTERNATIVE".equals(reviewed.view().outcome())) {
			throw conflict("SUPPORT_PLAN_REPLACEMENT_UNCHANGED", "The proposed plan has no different admitted action intent");
		}
		UUID applied = writer.replace(userId, draftId, version, command.currentSupportPlanId(), command.currentVersion(),
				command.reassessmentSummaryId(), reviewed.view().outcome(), key, hash, reviewed.evidence(), correlationId, clock.instant());
		return views.get(userId, applied);
	}

	public SupportPlanV3Service.SupportPlanV3View transition(UUID userId, UUID planId, long version, String state,
			String completionReason) {
		if (completionReason != null && (!"COMPLETED".equals(state)
				|| !List.of("USER_DECISION", "PLAN_NO_LONGER_FITS", "OTHER").contains(completionReason))) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "SUPPORT_PLAN_COMPLETION_REASON_INVALID", "Completion reason is invalid for this transition");
		}
		writer.required(userId, planId);
		legacy.transition(userId, planId, version, state, completionReason, clock.instant());
		return views.get(userId, planId);
	}

	public SupportPlanV3Service.SupportPlanV3View continueCycle(UUID userId, UUID planId, long version,
			String bearer, String key, UUID correlationId) {
		String hash = hash("NATIVE_CYCLE_CONTINUE\n" + planId + "\n" + version);
		var replay = writer.replay(userId, key, hash, "CYCLE_CONTINUE");
		if (replay != null) return views.get(userId, replay);
		requireCycleReassessment(userId, planId, version);
		// A new 14-day commitment needs a current Plus/Premium decision, like activation (policy v2).
		var entitlement = paid(userId, bearer, correlationId);
		UUID continued = writer.continueCycle(userId, planId, version, key, hash, entitlement, clock.instant());
		return views.get(userId, continued);
	}

	SupportPlanV3Service.SupportPlanV3View continueReviewed(UUID userId, UUID planId, long version,
			String bearer, String key, String requestHash, UUID correlationId, Runnable guard) {
		var replay = writer.reviewedReplay(userId, key, requestHash);
		if (replay != null) return views.get(userId, replay.planId());
		requireCycleReassessment(userId, planId, version);
		var entitlement = paid(userId, bearer, correlationId);
		var evidence = revalidateCurrent(userId, planId, bearer, correlationId, entitlement);
		UUID continued = writer.continueReviewed(userId, planId, version, key, requestHash, evidence, clock.instant(), guard);
		return views.get(userId, continued);
	}

	private void requireCycleReassessment(UUID userId, UUID planId, long expectedVersion) {
		var plan = plans.findByIdAndUserId(planId, userId).orElseThrow(() ->
				new ApiException(HttpStatus.NOT_FOUND, "SUPPORT_PLAN_NOT_FOUND", "SupportPlan was not found"));
		if (plan.version() != expectedVersion) return;
		var cycle = SupportPlanCycle.view(plan, clock.instant());
		if (cycle != null && "REVIEW_DUE".equals(cycle.state()) && !SupportPlanCycle.reassessmentCompleted(cycle,
				episodes.journeyContext(userId, "REASSESSMENT").latestCompleted()
						.map(ScreeningEpisodeService.EpisodeView::completedAt).orElse(null))) {
			throw new ApiException(HttpStatus.CONFLICT, "SUPPORT_PLAN_REASSESSMENT_REQUIRED",
					"Complete a reassessment for this cycle before choosing the next plan rhythm");
		}
	}

	SupportPlanV3Service.SupportPlanV3View keepReviewed(UUID userId, UUID planId, long version,
			String bearer, String key, String requestHash, UUID correlationId, Runnable guard) {
		if (writer.reviewedReplay(userId, key, requestHash) != null) throw idempotencyConflict();
		revalidateCurrent(userId, planId, bearer, correlationId);
		return views.get(userId, writer.keepReviewed(userId, planId, version, guard));
	}

	SupportPlanV3Service.SupportPlanV3View replaceReviewed(UUID userId, UUID draftId, long version, String bearer,
			String key, String requestHash, SupportPlanService.ReplacePlanCommand command, UUID correlationId, Runnable guard) {
		var replay = writer.reviewedReplay(userId, key, requestHash);
		if (replay != null) return views.get(userId, replay.planId());
		var reviewed = prepareReplacement(userId, draftId, version, bearer, command, correlationId);
		if ("CURRENT_PLAN_VALID_NO_BETTER_ALTERNATIVE".equals(reviewed.view().outcome())) {
			throw conflict("SUPPORT_PLAN_REPLACEMENT_UNCHANGED", "The proposed plan has no different admitted action intent");
		}
		UUID applied = writer.replaceReviewed(userId, draftId, version, command.currentSupportPlanId(), command.currentVersion(),
				command.reassessmentSummaryId(), reviewed.view().outcome(), key, requestHash, reviewed.evidence(), correlationId, clock.instant(), guard);
		return views.get(userId, applied);
	}

	public History history(UUID userId, int limit, String cursor) {
		java.time.Instant before = null;
		UUID beforeId = null;
		if (cursor != null) {
			try {
				var parts = new String(java.util.Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|", 2);
				before = java.time.Instant.parse(parts[0]);
				beforeId = UUID.fromString(parts[1]);
			}
			catch (RuntimeException exception) {
				throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CURSOR", "SupportPlan history cursor is invalid");
			}
		}
		var rows = legacy.history(userId, null, before, beforeId, limit + 1);
		boolean more = rows.size() > limit;
		String next = null;
		if (more) {
			var last = rows.get(limit - 1).plan();
			next = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
					(last.updatedAt() + "|" + last.id()).getBytes(StandardCharsets.UTF_8));
		}
		return new History(rows.stream().limit(limit).map(row -> views.get(userId, row.plan().id())).toList(), next, more);
	}

	PreparedReplacement prepareReplacement(UUID userId, UUID draftId, long version, String bearer,
			SupportPlanService.ReplacePlanCommand command, UUID correlationId) {
		var draft = draft(userId, draftId, version);
		var current = plans.findByIdAndUserId(command.currentSupportPlanId(), userId).orElseThrow(() ->
				new ApiException(HttpStatus.NOT_FOUND, "SUPPORT_PLAN_NOT_FOUND", "SupportPlan was not found"));
		if (current.version() != command.currentVersion()) throw versionConflict();
		if (!List.of("ACTIVE", "PAUSED").contains(current.status()) || current.id().equals(draftId)) {
			throw conflict("SUPPORT_PLAN_TRANSITION_INVALID", "Replacement requires the current active or paused plan");
		}
		var summary = summaries.currentForPlanReview(userId, command.reassessmentSummaryId());
		var evaluation = evaluations.getCurrentCompatible(userId, draft.plan().supportEvaluationId());
		var expected = evaluation.contributingDomains().stream().collect(java.util.stream.Collectors.toMap(
				SupportEvaluationV2Service.DomainContributionView::instrument,
				SupportEvaluationV2Service.DomainContributionView::assessmentId));
		var actual = summary.screening().trends().stream().filter(trend -> trend.current() != null)
				.collect(java.util.stream.Collectors.toMap(ReassessmentSummaryView.ScreeningTrend::instrument,
						trend -> trend.current().assessmentId()));
		if (!expected.equals(actual)) {
			throw conflict("REASSESSMENT_SCREENING_CONTEXT_MISMATCH", "The latest reassessment and proposed plan must use the same screening pair");
		}
		var entitlement = paid(userId, bearer, correlationId);
		var evidence = revalidate(userId, bearer, correlationId, draft, entitlement);
		String unavailable = null;
		try {
			if (current.modelVersion() == 3) revalidate(userId, bearer, correlationId, writer.required(userId, current.id()), entitlement);
			else revalidateLegacy(userId, bearer, correlationId, current);
		}
		catch (ApiException exception) {
			if (!List.of("SUPPORT_EVALUATION_STALE", "SUPPORT_PLAN_POLICY_STALE", "RESOURCE_VERSION_STALE",
					"SUPPORT_PLAN_INVALID_CHOICE", "SUPPORT_PLAN_CORE_UNAVAILABLE").contains(exception.code())) throw exception;
			unavailable = exception.code();
		}
		var currentView = views.get(userId, current.id());
		var draftView = views.get(userId, draftId);
		boolean changed = !actionIntents(currentView).equals(actionIntents(draftView));
		String outcome = unavailable != null ? "CURRENT_PLAN_NOT_ADMISSIBLE" : changed
				? "CURRENT_PLAN_VALID_ALTERNATIVES_AVAILABLE" : "CURRENT_PLAN_VALID_NO_BETTER_ALTERNATIVE";
		var reason = unavailable != null ? List.of(unavailable, "PROPOSED_PLAN_ADMISSIBLE")
				: List.of("CURRENT_PLAN_ADMISSIBLE", changed ? "ADMITTED_ACTION_INTENT_DIFFERS" : "EXACT_ACTION_INTENT_UNCHANGED");
		return new PreparedReplacement(new ReplacementReview(outcome, reason, currentView, draftView, summary,
				clock.instant()), evidence);
	}

	private List<Set<String>> actionIntents(SupportPlanV3Service.SupportPlanV3View view) {
		return view.focuses().stream().map(focus -> {
			var values = new HashSet<String>();
			for (var action : focus.actions()) {
				if ("ENDED".equals(action.status())) continue;
				var source = action.source();
				values.add(action.actionType() + ":" + (source == null ? "" : source.ownerDomain() + ":"
						+ source.sourceKind() + ":" + source.sourceId() + ":" + source.sourceRevision()));
			}
			return Set.copyOf(values);
		}).toList();
	}

	private Revalidation revalidate(UUID userId, String bearer, UUID correlation, Snapshot snapshot,
			CurrentEntitlementResponse entitlement) {
		var plan = snapshot.plan();
		var preference = plan.personalizationId() == null ? null
				: preferences.snapshot(plan.personalizationId(), userId, plan.personalizationRevision()).orElseThrow(this::stale);
		return revalidate(userId, bearer, correlation, snapshot, entitlement, preference);
	}

	private Revalidation revalidate(UUID userId, String bearer, UUID correlation, Snapshot original,
			CurrentEntitlementResponse entitlement, SupportPlanPersonalizationService.PersonalizationSnapshot preference) {
		var snapshot = new Snapshot(original.plan(), original.families(), original.actions().stream()
				.filter(action -> !"ENDED".equals(action.status())).toList());
		var plan = snapshot.plan();
		var evaluation = evaluations.getCurrentCompatible(userId, plan.supportEvaluationId());
		episodes.requiredEvaluationContext(userId, plan.supportEvaluationId());
		boolean governedProposal = NativeSupportPlanWriter.PROPOSAL_POLICY.equals(plan.planPolicyVersion());
		if (governedProposal) requireSafeProposal(evaluation);
		var selections = new ArrayList<SelectedResource>();
		for (var action : snapshot.actions()) {
			if (!"RESOURCE".equals(action.actionType())) continue;
			if (!"CONTENT".equals(action.sourceOwner()) || !"RESOURCE_VERSION".equals(action.sourceKind())
					|| !"SYSTEM_POLICY".equals(action.provenanceType())
					|| !SupportPlanService.SELECTION_POLICY_VERSION.equals(action.provenanceReferenceVersion())) throw stale();
			selections.add(new SelectedResource(action.provenanceReferenceId(), UUID.fromString(action.sourceId()),
					Long.parseLong(action.sourceRevision())));
		}
		var request = policy.revalidationRequest(evaluation, selections, plan.checklistProvenance());
		if (plan.checklistProvenance() != null && plan.checklistProvenance().resourceReasons().stream().anyMatch(reason ->
				snapshot.actions().stream().noneMatch(action -> "RESOURCE".equals(action.actionType())
						&& reason.slotId().equals(action.provenanceReferenceId()) && reason.resourceId().toString().equals(action.sourceId())
						&& reason.contentVersion().equals(action.sourceRevision()) && reason.publicationId().equals(action.sourcePublicationId())
						&& reason.eligibilityPolicyVersion().equals(action.sourceEligibilityPolicyVersion())))) throw stale();
		if (!snapshot.families().stream().map(family -> family.family() + ":" + family.targetDomain()).toList()
				.equals(request.families().stream().map(family -> family.family() + ":" + family.targetDomain()).toList())) throw stale();
		long requiredProfessional = request.families().stream().filter(family -> family.family().endsWith("_PROFESSIONAL_ADJUNCT")).count();
		long actualProfessional = snapshot.actions().stream().filter(action -> "PROFESSIONAL_SUPPORT".equals(action.actionType())
				&& !"ENDED".equals(action.status()) && "CONSULTATION".equals(action.sourceOwner())
				&& "PROFESSIONAL_SUPPORT_PATHWAY".equals(action.sourceKind())).count();
		if (requiredProfessional != actualProfessional) throw stale();
		long emotions = snapshot.actions().stream().filter(action -> "EMOTION_CHECK_IN".equals(action.actionType())).count();
		boolean selectedEmotion = preference != null && preference.preferredActivityModes().contains(ActivityMode.EMOTION_CHECK_IN);
		boolean expectedEmotion = selectedEmotion || governedProposal && (preference == null || !preference.provided());
		if (emotions != (expectedEmotion ? 1 : 0)) throw stale();
		var journals = snapshot.actions().stream().filter(action -> "JOURNAL".equals(action.actionType())).toList();
		boolean selectedJournal = (NativeSupportPlanWriter.POLICY.equals(plan.planPolicyVersion()) || governedProposal)
				&& preference != null && preference.preferredActivityModes().contains(ActivityMode.JOURNALING);
		if (journals.size() != (selectedJournal ? 1 : 0)) throw stale();
		for (var journal : journals) {
			if (!"JOURNAL_AI".equals(journal.sourceOwner()) || !"JOURNAL_TEMPLATE".equals(journal.sourceKind())
					|| !NativeSupportPlanWriter.JOURNAL_INTENT.equals(journal.sourceId())
					|| !"1".equals(journal.sourceRevision())
					|| !NativeSupportPlanWriter.JOURNAL_INTENT_POLICY.equals(journal.sourcePolicyVersion())
					|| !"USER_SELECTED".equals(journal.provenanceType())
					|| !selectedPreference(journal, preference, ActivityMode.JOURNALING, plan)) throw stale();
		}
		if (governedProposal) {
			var professionalFamilies = new HashSet<String>();
			for (var action : snapshot.actions()) {
				if (!List.of("RESOURCE", "PROFESSIONAL_SUPPORT", "EMOTION_CHECK_IN", "JOURNAL", "REASSESSMENT_SCREENING")
						.contains(action.actionType())) throw stale();
				if ("PROFESSIONAL_SUPPORT".equals(action.actionType())) {
					if (!"specialist-discovery".equals(action.sourceId()) || !"1".equals(action.sourceRevision())
							|| !NativeSupportPlanWriter.PROPOSAL_POLICY.equals(action.sourcePolicyVersion())
							|| !"SYSTEM_POLICY".equals(action.provenanceType())
							|| !NativeSupportPlanWriter.PROPOSAL_POLICY.equals(action.provenanceReferenceVersion())
							|| !professionalFamilies.add(action.provenanceReferenceId())
							|| request.families().stream().noneMatch(family -> family.family().endsWith("_PROFESSIONAL_ADJUNCT")
									&& family.family().equals(action.provenanceReferenceId()))
							|| snapshot.actions().stream().anyMatch(resource -> "RESOURCE".equals(resource.actionType())
									&& resource.planFocusId().equals(action.planFocusId()) && resource.ordinal() < action.ordinal())) throw stale();
				}
				if (!"EMOTION_CHECK_IN".equals(action.actionType())) continue;
				if (!"JOURNAL_AI".equals(action.sourceOwner()) || !"EMOTION_CHECK_IN_CAPABILITY".equals(action.sourceKind())
						|| !"daily-emotion-check-in".equals(action.sourceId()) || !"1".equals(action.sourceRevision())
						|| !"daily-emotion-check-in-v1".equals(action.sourcePolicyVersion())) throw stale();
				if ("USER_SELECTED".equals(action.provenanceType())) {
					if (!(selectedEmotion || "ACTIVE".equals(plan.status()) && expectedEmotion)
							|| !selectedPreference(action, preference, ActivityMode.EMOTION_CHECK_IN, plan)) throw stale();
				}
				else if (!"SYSTEM_POLICY".equals(action.provenanceType())
						|| !NativeSupportPlanWriter.PROPOSAL_POLICY.equals(action.provenanceReferenceId())
						|| !NativeSupportPlanWriter.PROPOSAL_POLICY.equals(action.provenanceReferenceVersion())
						|| selectedEmotion && !"ACTIVE".equals(plan.status())) throw stale();
			}
			var reassessments = snapshot.actions().stream().filter(action -> "REASSESSMENT_SCREENING".equals(action.actionType())).toList();
			if (reassessments.size() != 1) throw stale();
			var source = evaluation.contributingDomains().stream().filter(domain -> "PHQ9".equals(domain.instrument()))
					.findFirst().orElseGet(() -> evaluation.contributingDomains().getFirst());
			var action = reassessments.getFirst();
			if (!"CARE".equals(action.sourceOwner()) || !"QUESTIONNAIRE_DEFINITION".equals(action.sourceKind())
					|| !source.questionnaireDefinitionId().toString().equals(action.sourceId())
					|| !source.questionnaireVersion().equals(action.sourceRevision())
					|| !NativeSupportPlanWriter.PROPOSAL_POLICY.equals(action.sourcePolicyVersion())
					|| !"SYSTEM_POLICY".equals(action.provenanceType())
					|| !"support-plan-cycle-v1".equals(action.provenanceReferenceId())
					|| !NativeSupportPlanWriter.PROPOSAL_POLICY.equals(action.provenanceReferenceVersion())) throw stale();
		}
		var result = policy.validate(request, eligibility.resolve(request.batch(), bearer, correlation));
		return new Revalidation(evaluation.policyVersion(), entitlement, result.resourcePolicyVersion(), result.resourcesResolvedAt());
	}

	private boolean selectedPreference(PlanActionEntity action,
			SupportPlanPersonalizationService.PersonalizationSnapshot current, ActivityMode mode, SupportPlanEntity plan) {
		if (current != null && current.personalizationId().toString().equals(action.provenanceReferenceId())
				&& Long.toString(current.revision()).equals(action.provenanceReferenceVersion())) return true;
		if ("DRAFT".equals(plan.status())) return false;
		try {
			return preferences.snapshot(UUID.fromString(action.provenanceReferenceId()), plan.userId(),
					Long.parseLong(action.provenanceReferenceVersion()))
					.map(value -> value.preferredActivityModes().contains(mode)).orElse(false);
		}
		catch (IllegalArgumentException exception) { return false; }
	}

	private Revalidation revalidateLegacy(UUID userId, String bearer, UUID correlation, SupportPlanEntity plan) {
		var stored = legacy.required(userId, plan.id());
		var evaluation = evaluations.getCurrentCompatible(userId, plan.supportEvaluationId());
		var selections = stored.slots().stream().filter(value -> value.slot().selectedResource() != null)
				.map(value -> new SelectedResource(value.slot().slotKey(), value.slot().selectedResource().resourceId(),
						value.slot().selectedResource().contentVersion())).toList();
		var request = policy.revalidationRequest(evaluation, selections);
		if (!stored.families().stream().map(value -> value.family() + ":" + value.targetDomain()).toList()
				.equals(request.families().stream().map(value -> value.family() + ":" + value.targetDomain()).toList())) throw stale();
		var result = policy.validate(request, eligibility.resolve(request.batch(), bearer, correlation));
		return new Revalidation(evaluation.policyVersion(), null, result.resourcePolicyVersion(), result.resourcesResolvedAt());
	}

	private Snapshot draft(UUID userId, UUID id, long version) {
		var snapshot = writer.required(userId, id);
		if (!"DRAFT".equals(snapshot.plan().status())) throw conflict("SUPPORT_PLAN_NOT_DRAFT", "Only a native draft accepts this command");
		if (snapshot.plan().version() != version) throw versionConflict();
		return snapshot;
	}

	private void requireAdaptiveConfirmation(SupportPlanEntity plan) {
		if (plan.checklistProvenance() != null) {
			throw conflict("ADAPTIVE_REVIEW_CONFIRM_REQUIRED", "Checklist-bound drafts require adaptive review confirmation");
		}
	}

	CurrentEntitlementResponse paid(UUID userId, String bearer, UUID correlation) {
		var value = entitlements.current(userId, bearer, correlation);
		if (value.packageCode() == ServicePackage.FREE) throw new ApiException(HttpStatus.FORBIDDEN,
				"SUPPORT_PLAN_ENTITLEMENT_REQUIRED", "A current Plus or Premium entitlement is required");
		return value;
	}

	private void requireSafeProposal(SupportEvaluationV2Service.EvaluationView evaluation) {
		if (evaluation.safetyEvidence().status() == SafetyStatus.POSITIVE_SAFETY_SCREEN) {
			throw conflict("SUPPORT_PLAN_SAFETY_REVIEW_REQUIRED", "Review current safety support before proposing a plan");
		}
	}

	private String hash(String value) {
		try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
		catch (Exception exception) { throw new IllegalStateException("SHA-256 is unavailable", exception); }
	}
	private ApiException stale() { return conflict("SUPPORT_PLAN_POLICY_STALE", "Native actions no longer match current Care admission policy"); }
	private ApiException versionConflict() { return new ApiException(HttpStatus.PRECONDITION_FAILED, "SUPPORT_PLAN_VERSION_MISMATCH", "SupportPlan version does not match If-Match"); }
	private ApiException idempotencyConflict() { return conflict("IDEMPOTENCY_KEY_REUSED", "Idempotency-Key was already used with a different plan command"); }
	private ApiException conflict(String code, String message) { return new ApiException(HttpStatus.CONFLICT, code, message); }
	public record ReplacementReview(String outcome, List<String> rationaleCodes, SupportPlanV3Service.SupportPlanV3View currentPlan,
			SupportPlanV3Service.SupportPlanV3View proposedPlan, ReassessmentSummaryView reassessmentSummary, java.time.Instant reviewedAt) { }
	public record History(List<SupportPlanV3Service.SupportPlanV3View> items, String nextCursor, boolean hasMore) { }
	record PreparedReplacement(ReplacementReview view, Revalidation evidence) { }
}
