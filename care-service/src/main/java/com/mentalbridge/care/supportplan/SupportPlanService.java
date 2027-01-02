package com.mentalbridge.care.supportplan;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.mentalbridge.care.assessment.SafetyStatus;
import com.mentalbridge.care.entitlement.CurrentEntitlementResponse;
import com.mentalbridge.care.entitlement.CurrentEntitlementResponse.ServicePackage;
import com.mentalbridge.care.entitlement.EntitlementClient;
import com.mentalbridge.care.resourceeligibility.ResourceEligibilityClient;
import com.mentalbridge.care.reassessment.ReassessmentSummaryService;
import com.mentalbridge.care.reassessment.ReassessmentSummaryView;
import com.mentalbridge.care.screeningepisode.ScreeningEpisodeService;
import com.mentalbridge.care.shared.ApiException;
import com.mentalbridge.care.support.SupportEvaluationService;
import com.mentalbridge.care.support.SupportEvaluationV2Service;
import com.mentalbridge.care.supportplan.SupportPlanPolicy.ResourceDraft;
import com.mentalbridge.care.supportplan.SupportPlanPolicy.FamilyDraft;
import com.mentalbridge.care.supportplan.SupportPlanPolicy.Proposal;
import com.mentalbridge.care.supportplan.SupportPlanPolicy.SelectedResource;
import com.mentalbridge.care.supportplan.SupportPlanPolicy.SlotDraft;
import com.mentalbridge.care.supportplan.SupportPlanWriter.Choice;
import com.mentalbridge.care.supportplan.SupportPlanWriter.CommandOutcome;
import com.mentalbridge.care.supportplan.SupportPlanWriter.Revalidation;
import com.mentalbridge.care.supportplan.SupportPlanWriter.StoredPlan;

@Service
public class SupportPlanService {

	public static final String SELECTION_POLICY_VERSION = "mb-support-plan-selection-v1";
	private static final String RATIONALE = "MentalBridge đã ghép các lựa chọn hỗ trợ sức khỏe tổng quát theo từng miền sàng lọc, chính sách Care và phiên bản tài nguyên đã được duyệt. Đây không phải chẩn đoán hay kế hoạch điều trị.";
	private static final String STANDARD_SAFETY = "Nếu tình trạng của bạn thay đổi hoặc bạn cảm thấy không an toàn, hãy chủ động tìm hỗ trợ trực tiếp phù hợp tại khu vực bạn đã chọn.";
	private static final String DISCLAIMER = "Kế hoạch hỗ trợ này hỗ trợ sức khỏe tổng quát và tự quản lý; không phải chẩn đoán, đơn thuốc hoặc kế hoạch điều trị, và không thay thế hỗ trợ an toàn hay hỗ trợ chuyên môn.";
	private static final String LEGACY_RATIONALE = "MentalBridge Ä‘Ã£ ghÃ©p cÃ¡c lá»±a chá»n há»— trá»£ sá»©c khá»e tá»•ng quÃ¡t theo tá»«ng miá»n sÃ ng lá»c, chÃ­nh sÃ¡ch Care vÃ  phiÃªn báº£n tÃ i nguyÃªn Ä‘Ã£ Ä‘Æ°á»£c duyá»‡t. ÄÃ¢y khÃ´ng pháº£i cháº©n Ä‘oÃ¡n hay káº¿ hoáº¡ch Ä‘iá»u trá»‹.";
	private static final String LEGACY_STANDARD_SAFETY = "Náº¿u tÃ¬nh tráº¡ng cá»§a báº¡n thay Ä‘á»•i hoáº·c báº¡n cáº£m tháº¥y khÃ´ng an toÃ n, hÃ£y chá»§ Ä‘á»™ng tÃ¬m há»— trá»£ trá»±c tiáº¿p phÃ¹ há»£p táº¡i khu vá»±c báº¡n Ä‘Ã£ chá»n.";

	private final EntitlementClient entitlements;
	private final SupportEvaluationV2Service evaluations;
	private final ResourceEligibilityClient eligibility;
	private final SupportPlanPolicy policy;
	private final SupportPlanWriter writer;
	private final SupportPlanPersonalizationService personalizations;
	private final ReassessmentSummaryService reassessments;
	private final ScreeningEpisodeService screeningEpisodes;
	private final Clock clock;

	public SupportPlanService(EntitlementClient entitlements, SupportEvaluationV2Service evaluations,
			ResourceEligibilityClient eligibility, SupportPlanPolicy policy, SupportPlanWriter writer,
			SupportPlanPersonalizationService personalizations, ReassessmentSummaryService reassessments,
			ScreeningEpisodeService screeningEpisodes, Clock clock) {
		this.entitlements = entitlements;
		this.evaluations = evaluations;
		this.eligibility = eligibility;
		this.policy = policy;
		this.writer = writer;
		this.personalizations = personalizations;
		this.reassessments = reassessments;
		this.screeningEpisodes = screeningEpisodes;
		this.clock = clock;
	}

