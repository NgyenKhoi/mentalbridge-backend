package com.mentalbridge.consultation.appointment;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mentalbridge.consultation.availability.AvailabilityProperties;
import com.mentalbridge.consultation.billing.CommercialAccountLock;
import com.mentalbridge.consultation.credits.CreditEventType;
import com.mentalbridge.consultation.credits.ServiceCreditService;
import com.mentalbridge.consultation.entitlement.ServicePackage;
import com.mentalbridge.consultation.shared.ApiException;
import com.mentalbridge.consultation.specialist.SpecialistProfileService;

@Service
public class AppointmentService {

	private static final Duration DECISION_WINDOW = Duration.ofHours(24);
	private static final Duration DECISION_BUFFER = Duration.ofHours(2);
	private static final Duration EARLY_CANCELLATION_WINDOW = Duration.ofHours(24);
	private static final int LIST_LIMIT = 100;
	public static final List<String> SLOT_BLOCKING_STATUSES = List.of("REQUESTED", "CONFIRMED", "IN_PROGRESS", "SESSION_ENDED", "COMPLETED");
	private static final String USER_CANCELLED = "USER_CANCELLED";
	private static final String USER_RESCHEDULED = "USER_RESCHEDULED";
	private static final String RELEASED = "RELEASED";
	private static final String FORFEITED = "FORFEITED";
	private static final String TRANSFERRED = "TRANSFERRED_TO_REPLACEMENT";

	private final AppointmentRepository appointments;
	private final ServiceCreditService credits;
	private final SpecialistProfileService profiles;
	private final AvailabilityProperties availability;
	private final Clock clock;
	private final AppointmentTransitions transitions;
	private final CommercialAccountLock accountLock;

	AppointmentService(AppointmentRepository appointments, ServiceCreditService credits,
			SpecialistProfileService profiles, AvailabilityProperties availability, Clock clock,
			AppointmentTransitions transitions, CommercialAccountLock accountLock) {
		this.appointments = appointments;
		this.credits = credits;
		this.profiles = profiles;
		this.availability = availability;
		this.clock = clock;
		this.transitions = transitions;
		this.accountLock = accountLock;
	}

	@Transactional
	public AppointmentResponse request(UUID userId, String idempotencyKey, UUID slotId,
			AppointmentModality requestedModality, UUID replacesAppointmentId, Long expectedReplacementVersion) {
		return request(userId, idempotencyKey, slotId, requestedModality, replacesAppointmentId,
				expectedReplacementVersion, null);
	}

