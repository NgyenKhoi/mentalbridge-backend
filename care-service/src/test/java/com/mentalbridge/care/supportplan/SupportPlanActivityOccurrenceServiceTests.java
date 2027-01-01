package com.mentalbridge.care.supportplan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.mentalbridge.care.shared.ApiException;

class SupportPlanActivityOccurrenceServiceTests {

	private final SupportPlanActivityOccurrenceService service = new SupportPlanActivityOccurrenceService(
			null, null, null, null, null, null, null, Clock.systemUTC(),
			new com.fasterxml.jackson.databind.ObjectMapper());

	@Test
	void shiftsAClockGapToTheFirstValidLocalInstant() {
		assertThat(service.resolve(LocalDate.parse("2026-03-08"), LocalTime.parse("02:30"),
				"America/New_York")).isEqualTo(Instant.parse("2026-03-08T07:00:00Z"));
	}

	@Test
	void selectsTheEarlierOffsetDuringAClockOverlap() {
		assertThat(service.resolve(LocalDate.parse("2026-11-01"), LocalTime.parse("01:30"),
				"America/New_York")).isEqualTo(Instant.parse("2026-11-01T05:30:00Z"));
	}

	@Test
	void generatesAOneTimeActionOnlyOnItsEffectiveDate() {
		var effectiveFrom = LocalDate.parse("2026-10-11");

		assertThat(service.occurs("ONCE", null, effectiveFrom, effectiveFrom)).isTrue();
		assertThat(service.occurs("ONCE", null, effectiveFrom, effectiveFrom.plusDays(1))).isFalse();
	}

	@ParameterizedTest
	@CsvSource({"2,ACTIVE", "3,PAUSED"})
	void readsCurrentOwnerOutcomesWithoutModelGuardOrGeneration(int modelVersion, String status) {
		UUID user = UUID.randomUUID();
		UUID planId = UUID.randomUUID();
		Instant from = Instant.parse("2026-08-01T00:00:00Z");
		Instant to = Instant.parse("2026-11-01T00:00:00Z");
		var plans = mock(SupportPlanRepository.class);
		var occurrences = mock(SupportPlanActivityOccurrenceRepository.class);
		var plan = mock(SupportPlanEntity.class);
		var outcome = mock(SupportPlanActivityOccurrenceRepository.OutcomeTimestamp.class);
		when(plan.id()).thenReturn(planId);
		when(plan.modelVersion()).thenReturn(modelVersion);
		when(plans.findByUserIdAndStatusIn(user, List.of("ACTIVE", "PAUSED"))).thenReturn(Optional.of(plan));
		when(outcome.getState()).thenReturn("SKIPPED");
		when(outcome.getSkippedAt()).thenReturn(Instant.parse("2026-10-01T01:00:00Z"));
		when(occurrences.findOutcomes(planId, user, from, to)).thenReturn(List.of(outcome));
		var reader = new SupportPlanActivityOccurrenceService(plans, null, null, null, occurrences,
				null, null, Clock.systemUTC(), new com.fasterxml.jackson.databind.ObjectMapper());

		assertThat(reader.outcomes(user, from, to)).containsExactly(
				new SupportPlanActivityOccurrenceService.Outcome("SKIPPED", Instant.parse("2026-10-01T01:00:00Z")));
		verify(occurrences).findOutcomes(planId, user, from, to);
		verifyNoMoreInteractions(occurrences);
	}

	@Test
	void missingCurrentPlanDoesNotReadAnyOccurrence() {
		var plans = mock(SupportPlanRepository.class);
		var occurrences = mock(SupportPlanActivityOccurrenceRepository.class);
		UUID user = UUID.randomUUID();
		var reader = new SupportPlanActivityOccurrenceService(plans, null, null, null, occurrences,
				null, null, Clock.systemUTC(), new com.fasterxml.jackson.databind.ObjectMapper());

		assertThatThrownBy(() -> reader.outcomes(user, Instant.EPOCH, Instant.EPOCH.plusSeconds(1)))
				.isInstanceOf(ApiException.class);
		verifyNoMoreInteractions(occurrences);
	}

	@Test
	void editingFeedbackKeepsTheOriginalCompletionAndSkipTime() {
		Instant monday = Instant.parse("2026-10-12T08:00:00Z");
		Instant tuesday = monday.plusSeconds(86_400);
		var completed = new SupportPlanActivityOccurrenceEntity();
		var skipped = new SupportPlanActivityOccurrenceEntity();
		org.springframework.test.util.ReflectionTestUtils.setField(completed, "state", "SCHEDULED");
		org.springframework.test.util.ReflectionTestUtils.setField(skipped, "state", "SCHEDULED");

		completed.replaceEngagement("COMPLETED", false, null, null, null, false, monday);
		completed.replaceEngagement("COMPLETED", true, null, null, "Thêm suy ngẫm", false, tuesday);
		skipped.replaceEngagement("SKIPPED", false, null, null, null, false, monday);
		skipped.replaceEngagement("SKIPPED", true, null, null, null, false, tuesday);

		assertThat(completed.completedAt()).isEqualTo(monday);
		assertThat(skipped.skippedAt()).isEqualTo(monday);
	}