	public SupportPlanView propose(UUID userId, String bearerToken, String idempotencyKey,
			UUID correlationId, ProposeCommand command) {
		String requestHash = hash("supportEvaluationId=" + command.sourceSupportEvaluationId());
		var replay = writer.request(userId, idempotencyKey);
		if (replay != null) {
			if (!replay.getRequestHash().equals(requestHash)) {
				throw idempotencyConflict();
			}
			return view(writer.required(userId, replay.getPlanId()));
		}

		var personalization = personalizations.currentSnapshot(userId).orElse(null);
		CurrentEntitlementResponse entitlement = paidEntitlement(userId, bearerToken, correlationId);
		var evaluation = evaluations.getCurrentCompatible(userId, command.sourceSupportEvaluationId());
		screeningEpisodes.requiredEvaluationContext(userId, command.sourceSupportEvaluationId());
		var template = policy.template(evaluation, personalization);
		var proposalRequest = policy.request(template,
				eligibility.currentVersions(template.resourceIds(), bearerToken, correlationId));
		var resolved = eligibility.resolve(proposalRequest.batch(), bearerToken, correlationId);
		var proposal = policy.compose(proposalRequest, resolved, personalization);
		boolean safetyPositive = evaluation.safetyEvidence().status() == SafetyStatus.POSITIVE_SAFETY_SCREEN;
		var stored = writer.persist(userId, idempotencyKey, requestHash, evaluation, entitlement, proposal,
				personalization,
				RATIONALE, safetyPositive ? "REVIEW_SAFETY_GUIDANCE" : "STANDARD_SAFETY_REMINDER",
				safetyPositive ? SupportEvaluationService.SAFETY_FALLBACK : STANDARD_SAFETY, clock.instant());
		return view(stored);
	}

	public SupportPlanView changeChoices(UUID userId, String bearerToken, UUID planId, long expectedVersion,
			UUID correlationId, ReplaceChoicesCommand command) {
		var stored = writer.required(userId, planId);
		validateDraftVersion(stored, expectedVersion);
		var choices = admittedChoices(stored, command.slotSelections());
		if (sameChoices(stored, choices)) {
			return view(stored);
		}
		revalidate(userId, bearerToken, correlationId, stored, choices);
		return view(writer.changeChoices(userId, planId, expectedVersion, choices, clock.instant()));
	}

	public SupportPlanView activate(UUID userId, String bearerToken, UUID planId, long expectedVersion,
			String idempotencyKey, UUID correlationId) {
		String requestHash = hash("ACTIVATE\n" + planId + "\n" + expectedVersion);
		var replay = replay(userId, idempotencyKey, "ACTIVATE", requestHash);
		if (replay != null) {
			return view(replay);
		}
		var stored = writer.required(userId, planId);
		validateDraftVersion(stored, expectedVersion);
		var selections = stored.slots().stream().filter(slot -> slot.slot().selectedResource() != null)
				.map(slot -> new SlotSelection(slot.slot().slotKey(), slot.slot().selectedResource().resourceId(),
						Long.toString(slot.slot().selectedResource().contentVersion())))
				.toList();
		var choices = admittedChoices(stored, selections);
		var evidence = revalidate(userId, bearerToken, correlationId, stored, choices);
		return view(writer.activate(userId, planId, expectedVersion, idempotencyKey, requestHash,
				choices, evidence, correlationId, clock.instant()));
	}

	public SupportPlanView currentDraft(UUID userId) {
		return view(writer.currentDraft(userId));
	}

	public SupportPlanView currentPlan(UUID userId) {
		return view(writer.currentPlan(userId));
	}

	public SupportPlanView get(UUID userId, UUID planId) {
		return view(writer.required(userId, planId));
	}

	public SupportPlanHistoryView history(UUID userId, int limit, String cursor) {
		Cursor decoded = decode(cursor);
		var rows = writer.history(userId, 2, decoded == null ? null : decoded.time(),
				decoded == null ? null : decoded.id(), limit + 1);
		boolean hasMore = rows.size() > limit;
		var items = rows.stream().limit(limit).map(this::view).toList();
		String nextCursor = hasMore
				? encode(rows.get(limit - 1).plan().updatedAt(), rows.get(limit - 1).plan().id())
				: null;
		return new SupportPlanHistoryView(items, nextCursor, hasMore);
	}

