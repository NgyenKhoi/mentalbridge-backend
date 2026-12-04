package com.mentalbridge.care.supportplan;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.care.profile.UserProfileRepository;
import com.mentalbridge.care.shared.ApiException;
import com.mentalbridge.care.supportplan.PlanActionSourcePolicy.EvidenceReference;

@Service
public class SupportPlanActivityOccurrenceService {

	static final String SCHEDULE_POLICY_VERSION = "support-plan-activity-schedule-v1";
	static final String SCHEDULE_POLICY_VERSION_V2 = "support-plan-activity-schedule-v2";
	private static final int INITIAL_HORIZON_DAYS = 14;
	private static final int MAX_QUERY_DAYS = 31;

	private final SupportPlanRepository plans;
	private final SupportPlanSlotRepository slots;
	private final PlanActionRepository actions;
	private final SupportPlanActivityScheduleRepository schedules;
	private final SupportPlanActivityOccurrenceRepository occurrences;
	private final UserProfileRepository profiles;
	private final SupportPlanPersonalizationService personalizations;
	private final Clock clock;
	private final ObjectMapper objectMapper;
	private final PlanActionSourcePolicy actionPolicy = new PlanActionSourcePolicy();

	public SupportPlanActivityOccurrenceService(SupportPlanRepository plans, SupportPlanSlotRepository slots,
			PlanActionRepository actions, SupportPlanActivityScheduleRepository schedules,
			SupportPlanActivityOccurrenceRepository occurrences, UserProfileRepository profiles,
			SupportPlanPersonalizationService personalizations, Clock clock, ObjectMapper objectMapper) {
		this.plans = plans;
		this.slots = slots;
		this.actions = actions;
		this.schedules = schedules;
		this.occurrences = occurrences;
		this.profiles = profiles;
		this.personalizations = personalizations;
		this.clock = clock;
		this.objectMapper = objectMapper;
	}

	String planTimezone(SupportPlanEntity plan) {
		if (plan.cycleTimezone() != null) return plan.cycleTimezone();
		return schedules.findBySupportPlanIdOrderByOrdinal(plan.id()).stream()
				.filter(value -> List.of("ACTIVE", "PAUSED").contains(value.status()))
				.map(SupportPlanActivityScheduleEntity::timezone).findFirst()
				.orElseGet(() -> profiles.findTimezoneByAccountId(plan.userId()).orElseThrow(() ->
						new ApiException(HttpStatus.NOT_FOUND, "PROFILE_NOT_FOUND", "Care profile was not found")));
	}

	@Transactional(readOnly = true)
	public List<Outcome> outcomes(UUID userId, Instant from, Instant to) {
		var plan = plans.findByUserIdAndStatusIn(userId, List.of("ACTIVE", "PAUSED")).orElseThrow(() ->
				new ApiException(HttpStatus.NOT_FOUND, "SUPPORT_PLAN_CURRENT_NOT_FOUND",
						"Current SupportPlan was not found"));
		return occurrences.findOutcomes(plan.id(), userId, from, to).stream()
				.map(value -> new Outcome(value.getState(), "COMPLETED".equals(value.getState())
						? value.getCompletedAt() : value.getSkippedAt()))
				.toList();
	}

	public record Outcome(String state, Instant recordedAt) { }

	@Transactional
	void activateUserDraft(SupportPlanEntity plan, Instant now) {
		assertCurrentPersonalization(plan);
		activate(plan, now);
	}

	@Transactional
	void activateReviewedDraft(SupportPlanEntity plan, Instant now) {
		personalization(plan);
		activate(plan, now);
	}

	@Transactional
	void activate(SupportPlanEntity plan, Instant now) {
		String timezone = SupportPlanCycle.applies(plan) && plan.cycleTimezone() != null ? plan.cycleTimezone()
				: profiles.findTimezoneByAccountId(plan.userId()).orElseThrow(() -> new ApiException(
				HttpStatus.NOT_FOUND, "PROFILE_NOT_FOUND", "Care profile was not found"));
		ZoneId zone = zone(timezone);
		LocalDate start = now.atZone(zone).toLocalDate();
		var selectedSlots = slots.findBySupportPlanIdOrderByOrdinal(plan.id()).stream()
				.filter(slot -> slot.selectedResource() != null).toList();
		if (schedules.findBySupportPlanIdOrderByOrdinal(plan.id()).isEmpty()) {
			prepareDraft(plan, now);
		}
		Map<String, SupportPlanSlotEntity> slotByKey = new HashMap<>();
		selectedSlots.forEach(slot -> slotByKey.put(slot.slotKey(), slot));
		Map<UUID, PlanActionEntity> actionById = new HashMap<>();
		actions.findBySupportPlanIdAndUserIdOrderByPlanFocusIdAscOrdinalAsc(plan.id(), plan.userId())
				.forEach(action -> actionById.put(action.id(), action));
		for (var schedule : schedules.findBySupportPlanIdForUpdate(plan.id())) {
			if (!"DRAFT".equals(schedule.status())) continue;
			if (SupportPlanCycle.applies(plan) && "REASSESSMENT_SCREENING".equals(schedule.sourceActionType())) {
				schedule.moveDraftOnce(SupportPlanCycle.view(plan, now).reviewDueOn(), now);
			}
			if (schedule.sourceActionId() == null) {
				var slot = slotByKey.get(schedule.sourceSlotKey());
				if (slot == null) {
					schedule.end(schedule.effectiveFrom(), now);
				}
				else {
					schedule.activate(plan.version(), slot, now);
				}
			}
			else {
				var action = actionById.get(schedule.sourceActionId());
				if (action == null || "ENDED".equals(action.status())) {
					schedule.end(schedule.effectiveFrom(), now);
				}
				else {
					schedule.activate(plan.version(), action, now);
				}
			}
		}
		schedules.flush();
		generate(plan, start, start.plusDays(INITIAL_HORIZON_DAYS - 1), now);
	}