	@Transactional
	public AppointmentResponse request(UUID userId, String idempotencyKey, UUID slotId,
			AppointmentModality requestedModality, UUID replacesAppointmentId, Long expectedReplacementVersion,
			UUID originatingPlanActionId) {
		var replay = findByCommand(userId, idempotencyKey);
		if (replay != null) return validateReplay(userId, replay, slotId, requestedModality,
				replacesAppointmentId, originatingPlanActionId);
		accountLock.lock(userId);
		replay = findByCommand(userId, idempotencyKey);
		if (replay != null) return validateReplay(userId, replay, slotId, requestedModality,
				replacesAppointmentId, originatingPlanActionId);
		var now = clock.instant();
		var creditAccount = credits.current(userId);
		if (creditAccount.packageCode() == ServicePackage.FREE) {
			throw new ApiException(HttpStatus.FORBIDDEN, "PAID_PLAN_REQUIRED",
					"A PLUS or PREMIUM package is required to request an appointment");
		}
		var specialistId = specialistForSlot(slotId);
		profiles.requireApprovedForBooking(specialistId);
		var replacement = replacesAppointmentId == null ? null
				: lockReplacement(userId, replacesAppointmentId, expectedReplacementVersion, now);
		var effectiveOriginatingPlanActionId = replacement == null
				? originatingPlanActionId : resolveReplacementOrigin(replacement.originatingPlanActionId(), originatingPlanActionId);
		if (replacement == null && creditAccount.reservationCapacity().remaining() == 0) {
			throw conflict("APPOINTMENT_RESERVATION_LIMIT_REACHED",
					"The package active appointment reservation limit has been reached");
		}
		var slot = lockSlot(slotId, specialistId);
		if (!slot.status().equals("ACTIVE")) throw conflict("APPOINTMENT_SLOT_STALE", "The slot is no longer selectable");
		if (slot.modality() != requestedModality) throw conflict("APPOINTMENT_MODALITY_MISMATCH", "The requested modality does not match the slot");
		if (requestedModality == AppointmentModality.IN_APP_VIDEO && !availability.videoEnabled()) {
			throw conflict("APPOINTMENT_VIDEO_DISABLED", "In-app video appointments are not enabled");
		}
		if (!slot.endAt().isAfter(now)) {
			throw conflict("APPOINTMENT_SLOT_STALE", "The appointment slot has ended");
		}
		if (activeAppointmentExists(slotId)) throw conflict("APPOINTMENT_SLOT_UNAVAILABLE", "The slot is already held");
		var replacementOutcome = replacement == null ? null : replacementOutcome(replacement, now);
		var credit = replacement == null || replacementOutcome.equals(FORFEITED)
				? lockCredit(userId, slot.startAt(), now) : replacement.creditId();
		if (replacement != null && !replacementOutcome.equals(FORFEITED)
				&& (replacement.periodStart().isAfter(now) || !replacement.periodEnd().isAfter(slot.startAt()))) {
			throw conflict("APPOINTMENT_CREDIT_UNAVAILABLE", "The replacement credit does not cover this appointment");
		}
		var appointmentId = UUID.randomUUID();
		var deadline = earlier(now.plus(DECISION_WINDOW), slot.startAt().minus(DECISION_BUFFER));
		if (!deadline.isAfter(now)) deadline = slot.endAt();
		try {
			if (replacement != null) {
				cancelForReplacement(userId, replacement, appointmentId, replacementOutcome, now);
			}
			appointments.insertRequested(appointmentId, userId, slotId, slot, credit, requestedModality, now,
					deadline, idempotencyKey, replacesAppointmentId, effectiveOriginatingPlanActionId);
			credits.transition(userId, credit, appointmentId, CreditEventType.HELD, "appointment-hold:" + appointmentId);
			transitions.recorded(appointmentId, null, "REQUESTED", userId, "APPOINTMENT_REQUESTED",
					"request:" + appointmentId, null, now);
		}
		catch (DataIntegrityViolationException exception) {
			throw conflict("APPOINTMENT_SLOT_UNAVAILABLE", "The slot or credit is already held");
		}
		return findById(userId, appointmentId);
	}

	private AppointmentResponse validateReplay(UUID userId, AppointmentResponse replay, UUID slotId,
			AppointmentModality requestedModality, UUID replacesAppointmentId, UUID originatingPlanActionId) {
		if (!replay.slotId().equals(slotId) || replay.modality() != requestedModality
				|| !java.util.Objects.equals(replay.replacesAppointmentId(), replacesAppointmentId)) {
			throw conflict("IDEMPOTENCY_KEY_REUSED", "Idempotency-Key was already used for another appointment request");
		}
		var effectiveOriginatingPlanActionId = originatingPlanActionId;
		if (effectiveOriginatingPlanActionId == null && replacesAppointmentId != null) {
			effectiveOriginatingPlanActionId = existingPlanActionOrigin(userId, replacesAppointmentId);
		}
		if (!java.util.Objects.equals(replay.originatingPlanActionId(), effectiveOriginatingPlanActionId)) {
			throw conflict("IDEMPOTENCY_KEY_REUSED", "Idempotency-Key was already used for another appointment request");
		}
		return replay;
	}