	@Test
	void readsDoNotGenerateDaysBeforeTheScheduleWasActivated() {
		assertThat(datesReadAfterLateActivation("RESOURCE", "DAILY"))
				.containsExactly("2026-10-16", "2026-10-17", "2026-10-18");
	}

	@Test
	void lateActivationKeepsAnEarlierReassessmentDueDay() {
		assertThat(datesReadAfterLateActivation("REASSESSMENT_SCREENING", "ONCE")).containsExactly("2026-10-12");
	}

	private List<String> datesReadAfterLateActivation(String actionType, String recurrence) {
		UUID user = UUID.randomUUID();
		LocalDate monday = LocalDate.parse("2026-10-12");
		Instant friday = Instant.parse("2026-10-16T03:00:00Z");
		var plan = mock(SupportPlanEntity.class);
		when(plan.id()).thenReturn(UUID.randomUUID());
		when(plan.userId()).thenReturn(user);
		when(plan.status()).thenReturn("ACTIVE");
		var schedule = schedule(plan, actionType, recurrence, monday, friday);
		var plans = mock(SupportPlanRepository.class);
		var schedules = mock(SupportPlanActivityScheduleRepository.class);
		var occurrences = mock(SupportPlanActivityOccurrenceRepository.class);
		var profiles = mock(com.mentalbridge.care.profile.UserProfileRepository.class);
		when(plans.findByUserIdAndStatusInForUpdate(user, List.of("ACTIVE", "PAUSED"))).thenReturn(Optional.of(plan));
		when(profiles.findTimezoneByAccountId(user)).thenReturn(Optional.of("Asia/Ho_Chi_Minh"));
		when(schedules.findBySupportPlanIdForUpdate(plan.id())).thenReturn(List.of(schedule));
		var reader = new SupportPlanActivityOccurrenceService(plans, null, null, schedules, occurrences, profiles,
				null, Clock.fixed(friday, java.time.ZoneOffset.UTC), new com.fasterxml.jackson.databind.ObjectMapper());

		reader.loadV3Window(user, monday, monday.plusDays(6));

		return generatedDates(occurrences);
	}

	@Test
	void resumeCancelsEveryPausedDayInsteadOfLeavingItForLaterReads() {
		UUID planId = UUID.randomUUID();
		Instant activatedAt = Instant.parse("2026-10-01T03:00:00Z");
		Instant pausedAt = Instant.parse("2026-10-03T03:00:00Z");
		Instant resumedAt = Instant.parse("2026-10-22T03:00:00Z");
		var plan = mock(SupportPlanEntity.class);
		when(plan.id()).thenReturn(planId);
		when(plan.userId()).thenReturn(UUID.randomUUID());
		var schedule = schedule(plan, "RESOURCE", "DAILY", LocalDate.parse("2026-10-01"), activatedAt);
		schedule.pause(pausedAt);
		var plans = mock(SupportPlanRepository.class);
		var schedules = mock(SupportPlanActivityScheduleRepository.class);
		var occurrences = mock(SupportPlanActivityOccurrenceRepository.class);
		when(plans.findById(planId)).thenReturn(Optional.of(plan));
		when(schedules.findBySupportPlanIdForUpdate(planId)).thenReturn(List.of(schedule));
		var service = new SupportPlanActivityOccurrenceService(plans, null, null, schedules, occurrences, null,
				null, Clock.fixed(resumedAt, java.time.ZoneOffset.UTC), new com.fasterxml.jackson.databind.ObjectMapper());

		service.resume(plan, resumedAt);

		assertThat(generatedDates(occurrences)).contains("2026-10-03", "2026-10-16", "2026-10-21", "2026-10-22");
		verify(occurrences).cancelPausedGap(schedule.id(), pausedAt, resumedAt);
	}

	private SupportPlanActivityScheduleEntity schedule(SupportPlanEntity plan, String actionType, String recurrence,
			LocalDate effectiveFrom, Instant activatedAt) {
		var action = mock(PlanActionEntity.class);
		when(action.id()).thenReturn(UUID.randomUUID());
		when(action.actionType()).thenReturn(actionType);
		when(action.presentationTitle()).thenReturn("Read");
		return SupportPlanActivityScheduleEntity.revisionForAction(UUID.randomUUID(), plan, action, 1,
				SupportPlanActivityOccurrenceService.SCHEDULE_POLICY_VERSION_V2, recurrence, null, null, 5,
				LocalTime.of(9, 0), "Asia/Ho_Chi_Minh", effectiveFrom, null, false, "ACTIVE", activatedAt);
	}

	private List<String> generatedDates(SupportPlanActivityOccurrenceRepository occurrences) {
		return org.mockito.Mockito.mockingDetails(occurrences).getInvocations().stream()
				.filter(invocation -> invocation.getMethod().getName().equals("insertNativeIfAbsent"))
				.map(invocation -> invocation.getArgument(5).toString()).distinct().sorted().toList();
	}
}