	@Transactional
	void prepareDraft(SupportPlanEntity plan, Instant now) {
		if (!"DRAFT".equals(plan.status())) return;
		if (plan.modelVersion() == 3) {
			prepareNativeDraft(plan, now);
			return;
		}
		String timezone = profiles.findTimezoneByAccountId(plan.userId()).orElseThrow(() -> new ApiException(
				HttpStatus.NOT_FOUND, "PROFILE_NOT_FOUND", "Care profile was not found"));
		LocalDate start = now.atZone(zone(timezone)).toLocalDate();
		var personalization = personalization(plan);
		String preferredRecurrenceType = personalization != null
				&& personalization.desiredPace() == SupportPlanPersonalizationService.DesiredPace.ACTIVE
						? "DAILY" : "WEEKLY";
		String preferredDaypart = personalization == null || personalization.preferredDaypart() == null
				? null : personalization.preferredDaypart().name();
		int dailyBudget = personalization == null || personalization.dailyTimeBudgetMinutes() == null
				? 10 : personalization.dailyTimeBudgetMinutes();
		var selectedSlots = slots.findBySupportPlanIdOrderByOrdinal(plan.id()).stream()
				.filter(slot -> slot.selectedResource() != null).toList();
		int duration = defaultDuration(dailyBudget, selectedSlots.size());
		boolean reducedCadence = selectedSlots.size() * 5 > dailyBudget;
		int activitiesPerDay = Math.max(1, dailyBudget / duration);
		LocalTime preferredTime = defaultTime(personalization);
		for (int index = 0; index < selectedSlots.size(); index++) {
			var slot = selectedSlots.get(index);
			if (slot.selectedResource() == null || schedules.currentForSlot(plan.id(), slot.slotKey()).isPresent()) {
				continue;
			}
			String recurrenceType = reducedCadence ? "WEEKLY" : preferredRecurrenceType;
			Short daysMask = "DAILY".equals(recurrenceType) ? null
					: defaultDaysMask(start, personalization, index, reducedCadence, activitiesPerDay);
			int timePosition = reducedCadence ? index % activitiesPerDay : index;
			LocalTime localTime = preferredTime.plusMinutes((long) timePosition * duration);
			schedules.save(SupportPlanActivityScheduleEntity.draftForSlot(UUID.randomUUID(), plan, slot,
					SCHEDULE_POLICY_VERSION_V2, recurrenceType, daysMask, preferredDaypart,
					duration, localTime, timezone, start, now));
		}
		schedules.flush();
	}

	private void prepareNativeDraft(SupportPlanEntity plan, Instant now) {
		if (SupportPlanCycle.applies(plan)) {
			prepareProposalDraft(plan, now);
			return;
		}
		String timezone = profiles.findTimezoneByAccountId(plan.userId()).orElseThrow(() -> new ApiException(
				HttpStatus.NOT_FOUND, "PROFILE_NOT_FOUND", "Care profile was not found"));
		LocalDate start = now.atZone(zone(timezone)).toLocalDate();
		var personalization = personalization(plan);
		var scheduledActions = actions.findBySupportPlanIdAndUserIdOrderByPlanFocusIdAscOrdinalAsc(plan.id(), plan.userId())
				.stream().filter(action -> List.of("RESOURCE", "EMOTION_CHECK_IN", "JOURNAL").contains(action.actionType()))
				.sorted(java.util.Comparator.comparingInt(PlanActionEntity::ordinal))
				.toList();
		int budget = personalization == null || personalization.dailyTimeBudgetMinutes() == null
				? 10 : personalization.dailyTimeBudgetMinutes();
		int duration = defaultDuration(budget, scheduledActions.size());
		boolean reduced = scheduledActions.size() * 5 > budget;
		int activitiesPerDay = Math.max(1, budget / duration);
		String recurrence = !reduced && personalization != null
				&& personalization.desiredPace() == SupportPlanPersonalizationService.DesiredPace.ACTIVE
				? "DAILY" : "WEEKLY";
		String daypart = personalization == null || personalization.preferredDaypart() == null
				? null : personalization.preferredDaypart().name();
		var current = schedules.findBySupportPlanIdOrderByOrdinal(plan.id()).stream()
				.filter(schedule -> !"ENDED".equals(schedule.status()))
				.map(SupportPlanActivityScheduleEntity::sourceActionId).collect(java.util.stream.Collectors.toSet());
		for (int index = 0; index < scheduledActions.size(); index++) {
			var action = scheduledActions.get(index);
			if (current.contains(action.id())) continue;
			Short days = "DAILY".equals(recurrence) ? null
					: defaultDaysMask(start, personalization, index, reduced, activitiesPerDay);
			int position = reduced ? index % activitiesPerDay : index;
			schedules.save(SupportPlanActivityScheduleEntity.revisionForAction(UUID.randomUUID(), plan, action,
					1, SCHEDULE_POLICY_VERSION_V2, recurrence, days, daypart, duration,
					defaultTime(personalization).plusMinutes((long) position * duration), timezone,
					start, null, false, "DRAFT", now));
		}
		schedules.flush();
	}

	private void prepareProposalDraft(SupportPlanEntity plan, Instant now) {
		String timezone = profiles.findTimezoneByAccountId(plan.userId()).orElseThrow(() -> new ApiException(
				HttpStatus.NOT_FOUND, "PROFILE_NOT_FOUND", "Care profile was not found"));
		plan.initializeCycle(timezone);
		LocalDate start = now.atZone(zone(timezone)).toLocalDate();
		var preferences = personalization(plan);
		var values = actions.findBySupportPlanIdAndUserIdOrderByPlanFocusIdAscOrdinalAsc(plan.id(), plan.userId())
				.stream().filter(action -> List.of("RESOURCE", "EMOTION_CHECK_IN", "JOURNAL", "REASSESSMENT_SCREENING")
						.contains(action.actionType())).sorted(java.util.Comparator.comparingInt(PlanActionEntity::ordinal)).toList();
		var existing = schedules.findBySupportPlanIdOrderByOrdinal(plan.id()).stream()
				.filter(schedule -> !"ENDED".equals(schedule.status())).map(SupportPlanActivityScheduleEntity::sourceActionId)
				.collect(java.util.stream.Collectors.toSet());
		proposalSchedules(plan, preferences, values, start, timezone, now).stream()
				.filter(schedule -> !existing.contains(schedule.sourceActionId())).forEach(schedules::save);
		schedules.flush();
	}

	List<SupportPlanActivityScheduleEntity> proposalSchedules(SupportPlanEntity plan,
			SupportPlanPersonalizationService.PersonalizationSnapshot preferences, List<PlanActionEntity> values,
			LocalDate start, String timezone, Instant now) {
		values = values.stream().filter(action -> List.of("RESOURCE", "EMOTION_CHECK_IN", "JOURNAL", "REASSESSMENT_SCREENING")
				.contains(action.actionType())).sorted(java.util.Comparator.comparingInt(PlanActionEntity::ordinal)).toList();
		var result = new java.util.ArrayList<SupportPlanActivityScheduleEntity>();
		int budget = preferences == null || preferences.dailyTimeBudgetMinutes() == null
				? 10 : preferences.dailyTimeBudgetMinutes();
		boolean emotion = values.stream().anyMatch(action -> "EMOTION_CHECK_IN".equals(action.actionType()));
		int recurringCount = (int) values.stream().filter(action -> List.of("RESOURCE", "JOURNAL").contains(action.actionType())).count();
		int remainingBudget = budget - (emotion ? 5 : 0);
		if (recurringCount > 0 && remainingBudget < 5) {
			throw new ApiException(HttpStatus.CONFLICT, "SUPPORT_PLAN_TIME_BUDGET_INCOMPATIBLE",
					"The daily emotion check-in leaves no time for the required resource activity");
		}
		int duration = defaultDuration(Math.max(5, remainingBudget), recurringCount);
		boolean reduced = recurringCount * 5 > remainingBudget;
		int perDay = Math.max(1, remainingBudget / duration);
		String recurrence = !reduced && preferences != null
				&& preferences.desiredPace() == SupportPlanPersonalizationService.DesiredPace.ACTIVE ? "DAILY" : "WEEKLY";
		String daypart = preferences == null || preferences.preferredDaypart() == null ? null : preferences.preferredDaypart().name();
		int recurringIndex = 0;
		for (var action : values) {
			boolean checkIn = "EMOTION_CHECK_IN".equals(action.actionType());
			boolean review = "REASSESSMENT_SCREENING".equals(action.actionType());
			String cadence = review ? "ONCE" : checkIn ? "DAILY" : recurrence;
			Short days = "WEEKLY".equals(cadence) ? defaultDaysMask(start, preferences, recurringIndex, reduced, perDay) : null;
			int minutes = checkIn || review ? 5 : duration;
			int position = reduced ? recurringIndex % perDay : recurringIndex;
			LocalTime time = defaultTime(preferences).plusMinutes(checkIn ? 0 : (emotion ? 5 : 0) + (long) position * duration);
			LocalDate due = review ? start.plusDays(SupportPlanCycle.LENGTH_DAYS - 1) : start;
			result.add(SupportPlanActivityScheduleEntity.revisionForAction(UUID.randomUUID(), plan, action, 1,
					SCHEDULE_POLICY_VERSION_V2, cadence, days, daypart, minutes, time, timezone, due,
					review ? due : null, false, "DRAFT", now));
			if (!checkIn && !review) recurringIndex++;
		}
		return List.copyOf(result);
	}

