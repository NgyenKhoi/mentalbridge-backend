package com.mentalbridge.consultation.appointment;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mentalbridge.consultation.credits.CreditEventType;
import com.mentalbridge.consultation.credits.ServiceCreditService;
import com.mentalbridge.consultation.shared.ApiException;

@Service
public class AppointmentDecisionService {

	private static final int LIST_LIMIT = 100;
	private static final int EXPIRY_BATCH_SIZE = 100;
	private static final String ACCEPTED = "SPECIALIST_ACCEPTED";
	private static final String REJECTED = "SPECIALIST_REJECTED";
	private static final String EXPIRED = "DECISION_DEADLINE_EXPIRED";

	private final AppointmentRepository appointments;
	private final ServiceCreditService credits;
	private final Clock clock;
	private final AppointmentTransitions transitions;

	AppointmentDecisionService(AppointmentRepository appointments, ServiceCreditService credits, Clock clock,
			AppointmentTransitions transitions) {
		this.appointments = appointments;
		this.credits = credits;
		this.clock = clock;
		this.transitions = transitions;
	}

	@Transactional(readOnly = true)
	public AppointmentResponse.ListResponse list(UUID specialistId) {
		var withHistory = appointments.listAssigned(specialistId, clock.instant(), LIST_LIMIT);
		return new AppointmentResponse.ListResponse(withHistory, withHistory.size(), clock.instant());
	}

	@Transactional
	public AppointmentResponse accept(UUID specialistId, UUID appointmentId, long expectedVersion,
			String idempotencyKey) {
		return decide(specialistId, appointmentId, expectedVersion, idempotencyKey, "CONFIRMED", ACCEPTED, false);
	}

	@Transactional
	public AppointmentResponse reject(UUID specialistId, UUID appointmentId, long expectedVersion,
			String idempotencyKey) {
		return decide(specialistId, appointmentId, expectedVersion, idempotencyKey, "REJECTED", REJECTED, true);
	}

	@Transactional(readOnly = true)
	public List<UUID> dueRequestIds(UUID after) {
		return appointments.dueRequestIds(clock.instant(), after, EXPIRY_BATCH_SIZE);
	}

	@Transactional
	public boolean expire(UUID appointmentId) {
		var appointment = lock(appointmentId);
		if (!appointment.status().equals("REQUESTED")) return false;
		var now = clock.instant();
		if (appointment.deadline().isAfter(now)) return false;
		assertHeld(appointment);
		transitions.expire(appointment.id(), appointment.version(), EXPIRED, now);
		credits.transition(appointment.userId(), appointment.creditId(), appointment.id(), CreditEventType.RELEASED,
				"appointment-expiry:" + appointment.id());
		transitions.recorded(appointment.id(), appointment.status(), "EXPIRED", null, EXPIRED,
				"appointment-expiry:" + appointment.id(), null, now);
		return true;
	}

	private AppointmentResponse decide(UUID specialistId, UUID appointmentId, long expectedVersion,
			String idempotencyKey, String nextStatus, String reason, boolean releaseCredit) {
		var replay = replay(appointmentId, idempotencyKey, specialistId, nextStatus, reason);
		if (replay != null) return replay;
		var appointment = lock(appointmentId);
		replay = replay(appointmentId, idempotencyKey, specialistId, nextStatus, reason);
		if (replay != null) return replay;
		if (!appointment.specialistId().equals(specialistId)) {
			throw new ApiException(HttpStatus.FORBIDDEN, "APPOINTMENT_NOT_ASSIGNED",
					"Only the assigned specialist can decide this appointment request");
		}
		if (appointment.version() != expectedVersion) {
			throw new ApiException(HttpStatus.PRECONDITION_FAILED, "APPOINTMENT_VERSION_MISMATCH",
					"The appointment version is stale");
		}
		if (!appointment.status().equals("REQUESTED")) {
			throw conflict("APPOINTMENT_NOT_DECISION_ELIGIBLE", "The appointment request is no longer decision-eligible");
		}
		var now = clock.instant();
		if (!now.isBefore(appointment.deadline())) {
			throw conflict("APPOINTMENT_DECISION_DEADLINE_PASSED", "The appointment decision deadline has passed");
		}
		assertHeld(appointment);
		transitions.decide(appointment.id(), appointment.version(), nextStatus, reason, now);
		if (releaseCredit) {
			credits.transition(appointment.userId(), appointment.creditId(), appointment.id(), CreditEventType.RELEASED,
					"appointment-rejection:" + appointment.id());
		}
		transitions.recorded(appointment.id(), appointment.status(), nextStatus, specialistId, reason,
				idempotencyKey, null, now);
		return find(appointmentId, specialistId);
	}

	private AppointmentResponse replay(UUID appointmentId, String idempotencyKey, UUID specialistId,
			String nextStatus, String reason) {
		var replay = command(appointmentId, idempotencyKey, specialistId);
		if (replay == null) return null;
		if (!replay.toStatus().equals(nextStatus) || !replay.reason().equals(reason)) {
			throw conflict("IDEMPOTENCY_KEY_REUSED", "Idempotency-Key was already used for another appointment decision");
		}
		return find(appointmentId, specialistId);
	}

	private AppointmentRepository.DecisionHold lock(UUID appointmentId) {
		return appointments.lockForDecision(appointmentId)
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "APPOINTMENT_NOT_FOUND",
						"The appointment was not found"));
	}

	private AppointmentRepository.DecisionCommand command(UUID appointmentId, String key, UUID specialistId) {
		return appointments.findDecisionCommand(appointmentId, key, specialistId).orElse(null);
	}

	private AppointmentResponse find(UUID appointmentId, UUID specialistId) {
		return appointments.findAssigned(appointmentId, specialistId);
	}

	private void assertHeld(AppointmentRepository.DecisionHold appointment) {
		if (!appointment.creditState().equals("HELD") || !appointment.id().equals(appointment.creditAppointmentId())) {
			throw conflict("APPOINTMENT_CREDIT_CONFLICT", "The appointment credit is not held consistently");
		}
	}

	private ApiException conflict(String code, String message) {
		return new ApiException(HttpStatus.CONFLICT, code, message);
	}
}