	public SupportPlanView changeStatus(UUID userId, UUID planId, long expectedVersion, String targetStatus,
			String completionReason) {
		requireLegacy(writer.required(userId, planId).plan());
		if (!List.of("ACTIVE", "PAUSED", "COMPLETED", "DISCARDED").contains(targetStatus)) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "SUPPORT_PLAN_STATUS_INVALID",
					"Target status must be ACTIVE, PAUSED, COMPLETED, or DISCARDED");
		}
		if (completionReason != null && !"COMPLETED".equals(targetStatus)) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "SUPPORT_PLAN_COMPLETION_REASON_INVALID",
					"Completion reason is accepted only when completing a SupportPlan");
		}
		if (completionReason != null
				&& !List.of("USER_DECISION", "PLAN_NO_LONGER_FITS", "OTHER").contains(completionReason)) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "SUPPORT_PLAN_COMPLETION_REASON_INVALID",
					"Completion reason is not supported");
		}
		return view(writer.transition(userId, planId, expectedVersion, targetStatus,
				completionReason, clock.instant()));
	}

	public ReplacementReviewView reviewReplacement(UUID userId, String bearerToken, UUID draftId,
			long draftVersion, UUID correlationId, ReplacePlanCommand command) {
		return replacementReview(userId, bearerToken, draftId, draftVersion, correlationId, command).view();
	}

	public SupportPlanView replace(UUID userId, String bearerToken, UUID draftId, long draftVersion,
			String idempotencyKey, UUID correlationId, ReplacePlanCommand command) {
		String requestHash = hash("REPLACE\n" + draftId + "\n" + draftVersion + "\n"
				+ command.currentSupportPlanId() + "\n" + command.currentVersion() + "\n"
				+ command.reassessmentSummaryId());
		var replay = replay(userId, idempotencyKey, "REPLACE", requestHash);
		if (replay != null) {
			return view(replay);
		}
		var review = replacementReview(userId, bearerToken, draftId, draftVersion, correlationId, command);
		if ("CURRENT_PLAN_VALID_NO_BETTER_ALTERNATIVE".equals(review.view().outcome())) {
			throw new ApiException(HttpStatus.CONFLICT, "SUPPORT_PLAN_REPLACEMENT_UNCHANGED",
					"The proposed SupportPlan does not change the current exact resource selection");
		}
		return view(writer.replace(userId, draftId, draftVersion, command.currentSupportPlanId(),
				command.currentVersion(), idempotencyKey, requestHash, review.choices(), review.evidence(),
				command.reassessmentSummaryId(), review.view().outcome(), correlationId, clock.instant()));
	}

	PreparedPlanChange preparePlanChange(UUID userId, String bearerToken, UUID resourceId,
			long resourceVersion, UUID expectedCurrentPlanId, Long expectedCurrentPlanVersion,
			UUID correlationId) {
		var current = writer.currentPlan(userId);
		if (expectedCurrentPlanId != null && (!expectedCurrentPlanId.equals(current.plan().id())
				|| expectedCurrentPlanVersion == null
				|| expectedCurrentPlanVersion.longValue() != current.plan().version())) {
			throw new ApiException(HttpStatus.CONFLICT, "PLAN_CHANGE_REQUEST_STALE",
					"The SupportPlan reviewed for this proposal is no longer current");
		}
		var entitlement = paidEntitlement(userId, bearerToken, correlationId);
		var evaluation = evaluations.getCurrentCompatible(userId, current.plan().supportEvaluationId());
		var template = policy.template(evaluation);
		assertTemplateCompatibility(current, template.families(), template.slots());
		var proposedKey = resourceId + ":" + resourceVersion;
		if (current.slots().stream().map(value -> value.slot().selectedResource())
				.filter(java.util.Objects::nonNull).anyMatch(value -> value.key().equals(proposedKey))) {
			throw new ApiException(HttpStatus.CONFLICT, "PLAN_CHANGE_NO_CHANGE",
					"The proposed exact resource version is already selected");
		}
		var specs = template.slots().stream().collect(java.util.stream.Collectors.toMap(
				SupportPlanPolicy.SlotSpec::slotId, value -> value));
		var target = current.slots().stream().filter(value -> {
			var spec = specs.get(value.slot().slotKey());
			return spec != null && spec.resourceIds().contains(resourceId.toString());
		}).findFirst().orElseThrow(() -> new ApiException(HttpStatus.CONFLICT,
				"PLAN_CHANGE_RESOURCE_INADMISSIBLE",
				"The proposed resource is not admitted by any current SupportPlan slot"));
		var selections = current.slots().stream().flatMap(value -> {
			if (value == target) {
				return java.util.stream.Stream.of(
						new SelectedResource(value.slot().slotKey(), resourceId, resourceVersion));
			}
			var selected = value.slot().selectedResource();
			return selected == null ? java.util.stream.Stream.empty()
					: java.util.stream.Stream.of(new SelectedResource(value.slot().slotKey(),
							selected.resourceId(), selected.contentVersion()));
		})
				.toList();
		var request = policy.revalidationRequest(evaluation, selections);
		var response = eligibility.resolve(request.batch(), bearerToken, correlationId);
		var result = policy.validate(request, response);
		var proposedResource = policy.exactResource(request, response, target.slot().slotKey(),
				resourceId, resourceVersion);
		var families = current.families().stream().map(value ->
				new FamilyDraft(value.family(), value.targetDomain(), value.focusTitle(),
						value.focusRationale(), value.focusReasonCode())).toList();
		var slots = current.slots().stream().map(value -> {
			var selected = value == target ? proposedResource : value.slot().selectedResource();
			var candidates = new java.util.LinkedHashMap<String, ResourceDraft>();
			if (value == target && value.slot().selectedResource() != null) {
				candidates.put(value.slot().selectedResource().key(), value.slot().selectedResource());
			}
			value.alternatives().stream().map(SupportPlanSlotAlternativeEntity::resource)
					.forEach(resource -> candidates.putIfAbsent(resource.key(), resource));
			candidates.remove(selected.key());
			return new SlotDraft(value.slot().slotKey(), value.slot().slotKind(),
					value.slot().targetDomain(), value.slot().purposeCode(), selected,
					List.copyOf(candidates.values()));
		}).toList();
		var proposal = new Proposal(families, slots, result.resourcePolicyVersion(), result.resourcesResolvedAt());
		var choices = slots.stream().filter(value -> value.selectedResource() != null)
				.map(value -> new Choice(value.slotId(), value.selectedResource())).toList();
		var evidence = new Revalidation(evaluation.policyVersion(), entitlement,
				result.resourcePolicyVersion(), result.resourcesResolvedAt());
		return new PreparedPlanChange(current, target.slot().slotKey(), target.slot().selectedResource(),
				proposedResource, evaluation, entitlement, proposal, choices, evidence);
	}

	private ReplacementReview replacementReview(UUID userId, String bearerToken, UUID draftId,
			long draftVersion, UUID correlationId, ReplacePlanCommand command) {
		var draft = writer.required(userId, draftId);
		var current = writer.required(userId, command.currentSupportPlanId());
		validateDraftVersion(draft, draftVersion);
		validateCurrentVersion(current, command.currentVersion(), draftId);
		ReassessmentSummaryView summary = reassessments.currentForPlanReview(userId,
				command.reassessmentSummaryId());
		assertReassessmentScreeningContext(userId, draft, summary);
		CurrentEntitlementResponse entitlement = paidEntitlement(userId, bearerToken, correlationId);
		String currentFailure = currentInadmissibility(userId, bearerToken, correlationId, current, entitlement);
		var choices = selectedChoices(draft);
		var evidence = revalidate(userId, bearerToken, correlationId, draft, choices, entitlement);
		String outcome = currentFailure != null ? "CURRENT_PLAN_NOT_ADMISSIBLE"
				: sameExactResources(current, draft) ? "CURRENT_PLAN_VALID_NO_BETTER_ALTERNATIVE"
				: "CURRENT_PLAN_VALID_ALTERNATIVES_AVAILABLE";
		var rationale = currentFailure != null ? List.of(currentFailure, "PROPOSED_PLAN_ADMISSIBLE")
				: "CURRENT_PLAN_VALID_NO_BETTER_ALTERNATIVE".equals(outcome)
						? List.of("CURRENT_PLAN_ADMISSIBLE", "EXACT_SELECTION_UNCHANGED")
						: List.of("CURRENT_PLAN_ADMISSIBLE", "PROPOSED_SELECTION_DIFFERS");
		var review = new ReplacementReviewView(outcome, rationale, comparison(current, draft),
				view(current), view(draft), summary, clock.instant());
		return new ReplacementReview(review, choices, evidence);
	}

	private void assertReassessmentScreeningContext(UUID userId, StoredPlan draft,
			ReassessmentSummaryView summary) {
		var evaluation = evaluations.getCurrentCompatible(userId, draft.plan().supportEvaluationId());
		var expected = evaluation.contributingDomains().stream()
				.collect(java.util.stream.Collectors.toMap(
						SupportEvaluationV2Service.DomainContributionView::instrument,
						SupportEvaluationV2Service.DomainContributionView::assessmentId));
		var actual = summary.screening().trends().stream()
				.filter(trend -> trend.current() != null)
				.collect(java.util.stream.Collectors.toMap(
						ReassessmentSummaryView.ScreeningTrend::instrument,
						trend -> trend.current().assessmentId()));
		if (!expected.equals(actual)) {
			throw new ApiException(HttpStatus.CONFLICT, "REASSESSMENT_SCREENING_CONTEXT_MISMATCH",
					"Reassessment summary and proposed SupportPlan must use the same PHQ-9 and GAD-7 evidence");
		}
	}

	private String currentInadmissibility(UUID userId, String bearerToken, UUID correlationId,
			StoredPlan current, CurrentEntitlementResponse entitlement) {
		try {
			revalidate(userId, bearerToken, correlationId, current, selectedChoices(current), entitlement);
			return null;
		}
		catch (ApiException exception) {
			if (List.of("SUPPORT_EVALUATION_STALE", "SUPPORT_PLAN_POLICY_STALE", "RESOURCE_VERSION_STALE",
					"SUPPORT_PLAN_INVALID_CHOICE", "SUPPORT_PLAN_CORE_UNAVAILABLE").contains(exception.code())) {
				return exception.code();
			}
			throw exception;
		}
	}

	private void validateCurrentVersion(StoredPlan current, long expectedVersion, UUID draftId) {
		if (current.plan().id().equals(draftId)
				|| !List.of("ACTIVE", "PAUSED").contains(current.plan().status())) {
			throw new ApiException(HttpStatus.CONFLICT, "SUPPORT_PLAN_TRANSITION_INVALID",
					"Replacement requires the current ACTIVE or PAUSED SupportPlan");
		}
		if (current.plan().version() != expectedVersion) {
			throw new ApiException(HttpStatus.PRECONDITION_FAILED, "SUPPORT_PLAN_VERSION_MISMATCH",
					"Current SupportPlan version does not match the replacement review");
		}
	}

	private List<Choice> selectedChoices(StoredPlan stored) {
		var selections = stored.slots().stream().filter(slot -> slot.slot().selectedResource() != null)
				.map(slot -> new SlotSelection(slot.slot().slotKey(), slot.slot().selectedResource().resourceId(),
						Long.toString(slot.slot().selectedResource().contentVersion())))
				.toList();
		return admittedChoices(stored, selections);
	}

	private boolean sameExactResources(StoredPlan current, StoredPlan proposed) {
		var currentKeys = current.slots().stream().filter(slot -> slot.slot().selectedResource() != null)
				.collect(java.util.stream.Collectors.toMap(slot -> slot.slot().slotKey(),
						slot -> slot.slot().selectedResource().key()));
		var proposedKeys = proposed.slots().stream().filter(slot -> slot.slot().selectedResource() != null)
				.collect(java.util.stream.Collectors.toMap(slot -> slot.slot().slotKey(),
						slot -> slot.slot().selectedResource().key()));
		return currentKeys.equals(proposedKeys);
	}

	private List<ComparisonItemView> comparison(StoredPlan current, StoredPlan proposed) {
		var proposedBySlot = proposed.slots().stream().collect(java.util.stream.Collectors.toMap(
				value -> value.slot().slotKey(), value -> value));
		var items = new ArrayList<ComparisonItemView>();
		for (var currentSlot : current.slots()) {
			var proposedSlot = proposedBySlot.remove(currentSlot.slot().slotKey());
			var currentResource = resource(currentSlot.slot().selectedResource());
			var proposedResource = proposedSlot == null ? null : resource(proposedSlot.slot().selectedResource());
			String change = currentResource == null ? proposedResource == null ? "UNCHANGED" : "ADDED"
					: proposedResource == null ? "REMOVED"
							: currentSlot.slot().selectedResource().key()
									.equals(proposedSlot.slot().selectedResource().key()) ? "UNCHANGED" : "CHANGED";
			items.add(new ComparisonItemView(change, currentSlot.slot().slotKey(), currentResource,
					proposedSlot == null ? null : proposedSlot.slot().slotKey(), proposedResource));
		}
		for (var proposedSlot : proposedBySlot.values()) {
			if (proposedSlot.slot().selectedResource() == null) {
				continue;
			}
			items.add(new ComparisonItemView("ADDED", null, null, proposedSlot.slot().slotKey(),
					resource(proposedSlot.slot().selectedResource())));
		}
		return List.copyOf(items);
	}

	private Revalidation revalidate(UUID userId, String bearerToken, UUID correlationId,
			StoredPlan stored, List<Choice> choices) {
		var entitlement = paidEntitlement(userId, bearerToken, correlationId);
		return revalidate(userId, bearerToken, correlationId, stored, choices, entitlement);
	}

	private Revalidation revalidate(UUID userId, String bearerToken, UUID correlationId,
			StoredPlan stored, List<Choice> choices, CurrentEntitlementResponse entitlement) {
		var evaluation = evaluations.getCurrentCompatible(userId, stored.plan().supportEvaluationId());
		var selected = choices.stream().map(choice -> new SelectedResource(choice.slotId(),
				choice.resource().resourceId(), choice.resource().contentVersion())).toList();
		var request = policy.revalidationRequest(evaluation, selected);
		assertTemplateCompatibility(stored, request.families(), request.slots());
		var result = policy.validate(request, eligibility.resolve(request.batch(), bearerToken, correlationId));
		return new Revalidation(evaluation.policyVersion(), entitlement, result.resourcePolicyVersion(),
				result.resourcesResolvedAt());
	}

	private CurrentEntitlementResponse paidEntitlement(UUID userId, String bearerToken, UUID correlationId) {
		var entitlement = entitlements.current(userId, bearerToken, correlationId);
		if (entitlement.packageCode() == ServicePackage.FREE) {
			throw new ApiException(HttpStatus.FORBIDDEN, "SUPPORT_PLAN_ENTITLEMENT_REQUIRED",
					"A current PLUS or PREMIUM entitlement is required for SupportPlan");
		}
		return entitlement;
	}

	private void validateDraftVersion(StoredPlan stored, long expectedVersion) {
		if (!"DRAFT".equals(stored.plan().status())) {
			throw new ApiException(HttpStatus.CONFLICT, "SUPPORT_PLAN_NOT_DRAFT",
					"Only a SupportPlan draft accepts this command");
		}
		if (stored.plan().version() != expectedVersion) {
			throw new ApiException(HttpStatus.PRECONDITION_FAILED, "SUPPORT_PLAN_VERSION_MISMATCH",
					"SupportPlan version does not match If-Match");
		}
	}

	private void assertTemplateCompatibility(StoredPlan stored,
			List<SupportPlanPolicy.FamilyDraft> families, List<SupportPlanPolicy.SlotSpec> slots) {
		var storedFamilies = stored.families().stream()
				.map(family -> family.family() + ':' + family.templateVersion() + ':' + family.targetDomain()).toList();
		var currentFamilies = families.stream()
				.map(family -> family.family() + ":1:" + family.targetDomain()).toList();
		if (!storedFamilies.equals(currentFamilies)) {
			throw new ApiException(HttpStatus.CONFLICT, "SUPPORT_PLAN_POLICY_STALE",
					"SupportPlan template policy changed before the command");
		}
		var specs = new HashMap<String, SupportPlanPolicy.SlotSpec>();
		slots.forEach(slot -> specs.put(slot.slotId(), slot));
		for (var storedSlot : stored.slots()) {
			var slot = storedSlot.slot();
			var spec = specs.get(slot.slotKey());
			if (spec == null || !spec.kind().equals(slot.slotKind())
					|| !spec.targetDomain().equals(slot.targetDomain())
					|| !spec.purposeCode().equals(slot.purposeCode())) {
				throw new ApiException(HttpStatus.CONFLICT, "SUPPORT_PLAN_POLICY_STALE",
						"SupportPlan slot policy changed before the command");
			}
		}
	}

	private List<Choice> admittedChoices(StoredPlan stored, List<SlotSelection> selections) {
		Map<String, SupportPlanWriter.StoredSlot> bySlot = new HashMap<>();
		stored.slots().forEach(slot -> bySlot.put(slot.slot().slotKey(), slot));
		var choices = new ArrayList<Choice>();
		for (SlotSelection selection : selections) {
			var slot = bySlot.get(selection.slotId());
			if (slot == null) {
				throw invalidChoice();
			}
			long contentVersion;
			try {
				contentVersion = Long.parseLong(selection.contentVersion());
			}
			catch (NumberFormatException exception) {
				throw invalidChoice();
			}
			var requestedKey = selection.resourceId() + ":" + contentVersion;
			var candidates = new ArrayList<ResourceDraft>();
			if (slot.slot().selectedResource() != null) {
				candidates.add(slot.slot().selectedResource());
			}
			candidates.addAll(slot.alternatives().stream()
					.map(SupportPlanSlotAlternativeEntity::resource).toList());
			var resource = candidates.stream().filter(candidate -> candidate.key().equals(requestedKey))
					.findFirst().orElseThrow(this::invalidChoice);
			choices.add(new Choice(selection.slotId(), resource));
		}
		return List.copyOf(choices);
	}

	private boolean sameChoices(StoredPlan stored, List<Choice> choices) {
		Map<String, String> requested = new HashMap<>();
		for (Choice choice : choices) {
			if (requested.put(choice.slotId(), choice.resource().key()) != null) {
				return false;
			}
		}
		Map<String, String> current = new HashMap<>();
		stored.slots().stream().filter(slot -> slot.slot().selectedResource() != null)
				.forEach(slot -> current.put(slot.slot().slotKey(), slot.slot().selectedResource().key()));
		return current.equals(requested);
	}

	private CommandOutcome replay(UUID userId, String idempotencyKey, String type, String requestHash) {
		var replay = writer.command(userId, idempotencyKey);
		if (replay == null) {
			return null;
		}
		if (!type.equals(replay.commandType()) || !requestHash.equals(replay.requestHash())) {
			throw idempotencyConflict();
		}
		return replay;
	}

	private SupportPlanView view(StoredPlan stored) {
		var selections = stored.slots().stream().filter(slot -> slot.slot().selectedResource() != null)
				.collect(java.util.stream.Collectors.toMap(slot -> slot.slot().slotKey(),
						slot -> slot.slot().selectedResource()));
		var plan = stored.plan();
		return view(stored, selections, plan.status(), plan.version(), plan.updatedAt(), plan.activatedAt());
	}

	private SupportPlanView view(CommandOutcome outcome) {
		Map<String, ResourceDraft> selections = new HashMap<>();
		for (var reference : outcome.selections()) {
			var storedSlot = outcome.plan().slots().stream()
					.filter(slot -> slot.slot().slotKey().equals(reference.slotId())).findFirst().orElseThrow();
			var candidates = new ArrayList<ResourceDraft>();
			if (storedSlot.slot().selectedResource() != null) {
				candidates.add(storedSlot.slot().selectedResource());
			}
			candidates.addAll(storedSlot.alternatives().stream()
					.map(SupportPlanSlotAlternativeEntity::resource).toList());
			var key = reference.resourceId() + ":" + reference.contentVersion();
			selections.put(reference.slotId(), candidates.stream().filter(candidate -> candidate.key().equals(key))
					.findFirst().orElseThrow());
		}
		Instant activatedAt = "ACTIVE".equals(outcome.resultingStatus()) ? outcome.resultingUpdatedAt() : null;
		return view(outcome.plan(), selections, outcome.resultingStatus(), outcome.resultingVersion(),
				outcome.resultingUpdatedAt(), activatedAt);
	}

	private SupportPlanView view(StoredPlan stored, Map<String, ResourceDraft> selections, String status,
			long version, Instant updatedAt, Instant activatedAt) {
		var plan = stored.plan();
		requireLegacy(plan);
		var families = stored.families().stream().map(family -> new TemplateFamilyView(family.family(),
				family.templateVersion(), family.targetDomain())).toList();
		var slots = stored.slots().stream().map(storedSlot -> {
			var selected = selections.get(storedSlot.slot().slotKey());
			var candidates = new ArrayList<ResourceDraft>();
			if (storedSlot.slot().selectedResource() != null) {
				candidates.add(storedSlot.slot().selectedResource());
			}
			candidates.addAll(storedSlot.alternatives().stream()
					.map(SupportPlanSlotAlternativeEntity::resource).toList());
			var alternatives = candidates.stream().filter(candidate -> selected == null || !candidate.key().equals(selected.key()))
					.collect(java.util.stream.Collectors.toMap(ResourceDraft::key, value -> value, (left, right) -> left,
							java.util.LinkedHashMap::new)).values().stream().map(this::resource).toList();
			return new SlotView(storedSlot.slot().slotKey(), storedSlot.slot().slotKind(),
					storedSlot.slot().targetDomain(), storedSlot.slot().purposeCode(), resource(selected), alternatives);
		}).toList();
		return new SupportPlanView(plan.id(), status, version,
				new SourceView(plan.supportEvaluationId(), 2, plan.evaluationPolicyVersion(), plan.evaluatedAt(),
						plan.selectionPolicyVersion(), plan.resourcePolicyVersion(), plan.resourcesResolvedAt()),
				new EntitlementView(plan.entitlementPackage(), plan.entitlementSource(),
						plan.entitlementPolicyVersion(), plan.entitlementVersion(), plan.entitlementDecidedAt()),
				new RationaleView(plan.rationaleCode(), displayRationale(plan)),
				new SafetyView(plan.safetyStatus(), plan.safetyReasonCode(), plan.safetyPolicyVersion(),
						plan.safetyGuidanceCode(), displaySafetyGuidance(plan)),
				families, slots, selections.size(), plan.createdAt(), updatedAt, activatedAt,
				plan.completedAt(), plan.completionReason(), plan.supersededAt(), plan.discardedAt(),
				"WELLBEING_SUPPORT_NOT_TREATMENT", DISCLAIMER);
	}

	private Cursor decode(String cursor) {
		if (cursor == null || cursor.isBlank()) return null;
		try {
			String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8)
					.split("\\|", 2);
			return new Cursor(Instant.parse(parts[0]), UUID.fromString(parts[1]));
		}
		catch (RuntimeException exception) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_CURSOR", "SupportPlan history cursor is invalid");
		}
	}

	private String encode(Instant time, UUID id) {
		return Base64.getUrlEncoder().withoutPadding()
				.encodeToString((time + "|" + id).getBytes(StandardCharsets.UTF_8));
	}

	private ResourceView resource(ResourceDraft resource) {
		if (resource == null) {
			return null;
		}
		return new ResourceView(resource.resourceId(), Long.toString(resource.contentVersion()),
				resource.publicationId(), resource.role(), resource.category(), resource.title(), resource.summary(),
				resource.externalUrl());
	}

	private String hash(String canonical) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
					.digest(canonical.getBytes(StandardCharsets.UTF_8)));
		}
		catch (Exception exception) {
			throw new IllegalStateException("SHA-256 is unavailable", exception);
		}
	}

	private ApiException invalidChoice() {
		return new ApiException(HttpStatus.CONFLICT, "SUPPORT_PLAN_INVALID_CHOICE",
				"A requested resource version is not admitted for its SupportPlan slot");
	}

	private ApiException idempotencyConflict() {
		return new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
				"Idempotency-Key was already used with a different SupportPlan command");
	}

	static String displayRationale(SupportPlanEntity plan) {
		return legacySystemCopy(plan) && "DOMAIN_AWARE_WELLBEING_SUPPORT".equals(plan.rationaleCode())
				&& LEGACY_RATIONALE.equals(plan.rationaleText()) ? RATIONALE : plan.rationaleText();
	}

	static String displaySafetyGuidance(SupportPlanEntity plan) {
		return legacySystemCopy(plan) && "NEGATIVE_SAFETY_SCREEN".equals(plan.safetyStatus())
				&& "STANDARD_SAFETY_REMINDER".equals(plan.safetyGuidanceCode())
				&& LEGACY_STANDARD_SAFETY.equals(plan.safetyGuidance()) ? STANDARD_SAFETY : plan.safetyGuidance();
	}

	private static boolean legacySystemCopy(SupportPlanEntity plan) {
		return plan.modelVersion() == 2 && SELECTION_POLICY_VERSION.equals(plan.selectionPolicyVersion());
	}

	static String disclaimer() { return DISCLAIMER; }

	private void requireLegacy(SupportPlanEntity plan) {
		if (plan.modelVersion() != 2) {
			throw new ApiException(HttpStatus.CONFLICT, "SUPPORT_PLAN_MODEL_VERSION_UNSUPPORTED",
					"Use the native v3 SupportPlan boundary for this plan");
		}
	}

	public record ProposeCommand(UUID sourceSupportEvaluationId) { }
	public record SlotSelection(String slotId, UUID resourceId, String contentVersion) { }
	public record ReplaceChoicesCommand(List<SlotSelection> slotSelections) { }
	public record ReplacePlanCommand(UUID currentSupportPlanId, long currentVersion, UUID reassessmentSummaryId) { }
	public record ComparisonItemView(String change, String currentSlotId, ResourceView currentResource,
			String proposedSlotId, ResourceView proposedResource) { }
	public record ReplacementReviewView(String outcome, List<String> rationaleCodes,
			List<ComparisonItemView> comparison, SupportPlanView currentPlan, SupportPlanView proposedPlan,
			ReassessmentSummaryView reassessmentSummary, Instant reviewedAt) { }
	private record ReplacementReview(ReplacementReviewView view, List<Choice> choices, Revalidation evidence) { }
	record PreparedPlanChange(StoredPlan current, String targetSlotId, ResourceDraft currentResource,
			ResourceDraft proposedResource, SupportEvaluationV2Service.EvaluationView evaluation,
			CurrentEntitlementResponse entitlement, Proposal proposal, List<Choice> choices,
			Revalidation evidence) { }
	public record SourceView(UUID supportEvaluationId, int evaluationVersion, String evaluationPolicyVersion,
			Instant evaluatedAt, String selectionPolicyVersion, String resourceEligibilityPolicyVersion,
			Instant resourcesResolvedAt) { }
	public record EntitlementView(String packageCode, String source, String policyVersion, long version,
			Instant decidedAt) { }
	public record RationaleView(String code, String text) { }
	public record SafetyView(String status, String reasonCode, String policyVersion, String guidanceCode,
			String guidance) { }
	public record TemplateFamilyView(String family, int templateVersion, String targetDomain) { }
	public record ResourceView(UUID resourceId, String contentVersion, UUID publicationId, String role,
			String category, String title, String summary, String externalUrl) { }
	public record SlotView(String slotId, String kind, String targetDomain, String purposeCode,
			ResourceView selectedResource, List<ResourceView> allowedAlternatives) { }
	private record Cursor(Instant time, UUID id) { }
	public record SupportPlanHistoryView(List<SupportPlanView> items, String nextCursor, boolean hasMore) { }
	public record SupportPlanView(UUID supportPlanId, String status, long version, SourceView source,
			EntitlementView entitlement, RationaleView rationale, SafetyView safety,
			List<TemplateFamilyView> templateFamilies, List<SlotView> slots, int selectedResourceCount,
			Instant createdAt, Instant updatedAt, Instant activatedAt, Instant completedAt,
			String completionReason, Instant supersededAt, Instant discardedAt,
			String disclaimerCode, String disclaimer) { }
}