	@Transactional
	void syncDraft(SupportPlanEntity plan, Instant now) {
		if (!"DRAFT".equals(plan.status())) return;
		Map<String, SupportPlanSlotEntity> selected = new HashMap<>();
		slots.findBySupportPlanIdOrderByOrdinal(plan.id()).stream()
				.filter(slot -> slot.selectedResource() != null)
				.forEach(slot -> selected.put(slot.slotKey(), slot));
		for (var schedule : schedules.findBySupportPlanIdForUpdate(plan.id())) {
			if (schedule.sourceActionId() != null || !"DRAFT".equals(schedule.status())) continue;
			var slot = selected.remove(schedule.sourceSlotKey());
			if (slot == null) {
				schedule.end(schedule.effectiveFrom(), now);
			}
			else {
				schedule.syncDraftSlot(plan.version(), slot, now);
			}
		}
		schedules.flush();
		prepareDraft(plan, now);
	}

	private void assertCurrentPersonalization(SupportPlanEntity plan) {
		var current = personalizations.currentSnapshot(plan.userId()).orElse(null);
		boolean changed = plan.personalizationId() == null
				? current != null && current.provided()
				: current == null || !Objects.equals(plan.personalizationId(), current.personalizationId())
						|| !Objects.equals(plan.personalizationRevision(), current.revision());
		if (changed) {
			throw new ApiException(HttpStatus.CONFLICT, "SUPPORT_PLAN_PERSONALIZATION_REVIEW_REQUIRED",
					"SupportPlan preferences changed after this draft was created; discard and regenerate the draft before activation");
		}
	}

	private SupportPlanPersonalizationService.PersonalizationSnapshot personalization(SupportPlanEntity plan) {
		return plan.personalizationId() == null ? null
				: personalizations.snapshot(plan.personalizationId(), plan.userId(), plan.personalizationRevision())
						.orElseThrow(() -> new ApiException(HttpStatus.CONFLICT,
								"SUPPORT_PLAN_PERSONALIZATION_INVALID",
								"SupportPlan personalization provenance is unavailable"));
	}

	private int defaultDuration(int dailyBudget, int activityCount) {
		if (activityCount == 0) return 5;
		return Math.max(5, dailyBudget / activityCount / 5 * 5);
	}

	private Short defaultDaysMask(LocalDate start,
			SupportPlanPersonalizationService.PersonalizationSnapshot personalization,
			int activityIndex, boolean reducedCadence, int activitiesPerDay) {
		int dayOffset = reducedCadence ? activityIndex / activitiesPerDay : 0;
		int first = start.plusDays(dayOffset).getDayOfWeek().getValue();
		int mask = 1 << (first - 1);
		if (!reducedCadence && personalization != null
				&& personalization.desiredPace() == SupportPlanPersonalizationService.DesiredPace.BALANCED) {
			int second = ((first + 2) % 7) + 1;
			mask |= 1 << (second - 1);
		}
		return (short) mask;
	}

	private LocalTime defaultTime(
			SupportPlanPersonalizationService.PersonalizationSnapshot personalization) {
		if (personalization == null || personalization.preferredDaypart() == null
				|| personalization.preferredDaypart() == SupportPlanPersonalizationService.PreferredDaypart.FLEXIBLE) {
			return LocalTime.of(18, 0);
		}
		int hour = switch (personalization.preferredDaypart()) {
			case MORNING -> 8;
			case AFTERNOON -> 14;
			case EVENING -> 19;
			case FLEXIBLE -> throw new IllegalStateException("Flexible daypart uses compatibility defaults");
		};
		return LocalTime.of(hour, 0);
	}

	@Transactional
	public OccurrenceListView list(UUID userId, LocalDate from, LocalDate through) {
		var plan = plans.findByUserIdAndStatusInForUpdate(userId, List.of("ACTIVE", "PAUSED")).orElseThrow(() ->
				new ApiException(HttpStatus.NOT_FOUND, "SUPPORT_PLAN_CURRENT_NOT_FOUND",
						"Current SupportPlan was not found"));
		if (plan.modelVersion() != 2) {
			throw new ApiException(HttpStatus.CONFLICT, "SUPPORT_PLAN_MODEL_VERSION_UNSUPPORTED",
					"This endpoint supports resource-slot SupportPlans only");
		}
		validateWindow(userId, from, through);
		Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
		if ("ACTIVE".equals(plan.status())) {
			if (schedules.findBySupportPlanIdOrderByOrdinal(plan.id()).isEmpty()) {
				activate(plan, now);
			}
			generate(plan, from, through, now);
		}
		var values = occurrences
				.findBySupportPlanIdAndUserIdAndLocalDateBetweenOrderByScheduledAtAscIdAsc(plan.id(), userId,
						from, through)
				.stream().map(value -> view(value, now)).toList();
		return new OccurrenceListView(plan.id(), plan.status(), currentSchedulePolicy(plan.id()), from, through,
				values, "SELF_REPORTED_WELLBEING_ACTIVITY_NOT_TREATMENT_ADHERENCE");
	}

	private String currentSchedulePolicy(UUID planId) {
		return schedules.findBySupportPlanIdOrderByOrdinal(planId).stream()
				.filter(value -> !"ENDED".equals(value.status()))
				.map(value -> value.schedulePolicyVersion() == null
						? SCHEDULE_POLICY_VERSION : value.schedulePolicyVersion())
				.findFirst().orElse(SCHEDULE_POLICY_VERSION);
	}