	@Transactional
	public AppointmentResponse cancel(UUID userId, UUID appointmentId, long expectedVersion, String idempotencyKey) {
		var replay = cancellationReplay(userId, appointmentId, idempotencyKey);
		if (replay != null) return replay;
		var appointment = lockCancellation(userId, appointmentId);
		replay = cancellationReplay(userId, appointmentId, idempotencyKey);
		if (replay != null) return replay;
		if (appointment.version() != expectedVersion) {
			throw new ApiException(HttpStatus.PRECONDITION_FAILED, "APPOINTMENT_VERSION_MISMATCH",
					"The appointment version is stale");
		}
		if (!List.of("REQUESTED", "CONFIRMED").contains(appointment.status())) {
			throw conflict("APPOINTMENT_NOT_CANCELLATION_ELIGIBLE",
					"Only a future requested or confirmed appointment can be cancelled");
		}
		var now = clock.instant();
		if (!now.isBefore(appointment.scheduledStartAt())) {
			throw conflict("APPOINTMENT_CHANGE_WINDOW_CLOSED", "The appointment has already started");
		}
		var outcome = cancellationOutcome(appointment.status(), appointment.scheduledStartAt(), now);
		transitions.cancelByUser(appointmentId, appointment.version(), userId, USER_CANCELLED, outcome, now);
		credits.transition(userId, appointment.creditId(), appointmentId,
				outcome.equals(RELEASED) ? CreditEventType.RELEASED : CreditEventType.FORFEITED,
				"appointment-cancel:" + appointmentId);
		transitions.recorded(appointmentId, appointment.status(), "CANCELLED", userId, USER_CANCELLED,
				idempotencyKey, outcome, now);
		return findById(userId, appointmentId);
	}

	@Transactional(readOnly = true)
	public AppointmentResponse.ListResponse list(UUID userId) {
		return list(userId, null);
	}

	@Transactional(readOnly = true)
	public AppointmentResponse.ListResponse list(UUID userId, UUID originatingPlanActionId) {
		var withHistory = appointments.listOwned(userId, originatingPlanActionId, LIST_LIMIT);
		return new AppointmentResponse.ListResponse(withHistory, withHistory.size(), clock.instant());
	}

