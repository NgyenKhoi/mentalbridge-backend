package com.mentalbridge.consultation.dashboard;

import java.time.Clock;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AdminOperationsService {

	private static final String SOURCE = "CONSULTATION";

	private final AdminOperationsRepository repository;
	private final Clock clock;

	public AdminOperationsService(AdminOperationsRepository repository, Clock clock) {
		this.repository = repository;
		this.clock = clock;
	}

	@Transactional(readOnly = true)
	public AdminOperationsResponse getOperationsSummary() {
		var now = clock.instant();

		var specialistCounts = repository.countSpecialistsByApprovalStatus();

		long pendingReview = specialistCounts.getOrDefault("PENDING", 0L);
		long active = specialistCounts.getOrDefault("APPROVED", 0L);
		long rejected = specialistCounts.getOrDefault("REJECTED", 0L);
		long suspended = specialistCounts.getOrDefault("SUSPENDED", 0L);
		long totalSpecialists = pendingReview + active + rejected + suspended;

		var specialistSummary = new AdminOperationsResponse.AdminSpecialistOperationsSummary(
				totalSpecialists, pendingReview, active, rejected, suspended);

		long totalAppointments = repository.countAppointments();

		var appointmentCounts = repository.countAppointmentsByStatus();

		long requested = appointmentCounts.getOrDefault("REQUESTED", 0L);
		long confirmed = appointmentCounts.getOrDefault("CONFIRMED", 0L);
		long inProgress = appointmentCounts.getOrDefault("IN_PROGRESS", 0L);
		long sessionEnded = appointmentCounts.getOrDefault("SESSION_ENDED", 0L);
		long completed = appointmentCounts.getOrDefault("COMPLETED", 0L);
		long cancelled = appointmentCounts.getOrDefault("CANCELLED", 0L);
		long rejectedAppt = appointmentCounts.getOrDefault("REJECTED", 0L);
		long expired = appointmentCounts.getOrDefault("EXPIRED", 0L);

		var outcomeCounts = repository.countAppointmentsBySessionOutcome();

		long userNoShow = outcomeCounts.getOrDefault("USER_NO_SHOW", 0L);
		long specialistNoShow = outcomeCounts.getOrDefault("SPECIALIST_NO_SHOW", 0L);
		long bothNoShow = outcomeCounts.getOrDefault("BOTH_NO_SHOW", 0L);

		var appointmentSummary = new AdminOperationsResponse.AdminAppointmentOperationsSummary(
				totalAppointments, requested, confirmed, inProgress, sessionEnded, completed, cancelled, rejectedAppt, expired,
				userNoShow, specialistNoShow, bothNoShow);

		return new AdminOperationsResponse(SOURCE, now, specialistSummary, appointmentSummary);
	}
}