	@Transactional
	V3Window loadV3Window(UUID userId, LocalDate from, LocalDate through) {
		var plan = plans.findByUserIdAndStatusInForUpdate(userId, List.of("ACTIVE", "PAUSED")).orElseThrow(() ->
				new ApiException(HttpStatus.NOT_FOUND, "SUPPORT_PLAN_CURRENT_NOT_FOUND",
						"Current SupportPlan was not found"));
		validateWindow(userId, from, through);
		Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
		reconcileReviewDue(plan, now);
		if ("ACTIVE".equals(plan.status())) {
			if (plan.modelVersion() == 2 && schedules.findBySupportPlanIdOrderByOrdinal(plan.id()).isEmpty()) {
				activate(plan, now);
			}
			generate(plan, from, through, now);
		}
		var values = occurrences
				.findBySupportPlanIdAndUserIdAndLocalDateBetweenOrderByScheduledAtAscIdAsc(plan.id(), userId,
						from, through);
		return new V3Window(plan, values);
	}

	/**
	 * Trusted application boundary for an authoritative source-domain fact. The
	 * caller must have authenticated the source event and resolved its subject and
	 * source link; this method rechecks both against the locked Care action plus the
	 * native action type, fact shape, and one-fact/one-occurrence rule.
	 */
	@Transactional
	public ActionOccurrenceCompletion completeFromOwnerFact(UUID userId, UUID occurrenceId,
			AuthoritativeOwnerFact authoritativeFact, UUID correlationId) {
		var authorityLink = occurrences.findAuthorityLinkByIdAndUserId(occurrenceId, userId).orElseThrow(() ->
				new ApiException(HttpStatus.NOT_FOUND, "OCCURRENCE_NOT_FOUND",
						"SupportPlan occurrence was not found"));
		var plan = plans.findByIdAndUserIdForUpdate(authorityLink.getSupportPlanId(), userId).orElseThrow(() ->
				new ApiException(HttpStatus.NOT_FOUND, "SUPPORT_PLAN_NOT_FOUND", "SupportPlan was not found"));
		if (plan.modelVersion() != 3 || authorityLink.getSourceActionId() == null) {
			throw new ApiException(HttpStatus.CONFLICT, "SUPPORT_PLAN_MODEL_VERSION_UNSUPPORTED",
					"Authoritative completion facts apply to native action SupportPlans only");
		}
		var action = actions.findByIdAndUserIdForUpdate(authorityLink.getSourceActionId(), userId).orElseThrow(() ->
				new ApiException(HttpStatus.NOT_FOUND, "PLAN_ACTION_NOT_FOUND", "PlanAction was not found"));
		var occurrence = occurrences.findByIdAndUserIdForUpdate(occurrenceId, userId).orElseThrow(() ->
				new ApiException(HttpStatus.NOT_FOUND, "OCCURRENCE_NOT_FOUND",
						"SupportPlan occurrence was not found"));
		if (occurrence.sourceActionVersion() == null || occurrence.sourceActionType() == null) {
			throw new ApiException(HttpStatus.CONFLICT, "SUPPORT_PLAN_MODEL_VERSION_UNSUPPORTED",
					"Authoritative completion facts apply to native action SupportPlans only");
		}
		if (authoritativeFact == null || authoritativeFact.fact() == null) {
			throw invalidCompletionEvidence("Completion evidence is required");
		}
		validateFactAuthority(action, authoritativeFact);
		var fact = authoritativeFact.fact();
		var evidence = new EvidenceReference(fact.ownerDomain(), fact.kind(), fact.factId(),
				fact.factRevision(), fact.occurredAt(), fact.verifiedAt());
		try {
			actionPolicy.validateCompletionEvidence(occurrence.sourceActionType(), evidence);
		}
		catch (IllegalArgumentException exception) {
			throw invalidCompletionEvidence(exception.getMessage());
		}
		Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
		if (occurrence.evidenceEquals(evidence)) {
			return completion(occurrence);
		}
		if (!"SCHEDULED".equals(occurrence.state())) {
			throw new ApiException(HttpStatus.CONFLICT, "OCCURRENCE_NOT_OPEN",
					"Only a scheduled native action occurrence accepts completion evidence");
		}
		var existingOccurrenceId = occurrences.findOccurrenceIdByEvidence(userId, fact.ownerDomain(), fact.kind(),
				fact.factId(), fact.factRevision());
		if (existingOccurrenceId.isPresent() && !existingOccurrenceId.get().equals(occurrenceId)) {
			throw evidenceAlreadyUsed();
		}
		occurrence.completeWithEvidence(evidence, now);
		try {
			occurrence = occurrences.saveAndFlush(occurrence);
		}
		catch (DataIntegrityViolationException exception) {
			if (exception.getMostSpecificCause().getMessage() != null
					&& exception.getMostSpecificCause().getMessage()
							.contains("ux_support_plan_activity_occurrence_evidence_fact")) {
				throw evidenceAlreadyUsed();
			}
			throw exception;
		}
		appendActionOccurrenceEvent(occurrence, correlationId, now);
		return completion(occurrence);
	}

	/**
	 * Authoritative lifecycle boundary for ending one native PlanAction. Ending the
	 * action, its schedules, and its future open occurrences is one transaction so
	 * callers cannot leave a partially ended action behind.
	 */
	@Transactional
	public ActionEndResult endAction(UUID userId, UUID actionId) {
		var planId = actions.findSupportPlanIdByIdAndUserId(actionId, userId).orElseThrow(() ->
				new ApiException(HttpStatus.NOT_FOUND, "PLAN_ACTION_NOT_FOUND", "PlanAction was not found"));
		var plan = plans.findByIdAndUserIdForUpdate(planId, userId).orElseThrow(() ->
				new ApiException(HttpStatus.NOT_FOUND, "SUPPORT_PLAN_NOT_FOUND", "SupportPlan was not found"));
		var action = actions.findByIdAndUserIdForUpdate(actionId, userId).orElseThrow(() ->
				new ApiException(HttpStatus.NOT_FOUND, "PLAN_ACTION_NOT_FOUND", "PlanAction was not found"));
		if ("DRAFT".equals(action.status())) {
			throw new ApiException(HttpStatus.CONFLICT, "PLAN_ACTION_NOT_ACTIVE",
					"A draft PlanAction cannot be ended");
		}
		if (!List.of("ACTIVE", "PAUSED").contains(plan.status())) {
			throw new ApiException(HttpStatus.CONFLICT, "SUPPORT_PLAN_NOT_MUTABLE",
					"A terminal SupportPlan does not accept action lifecycle changes");
		}
		if (!List.of("ACTIVE", "ENDED").contains(action.status())) {
			throw new ApiException(HttpStatus.CONFLICT, "PLAN_ACTION_STATE_INVALID",
					"PlanAction state does not support ending");
		}

		Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
		boolean actionChanged = false;
		if ("ACTIVE".equals(action.status())) {
			action.end(now);
			actionChanged = true;
		}
		int endedSchedules = 0;
		for (var schedule : schedules.findBySourceActionIdAndUserIdForUpdate(actionId, userId)) {
			if (!"ENDED".equals(schedule.status())) {
				LocalDate last = now.atZone(zone(schedule.timezone())).toLocalDate().minusDays(1);
				schedule.end(last, now);
				endedSchedules++;
			}
		}
		if (actionChanged || endedSchedules > 0) {
			plan.actionChanged(now);
			plans.saveAndFlush(plan);
		}
		int cancelledOccurrences = occurrences.cancelFutureForEndedAction(actionId, userId, now);
		return new ActionEndResult(action.id(), action.version(), action.status(), action.endedAt(),
				endedSchedules, cancelledOccurrences);
	}