	@Transactional(readOnly = true)
	public AppointmentResponse.BookableSlotList bookableSlots(Instant from, Instant to) {
		var now = clock.instant();
		var lower = from == null || from.isBefore(now) ? now : from;
		var upper = to == null ? now.plus(Duration.ofDays(90)) : to;
		if (!upper.isAfter(lower) || Duration.between(lower, upper).compareTo(Duration.ofDays(90)) > 0) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_BOOKABLE_SLOT_RANGE", "Slot range must be positive and no longer than 90 days");
		}
		var items = appointments.bookableSlots(lower, upper, availability.videoEnabled());
		return new AppointmentResponse.BookableSlotList(items, items.size(), now, availability.videoEnabled());
	}

	private UUID specialistForSlot(UUID slotId) {
		return appointments.findSlotSpecialist(slotId)
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "APPOINTMENT_SLOT_NOT_FOUND", "The slot was not found"));
	}

	private AppointmentRepository.Slot lockSlot(UUID slotId, UUID specialistId) {
		return appointments.lockSlot(slotId, specialistId)
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "APPOINTMENT_SLOT_NOT_FOUND", "The slot was not found"));
	}

	private AppointmentRepository.Replacement lockReplacement(UUID userId, UUID appointmentId, Long expectedVersion,
			Instant now) {
		if (expectedVersion == null) {
			throw new ApiException(HttpStatus.PRECONDITION_REQUIRED, "APPOINTMENT_VERSION_REQUIRED",
					"If-Match is required when replacing an appointment");
		}
		var replacement = appointments.lockReplacement(userId, appointmentId)
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,
						"APPOINTMENT_REPLACEMENT_NOT_FOUND", "The appointment to replace was not found"));
		if (replacement.version() != expectedVersion) {
			throw new ApiException(HttpStatus.PRECONDITION_FAILED, "APPOINTMENT_VERSION_MISMATCH",
					"The appointment version is stale");
		}
		if (!List.of("REQUESTED", "CONFIRMED").contains(replacement.status())) {
			throw conflict("APPOINTMENT_REPLACEMENT_NOT_ACTIVE", "Only an active reservation can be replaced");
		}
		if (!now.isBefore(replacement.scheduledStartAt())) {
			throw conflict("APPOINTMENT_CHANGE_WINDOW_CLOSED", "The appointment has already started");
		}
		return replacement;
	}

	private UUID existingPlanActionOrigin(UUID userId, UUID appointmentId) {
		return appointments.findPlanActionOrigin(userId, appointmentId)
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,
						"APPOINTMENT_REPLACEMENT_NOT_FOUND", "The appointment to replace was not found"))
				.value();
	}

	private UUID resolveReplacementOrigin(UUID existingOrigin, UUID requestedOrigin) {
		if (existingOrigin != null && requestedOrigin != null && !existingOrigin.equals(requestedOrigin)) {
			throw conflict("APPOINTMENT_PLAN_ACTION_ORIGIN_CONFLICT",
					"The replacement must keep the originating PlanAction reference");
		}
		return requestedOrigin == null ? existingOrigin : requestedOrigin;
	}

	private UUID lockCredit(UUID userId, Instant appointmentStart, Instant now) {
		return appointments.lockAvailableCredit(userId, appointmentStart, now)
				.orElseThrow(() -> conflict("APPOINTMENT_CREDIT_UNAVAILABLE", "No available credit covers this appointment"));
	}

	private boolean activeAppointmentExists(UUID slotId) {
		return appointments.slotHeld(slotId);
	}

	private AppointmentResponse findByCommand(UUID userId, String key) {
		return appointments.findOwnedByCommand(userId, key).orElse(null);
	}

	private AppointmentResponse findById(UUID userId, UUID id) {
		return appointments.findOwned(userId, id);
	}

	private AppointmentResponse cancellationReplay(UUID userId, UUID appointmentId, String key) {
		var replay = appointments.userCancellationRecorded(userId, appointmentId, key, USER_CANCELLED);
		return replay ? findById(userId, appointmentId) : null;
	}

	private AppointmentRepository.CancellationHold lockCancellation(UUID userId, UUID appointmentId) {
		return appointments.lockForUserCancellation(userId, appointmentId)
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "APPOINTMENT_NOT_FOUND",
						"The appointment was not found"));
	}

	private String replacementOutcome(AppointmentRepository.Replacement replacement, Instant now) {
		return cancellationOutcome(replacement.status(), replacement.scheduledStartAt(), now).equals(RELEASED)
				? TRANSFERRED : FORFEITED;
	}

	private String cancellationOutcome(String status, Instant scheduledStartAt, Instant now) {
		if (status.equals("REQUESTED")) return RELEASED;
		return !scheduledStartAt.isBefore(now.plus(EARLY_CANCELLATION_WINDOW)) ? RELEASED : FORFEITED;
	}

	private void cancelForReplacement(UUID userId, AppointmentRepository.Replacement replacement,
			UUID replacementAppointmentId, String outcome, Instant now) {
		transitions.cancelByUser(replacement.appointmentId(), replacement.version(), userId, USER_RESCHEDULED,
				outcome, now);
		credits.transition(userId, replacement.creditId(), replacement.appointmentId(),
				outcome.equals(FORFEITED) ? CreditEventType.FORFEITED : CreditEventType.RELEASED,
				"reschedule-settle:" + replacementAppointmentId);
		transitions.recorded(replacement.appointmentId(), replacement.status(), "CANCELLED", userId,
				USER_RESCHEDULED, "reschedule:" + replacementAppointmentId, outcome, now);
	}

	private Instant earlier(Instant first, Instant second) { return first.isBefore(second) ? first : second; }
	private ApiException conflict(String code, String message) { return new ApiException(HttpStatus.CONFLICT, code, message); }
}
