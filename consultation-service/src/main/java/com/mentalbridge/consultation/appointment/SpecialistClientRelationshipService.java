package com.mentalbridge.consultation.appointment;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mentalbridge.consultation.shared.ApiException;

@Service
public class SpecialistClientRelationshipService {

	private static final Duration RECENT_WINDOW = Duration.ofDays(90);
	private static final int LIST_LIMIT = 200;
	private static final String POLICY_VERSION = "specialist-client-continuity-v1";

	private final AppointmentRepository appointments;
	private final Clock clock;

	SpecialistClientRelationshipService(AppointmentRepository appointments, Clock clock) {
		this.appointments = appointments;
		this.clock = clock;
	}

	@Transactional(noRollbackFor = ApiException.class)
	public SpecialistClientRelationshipProjection list(UUID specialistId) {
		var now = clock.instant();
		var recentSince = now.minus(RECENT_WINDOW);
		var approved = appointments.findSpecialistApprovalStatus(specialistId);
		if (approved.isEmpty() || !"APPROVED".equals(approved.get())) {
			audit(specialistId, "DENIED", "SPECIALIST_NOT_APPROVED", 0, now);
			throw new ApiException(HttpStatus.FORBIDDEN, "SPECIALIST_CONTINUITY_ACCESS_DENIED",
					"Specialist continuity access is unavailable");
		}

		var items = appointments.listSpecialistRelationships(specialistId, now, recentSince, LIST_LIMIT);
		audit(specialistId, "ALLOWED", "BOUNDED_RELATIONSHIPS_READ", items.size(), now);
		return new SpecialistClientRelationshipProjection(items, items.size(), now, recentSince, POLICY_VERSION);
	}

	private void audit(UUID specialistId, String outcome, String reason, int count, Instant now) {
		appointments.insertContinuityAudit(specialistId, outcome, reason, count, now);
	}
}