	@Transactional(readOnly = true)
	public OccurrenceView detail(UUID userId, UUID occurrenceId) {
		return view(required(userId, occurrenceId), clock.instant());
	}

	@Transactional
	public OccurrenceView changeState(UUID userId, UUID occurrenceId, long expectedVersion, String desiredState,
			UUID correlationId) {
		if (!List.of("COMPLETED", "SKIPPED").contains(desiredState)) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "OCCURRENCE_STATE_INVALID",
					"Occurrence state must be COMPLETED or SKIPPED");
		}
		var occurrence = requiredForEngagement(userId, occurrenceId);
		if (desiredState.equals(occurrence.state())) {
			return view(occurrence, clock.instant());
		}
		version(occurrence, expectedVersion);
		if (!"SCHEDULED".equals(occurrence.state())) {
			throw new ApiException(HttpStatus.CONFLICT, "OCCURRENCE_NOT_OPEN",
					"Only a scheduled or missed occurrence can be completed or skipped");
		}
		Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
		occurrence.replaceEngagement(desiredState, occurrence.hidden(), null, null, null, false, now);
		occurrence = occurrences.saveAndFlush(occurrence);
		appendEngagementEvent(occurrence, "REPLACED", correlationId, now);
		return view(occurrence, now);
	}

	@Transactional
	public OccurrenceView replaceEngagement(UUID userId, UUID occurrenceId, long expectedVersion,
			String desiredState, boolean hidden, String helpfulness, String barrierCode, String reflection,
			boolean summaryReuseApproved, UUID correlationId) {
		String normalizedReflection = reflection == null ? null : reflection.strip();
		validateEngagement(desiredState, helpfulness, barrierCode, normalizedReflection, summaryReuseApproved);
		var occurrence = requiredForEngagement(userId, occurrenceId);
		if (occurrence.engagementEquals(desiredState, hidden, helpfulness, barrierCode,
				normalizedReflection, summaryReuseApproved)) {
			return view(occurrence, clock.instant());
		}
		version(occurrence, expectedVersion);
		Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
		occurrence.replaceEngagement(desiredState, hidden, helpfulness, barrierCode,
				normalizedReflection, summaryReuseApproved, now);
		occurrence = occurrences.saveAndFlush(occurrence);
		appendEngagementEvent(occurrence, "REPLACED", correlationId, now);
		return view(occurrence, now);
	}

	@Transactional
	public OccurrenceView deleteEngagement(UUID userId, UUID occurrenceId, long expectedVersion,
			UUID correlationId) {
		var occurrence = requiredForEngagement(userId, occurrenceId);
		if (occurrence.engagementEquals("SCHEDULED", false, null, null, null, false)) {
			return view(occurrence, clock.instant());
		}
		version(occurrence, expectedVersion);
		Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
		occurrence.deleteEngagement(now);
		occurrence = occurrences.saveAndFlush(occurrence);
		appendEngagementEvent(occurrence, "DELETED", correlationId, now);
		return view(occurrence, now);
	}

	@Transactional
	void pause(UUID planId, Instant now) {
		for (var schedule : schedules.findBySupportPlanIdForUpdate(planId)) {
			schedule.pause(now);
		}
		occurrences.cancelFuture(planId, "PLAN_PAUSED", now);
	}

	@Transactional
	void resume(SupportPlanEntity plan, Instant now) {
		var values = schedules.findBySupportPlanIdForUpdate(plan.id());
		if (values.isEmpty()) {
			activate(plan, now);
			return;
		}
		for (var schedule : values) {
			schedule.resume(now);
		}
		if (SupportPlanCycle.applies(plan)) rescheduleCycleReview(plan, now, false);
		occurrences.restoreFuturePaused(plan.id(), now);
		reconcileReviewDue(plan, now);
		generateRollingHorizon(plan.id(), now);
	}

	@Transactional
	void continueCycle(SupportPlanEntity plan, Instant now) {
		var cycle = SupportPlanCycle.view(plan, now);
		occurrences.restoreForNewCycle(plan.id(), cycle.startedOn(), cycle.reviewDueOn(), now);
		rescheduleCycleReview(plan, now, true);
		generateRollingHorizon(plan.id(), now);
	}

	@Transactional
	void fulfillDueCycleReview(SupportPlanEntity plan, Instant now) {
		var cycle = SupportPlanCycle.view(plan, now);
		if (cycle == null || !"REVIEW_DUE".equals(cycle.state())) return;
		schedules.findBySupportPlanIdAndSourceActionIdOrderByScheduleVersionDesc(plan.id(), cycleReviewAction(plan).id())
				.stream().filter(value -> !"ENDED".equals(value.status())).findFirst()
				.ifPresent(schedule -> occurrences.fulfillOpenCycleReview(schedule.id(),
						plan.id() + ":" + cycle.cycleNumber(), now));
	}

	private PlanActionEntity cycleReviewAction(SupportPlanEntity plan) {
		return actions.findBySupportPlanIdAndUserIdOrderByPlanFocusIdAscOrdinalAsc(plan.id(), plan.userId()).stream()
				.filter(value -> "REASSESSMENT_SCREENING".equals(value.actionType()) && "ACTIVE".equals(value.status()))
				.findFirst().orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "SUPPORT_PLAN_POLICY_STALE",
						"The proposal reassessment action is unavailable"));
	}

	private void rescheduleCycleReview(SupportPlanEntity plan, Instant now, boolean continuation) {
		var action = cycleReviewAction(plan);
		var history = schedules.findBySupportPlanIdAndSourceActionIdOrderByScheduleVersionDesc(plan.id(), action.id());
		var previous = history.stream().filter(value -> !"ENDED".equals(value.status())).findFirst().orElse(null);
		LocalDate due = SupportPlanCycle.view(plan, now).reviewDueOn();
		if (!continuation && previous != null && due.equals(previous.effectiveFrom())) return;
		if (previous != null) {
			previous.end(previous.effectiveFrom().minusDays(1), now);
			schedules.flush();
			if (continuation) {
				occurrences.fulfillOpenCycleReview(previous.id(), plan.id() + ":" + (plan.cycleNumber() - 1), now);
			} else {
				occurrences.cancelOpenCycleReview(previous.id(), now);
			}
		}
		int version = history.stream().mapToInt(SupportPlanActivityScheduleEntity::scheduleVersion).max().orElse(0) + 1;
		// Keep the user's own MB-640 choices for the review reminder; only the date moves.
		var schedule = schedules.saveAndFlush(SupportPlanActivityScheduleEntity.revisionForAction(UUID.randomUUID(), plan,
				action, version, SCHEDULE_POLICY_VERSION_V2, "ONCE", null,
				previous == null ? null : previous.preferredDaypart(), 5,
				previous == null ? LocalTime.of(18, 0) : previous.localTime(), plan.cycleTimezone(), due, due,
				previous != null && previous.reminderEnabled(), "ACTIVE", now));
		generateOne(schedule, due, due, null, null, now);
	}

	@Transactional
	void end(UUID planId, String reason, Instant now) {
		var values = schedules.findBySupportPlanIdForUpdate(planId);
		for (var schedule : values) {
			LocalDate last = now.atZone(zone(schedule.timezone())).toLocalDate().minusDays(1);
			schedule.end(last, now);
		}
		occurrences.cancelFutureForTerminal(planId, reason, now);
	}

	@Transactional
	void discardDraft(UUID planId, Instant now) {
		for (var schedule : schedules.findBySupportPlanIdForUpdate(planId)) {
			if ("DRAFT".equals(schedule.status())) {
				schedule.end(schedule.effectiveFrom(), now);
			}
		}
	}

	@Transactional
	void scheduleChanged(UUID scheduleId, Instant cutover, Instant now) {
		occurrences.cancelFutureForScheduleChange(scheduleId, cutover, now);
	}

	@Transactional
	void generateRollingHorizon(UUID planId, Instant now) {
		var plan = plans.findById(planId).orElseThrow();
		reconcileReviewDue(plan, now);
		var cycle = SupportPlanCycle.view(plan, now);
		for (var schedule : schedules.findBySupportPlanIdForUpdate(planId)) {
			LocalDate start = now.atZone(zone(schedule.timezone())).toLocalDate();
			if (!generatesOccurrences(schedule, start)) continue;
			generateOne(schedule, start, start.plusDays(INITIAL_HORIZON_DAYS - 1),
					cycle == null ? null : cycle.startedOn(), cycle == null ? null : cycle.reviewDueOn(), now);
		}
	}

	private void reconcileReviewDue(SupportPlanEntity plan, Instant now) {
		var cycle = SupportPlanCycle.view(plan, now);
		if (cycle != null && cycle.reviewDueOn() != null
				&& !SupportPlanCycle.localDate(now, cycle.timezone()).isBefore(cycle.reviewDueOn())) {
			occurrences.cancelForReviewDue(plan.id(), cycle.reviewDueOn(), now);
		}
	}

	@Transactional
	void synchronizeReviewDue(UUID userId, UUID planId) {
		var plan = plans.findByIdAndUserIdForUpdate(planId, userId).orElseThrow(() ->
				new ApiException(HttpStatus.NOT_FOUND, "SUPPORT_PLAN_NOT_FOUND", "SupportPlan was not found"));
		reconcileReviewDue(plan, clock.instant().truncatedTo(ChronoUnit.MICROS));
	}

	private void validateWindow(UUID userId, LocalDate from, LocalDate through) {
		if (from == null || through == null || through.isBefore(from)
				|| ChronoUnit.DAYS.between(from, through) >= MAX_QUERY_DAYS) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "OCCURRENCE_WINDOW_INVALID",
					"Occurrence window must be an inclusive range of at most 31 local days");
		}
		String timezone = profiles.findTimezoneByAccountId(userId).orElseThrow(() -> new ApiException(
				HttpStatus.NOT_FOUND, "PROFILE_NOT_FOUND", "Care profile was not found"));
		LocalDate today = clock.instant().atZone(zone(timezone)).toLocalDate();
		if (from.isBefore(today.minusDays(31)) || through.isAfter(today.plusDays(30))) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "OCCURRENCE_WINDOW_INVALID",
					"Occurrence window is outside the supported today and upcoming range");
		}
	}

	private void generate(SupportPlanEntity plan, LocalDate from, LocalDate through, Instant now) {
		var cycle = SupportPlanCycle.view(plan, now);
		for (var schedule : schedules.findBySupportPlanIdForUpdate(plan.id())) {
			if (!generatesOccurrences(schedule, from)) {
				continue;
			}
			generateOne(schedule, from, through, cycle == null ? null : cycle.startedOn(),
					cycle == null ? null : cycle.reviewDueOn(), now);
		}
	}

	private boolean generatesOccurrences(SupportPlanActivityScheduleEntity schedule, LocalDate from) {
		LocalDate generationEnd = generationEnd(schedule);
		return "ACTIVE".equals(schedule.status())
				|| "ENDED".equals(schedule.status()) && schedule.activatedAt() != null
						&& generationEnd != null && !generationEnd.isBefore(from);
	}

	private void generateOne(SupportPlanActivityScheduleEntity schedule,
			LocalDate from, LocalDate through, LocalDate cycleStartedOn, LocalDate reviewDueOn, Instant now) {
		LocalDate start = from.isBefore(schedule.effectiveFrom()) ? schedule.effectiveFrom() : from;
		if (cycleStartedOn != null && !"REASSESSMENT_SCREENING".equals(schedule.sourceActionType())
				&& start.isBefore(cycleStartedOn)) start = cycleStartedOn;
		LocalDate generationEnd = generationEnd(schedule);
		LocalDate end = generationEnd == null || through.isBefore(generationEnd) ? through : generationEnd;
		if (reviewDueOn != null && !"REASSESSMENT_SCREENING".equals(schedule.sourceActionType())
				&& !end.isBefore(reviewDueOn)) end = reviewDueOn.minusDays(1);
		for (LocalDate date = start; !date.isAfter(end); date = date.plusDays(1)) {
			if (!occurs(schedule, date)) continue;
			String key = schedule.id() + ":" + schedule.scheduleVersion() + ":" + date;
			UUID occurrenceId = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
			Instant scheduledAt = resolve(date, schedule.localTime(), schedule.timezone());
			if (schedule.sourceActionId() == null) {
				occurrences.insertIfAbsent(occurrenceId, schedule.id(), schedule.supportPlanId(),
						schedule.userId(), schedule.scheduleVersion(), date, schedule.localTime(),
						schedule.timezone(), scheduledAt, schedule.sourcePlanVersion(), schedule.sourceSlotKey(),
						schedule.sourceResourceId(), schedule.sourceContentVersion(), schedule.sourceTitle(), now);
			}
			else {
				occurrences.insertNativeIfAbsent(occurrenceId, schedule.id(), schedule.supportPlanId(),
						schedule.userId(), schedule.scheduleVersion(), date, schedule.localTime(),
						schedule.timezone(), scheduledAt, schedule.sourcePlanVersion(), schedule.sourceActionId(),
						schedule.sourceActionVersion(), schedule.sourceActionType(), schedule.sourceTitle(), now);
			}
		}
	}

	private LocalDate generationEnd(SupportPlanActivityScheduleEntity schedule) {
		return "ENDED".equals(schedule.status()) && schedule.occurrenceGenerationUntil() != null
				? schedule.occurrenceGenerationUntil() : schedule.effectiveUntil();
	}

	private boolean occurs(SupportPlanActivityScheduleEntity schedule, LocalDate date) {
		if ("WEEKLY".equals(schedule.recurrenceType()) && schedule.recurrenceDaysMask() != null) {
			int bit = 1 << (date.getDayOfWeek().getValue() - 1);
			return (schedule.recurrenceDaysMask() & bit) != 0;
		}
		return occurs(schedule.recurrenceType(), schedule.recurrenceDayOfWeek(), schedule.effectiveFrom(), date);
	}

	boolean occurs(String recurrenceType, Short recurrenceDayOfWeek, LocalDate effectiveFrom, LocalDate date) {
		return switch (recurrenceType) {
			case "ONCE" -> date.equals(effectiveFrom);
			case "DAILY" -> true;
			case "WEEKLY" -> recurrenceDayOfWeek != null
					&& date.getDayOfWeek().getValue() == recurrenceDayOfWeek;
			default -> throw new IllegalStateException("Unsupported stored recurrence type");
		};
	}

	Instant resolve(LocalDate date, LocalTime time, String timezone) {
		ZoneId zone = zone(timezone);
		LocalDateTime local = LocalDateTime.of(date, time);
		List<ZoneOffset> offsets = zone.getRules().getValidOffsets(local);
		if (offsets.size() == 1) {
			return ZonedDateTime.ofLocal(local, zone, offsets.get(0)).toInstant();
		}
		if (offsets.size() == 2) {
			return ZonedDateTime.ofLocal(local, zone, offsets.get(0)).toInstant();
		}
		return zone.getRules().getTransition(local).getDateTimeAfter().atZone(zone).toInstant();
	}

	private ZoneId zone(String timezone) {
		try {
			return ZoneId.of(timezone);
		}
		catch (Exception exception) {
			throw new ApiException(HttpStatus.CONFLICT, "PROFILE_TIMEZONE_INVALID",
					"The stored profile timezone is not a valid IANA timezone");
		}
	}

	private SupportPlanActivityOccurrenceEntity required(UUID userId, UUID occurrenceId) {
		var occurrence = occurrences.findByIdAndUserId(occurrenceId, userId).orElseThrow(() -> new ApiException(
				HttpStatus.NOT_FOUND, "OCCURRENCE_NOT_FOUND", "SupportPlan occurrence was not found"));
		return requireLegacyOccurrence(occurrence);
	}

	private SupportPlanActivityOccurrenceEntity requiredForEngagement(UUID userId, UUID occurrenceId) {
		var planId = occurrences.findSupportPlanIdByIdAndUserId(occurrenceId, userId).orElseThrow(() ->
				new ApiException(HttpStatus.NOT_FOUND, "OCCURRENCE_NOT_FOUND",
						"SupportPlan occurrence was not found"));
		var plan = plans.findByIdAndUserIdForUpdate(planId, userId).orElseThrow(() ->
				new ApiException(HttpStatus.NOT_FOUND, "SUPPORT_PLAN_NOT_FOUND", "SupportPlan was not found"));
		if (!"ACTIVE".equals(plan.status())) {
			throw new ApiException(HttpStatus.CONFLICT, "SUPPORT_PLAN_NOT_ACTIVE",
					"Only an active current SupportPlan accepts engagement updates");
		}
		var occurrence = occurrences.findByIdAndUserIdForUpdate(occurrenceId, userId).orElseThrow(() ->
				new ApiException(HttpStatus.NOT_FOUND, "OCCURRENCE_NOT_FOUND",
						"SupportPlan occurrence was not found"));
		if ("CANCELLED".equals(occurrence.state())) {
			throw new ApiException(HttpStatus.CONFLICT, "OCCURRENCE_NOT_OPEN",
					"A cancelled occurrence does not accept engagement updates");
		}
		return requireLegacyOccurrence(occurrence);
	}

	private SupportPlanActivityOccurrenceEntity requireLegacyOccurrence(
			SupportPlanActivityOccurrenceEntity occurrence) {
		if (occurrence.sourceActionId() != null) {
			throw new ApiException(HttpStatus.CONFLICT, "SUPPORT_PLAN_MODEL_VERSION_UNSUPPORTED",
					"This endpoint supports resource-slot SupportPlan occurrences only");
		}
		return occurrence;
	}

	static void validateEngagement(String state, String helpfulness, String barrierCode, String reflection,
			boolean summaryReuseApproved) {
		if (!List.of("SCHEDULED", "COMPLETED", "SKIPPED").contains(state)) {
			throw invalidEngagement("Engagement state must be SCHEDULED, COMPLETED, or SKIPPED");
		}
		if (helpfulness != null && !List.of("NOT_HELPFUL", "A_LITTLE_HELPFUL", "HELPFUL", "VERY_HELPFUL")
				.contains(helpfulness)) {
			throw invalidEngagement("Helpfulness value is not supported");
		}
		if (barrierCode != null && !List.of("LOW_ENERGY", "NOT_ENOUGH_TIME", "DIFFICULT_TO_START",
				"NOT_A_GOOD_FIT", "OTHER").contains(barrierCode)) {
			throw invalidEngagement("Barrier code is not supported");
		}
		if (reflection != null && (reflection.isBlank() || reflection.length() > 500)) {
			throw invalidEngagement("Reflection must contain one through 500 characters");
		}
		if (("SCHEDULED".equals(state) && (helpfulness != null || barrierCode != null || reflection != null
				|| summaryReuseApproved)) || ("COMPLETED".equals(state) && barrierCode != null)
				|| ("SKIPPED".equals(state) && helpfulness != null)) {
			throw invalidEngagement("Engagement details do not match the selected state");
		}
	}

	private void version(SupportPlanActivityOccurrenceEntity occurrence, long expectedVersion) {
		if (occurrence.version() != expectedVersion) {
			throw new ApiException(HttpStatus.PRECONDITION_FAILED, "OCCURRENCE_VERSION_MISMATCH",
					"Occurrence version does not match If-Match");
		}
	}

	private static ApiException invalidEngagement(String message) {
		return new ApiException(HttpStatus.BAD_REQUEST, "OCCURRENCE_ENGAGEMENT_INVALID", message);
	}

	private ApiException invalidCompletionEvidence(String message) {
		return new ApiException(HttpStatus.BAD_REQUEST, "COMPLETION_EVIDENCE_INVALID", message);
	}

	private void validateFactAuthority(PlanActionEntity action, AuthoritativeOwnerFact authoritativeFact) {
		if (!action.userId().equals(authoritativeFact.subjectUserId())) {
			throw invalidCompletionEvidence("Completion evidence subject does not own the PlanAction");
		}
		var linkedSource = authoritativeFact.linkedSource();
		boolean matches = action.sourceId() == null
				? linkedSource == null
				: linkedSource != null
						&& Objects.equals(action.sourceOwner(), linkedSource.ownerDomain())
						&& Objects.equals(action.sourceKind(), linkedSource.kind())
						&& Objects.equals(action.sourceId(), linkedSource.sourceId())
						&& Objects.equals(action.sourceRevision(), linkedSource.sourceRevision());
		if (!matches) {
			throw invalidCompletionEvidence("Completion evidence is not linked to the PlanAction source");
		}
	}

	private ApiException evidenceAlreadyUsed() {
		return new ApiException(HttpStatus.CONFLICT, "COMPLETION_EVIDENCE_ALREADY_USED",
				"The authoritative fact already completes another action occurrence");
	}

	private void appendEngagementEvent(SupportPlanActivityOccurrenceEntity occurrence, String changeType,
			UUID correlationId, Instant now) {
		try {
			var payload = new EngagementEventPayload(occurrence.id(), occurrence.supportPlanId(),
					occurrence.userId(), changeType, occurrence.state(), occurrence.hidden(), occurrence.helpfulness(),
					occurrence.barrierCode(), occurrence.summaryReuseApproved(), occurrence.sourcePlanVersion(),
					occurrence.sourceSlotKey(), occurrence.sourceResourceId(),
					Long.toString(occurrence.sourceContentVersion()), occurrence.engagementUpdatedAt(),
					"SELF_REPORTED_WELLBEING_ACTIVITY_NOT_TREATMENT_ADHERENCE");
			occurrences.insertEngagementOutbox(UUID.randomUUID(), occurrence.id(), occurrence.version(),
					correlationId == null ? UUID.randomUUID() : correlationId,
					objectMapper.writeValueAsString(payload), now);
		}
		catch (JsonProcessingException exception) {
			throw new IllegalStateException("SupportPlan engagement event could not be serialized", exception);
		}
	}

	private void appendActionOccurrenceEvent(SupportPlanActivityOccurrenceEntity occurrence,
			UUID correlationId, Instant now) {
		try {
			var fact = new OwnerFact(occurrence.evidenceOwner(), occurrence.evidenceKind(),
					occurrence.evidenceId(), occurrence.evidenceRevision(), occurrence.evidenceOccurredAt(),
					occurrence.evidenceVerifiedAt());
			var orchestration = new ActionOrchestrationEvent(occurrence.state(), occurrence.state(),
					occurrence.stateReason(), occurrence.completedAt(),
					"SELF_REPORTED_WELLBEING_ACTIVITY_NOT_TREATMENT_ADHERENCE");
			var payload = new ActionOccurrenceEventPayload(occurrence.supportPlanId(), occurrence.userId(),
					occurrence.sourcePlanVersion(), occurrence.sourceActionId().toString(),
					occurrence.sourceActionType(), occurrence.sourceActionVersion(),
					occurrence.activityScheduleId(), occurrence.scheduleVersion(), occurrence.id(), "NATIVE_V3",
					"EVIDENCE_ATTACHED", orchestration, fact);
			occurrences.insertActionOccurrenceOutbox(UUID.randomUUID(), occurrence.id(), occurrence.version(),
					correlationId == null ? UUID.randomUUID() : correlationId,
					objectMapper.writeValueAsString(payload), now);
		}
		catch (JsonProcessingException exception) {
			throw new IllegalStateException("PlanAction occurrence event could not be serialized", exception);
		}
	}

	private ActionOccurrenceCompletion completion(SupportPlanActivityOccurrenceEntity occurrence) {
		return new ActionOccurrenceCompletion(occurrence.id(), occurrence.version(), occurrence.state(),
				occurrence.completedAt(), new OwnerFact(occurrence.evidenceOwner(), occurrence.evidenceKind(),
						occurrence.evidenceId(), occurrence.evidenceRevision(), occurrence.evidenceOccurredAt(),
						occurrence.evidenceVerifiedAt()));
	}

	private OccurrenceView view(SupportPlanActivityOccurrenceEntity occurrence, Instant now) {
		String displayState = "SCHEDULED".equals(occurrence.state()) && occurrence.scheduledAt().isBefore(now)
				? "MISSED" : occurrence.state();
		return new OccurrenceView(occurrence.id(), occurrence.supportPlanId(), occurrence.activityScheduleId(),
				occurrence.scheduleVersion(), occurrence.localDate(), occurrence.localTime(), occurrence.timezone(),
				occurrence.scheduledAt(), occurrence.state(), displayState, occurrence.stateReason(),
				occurrence.version(), new OccurrenceSourceView("RESOURCE", occurrence.sourcePlanVersion(),
						occurrence.sourceSlotKey(), occurrence.sourceResourceId(),
						Long.toString(occurrence.sourceContentVersion()), occurrence.sourceTitle()),
				occurrence.updatedAt(), occurrence.completedAt(), occurrence.skippedAt(), occurrence.cancelledAt(),
				occurrence.hidden(), occurrence.helpfulness(), occurrence.barrierCode(), occurrence.reflection(),
				occurrence.summaryReuseApproved(), occurrence.engagementUpdatedAt(),
				"SELF_REPORTED_WELLBEING_ACTIVITY_NOT_TREATMENT_ADHERENCE");
	}

	public record OccurrenceListView(UUID supportPlanId, String supportPlanStatus, String schedulePolicyVersion,
			LocalDate from, LocalDate through, List<OccurrenceView> occurrences, String interpretationCode) { }
	record V3Window(SupportPlanEntity plan, List<SupportPlanActivityOccurrenceEntity> occurrences) { }
	public record OccurrenceSourceView(String type, long supportPlanVersion, String slotId, UUID resourceId,
			String contentVersion, String title) { }
	public record OccurrenceView(UUID occurrenceId, UUID supportPlanId, UUID scheduleId, int scheduleVersion,
			LocalDate localDate, LocalTime localTime, String timezone, Instant scheduledAt, String state,
			String displayState, String stateReason, long version, OccurrenceSourceView source, Instant updatedAt,
			Instant completedAt, Instant skippedAt, Instant cancelledAt, boolean hidden, String helpfulness,
			String barrierCode, String reflection, boolean summaryReuseApproved, Instant engagementUpdatedAt,
			String interpretationCode) { }
	private record EngagementEventPayload(UUID occurrenceId, UUID supportPlanId, UUID userId, String changeType,
			String state, boolean hidden, String helpfulness, String barrierCode, boolean summaryReuseApproved,
			long sourcePlanVersion, String sourceSlotId, UUID sourceResourceId, String sourceContentVersion,
			Instant engagementUpdatedAt, String interpretationCode) { }
	public record OwnerFact(String ownerDomain, String kind, String factId, String factRevision,
			Instant occurredAt, Instant verifiedAt) { }
	public record LinkedActionSource(String ownerDomain, String kind, String sourceId,
			String sourceRevision) { }
	public record AuthoritativeOwnerFact(UUID subjectUserId, LinkedActionSource linkedSource,
			OwnerFact fact) { }
	public record ActionOccurrenceCompletion(UUID occurrenceId, long version, String state,
			Instant completedAt, OwnerFact ownerFact) { }
	public record ActionEndResult(UUID actionId, long actionVersion, String status, Instant endedAt,
			int endedScheduleCount, int cancelledOccurrenceCount) { }
	private record ActionOrchestrationEvent(String state, String displayState, String stateReason,
			Instant outcomeRecordedAt, String interpretationCode) { }
	private record ActionOccurrenceEventPayload(UUID supportPlanId, UUID userId, long planVersion,
			String actionId, String actionType, long actionVersion, UUID scheduleId, int scheduleVersion,
			UUID occurrenceId, String representationMode, String changeType,
			ActionOrchestrationEvent orchestration, OwnerFact ownerFact) { }
}
