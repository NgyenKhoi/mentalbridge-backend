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
public class AppointmentChatEvidenceService {

	private static final Duration WAITING_WINDOW = Duration.ofMinutes(10);
	private static final Duration LATE_EVIDENCE_GRACE = Duration.ofMinutes(5);
	private static final Duration FINAL_DEADLINE = Duration.ofMinutes(35);
	private static final Duration MAX_PRESENCE_INTERVAL = Duration.ofSeconds(60);

	private final AppointmentChatRepository chats;
	private final Clock clock;
	private final AppointmentTransitions transitions;

	AppointmentChatEvidenceService(AppointmentChatRepository chats, Clock clock, AppointmentTransitions transitions) {
		this.chats = chats;
		this.clock = clock;
		this.transitions = transitions;
	}

	@Transactional
	public ChatEvidenceResponse record(UUID actorId, String actorRole, UUID appointmentId,
			ChatEvidenceRequest request) {
		var receivedAt = clock.instant();
		var appointment = findForUpdate(appointmentId);
		if (!participantMatches(appointment, actorId, actorRole)) throw notFound();
		if (appointment.modality() != AppointmentModality.IN_APP_CHAT || !appointment.wasConfirmed()) {
			return response(request, false, false, "APPOINTMENT_NOT_ELIGIBLE", receivedAt);
		}
		var existing = findEvidence(appointmentId, request.evidenceId());
		if (existing != null) {
			if (existing.matches(actorId, actorRole, request)) {
				return response(request, true, true, "EVIDENCE_ALREADY_ACCEPTED", receivedAt);
			}
			markEvidenceFailure(appointmentId, receivedAt);
			return response(request, false, false, "EVIDENCE_ID_CONFLICT", receivedAt);
		}
		var receiptDeadline = appointment.evidenceFailureReason() == null
				? appointment.end().plus(LATE_EVIDENCE_GRACE) : appointment.end().plus(FINAL_DEADLINE);
		if (appointment.sessionOutcome() != null || receivedAt.isAfter(receiptDeadline)) {
			return response(request, false, false, "EVIDENCE_WINDOW_CLOSED", receivedAt);
		}
		var validation = validate(appointment, request);
		if (validation != null) return response(request, false, false, validation, receivedAt);

		chats.insertEvidence(appointmentId, actorId, actorRole, request, receivedAt);
		if (appointment.evidenceFailureReason() != null) {
			clearEvidenceFailure(appointmentId, receivedAt);
		}
		if (request.type() != ChatEvidenceRequest.Type.CHECK_IN && appointment.status().equals("CONFIRMED")
				&& receivedAt.isBefore(appointment.end())) {
			transitions.startChatSession(appointmentId, receivedAt);
		}
		return response(request, true, false, "EVIDENCE_ACCEPTED", receivedAt);
	}

	private AppointmentChatRepository.EvidenceTarget findForUpdate(UUID appointmentId) {
		return chats.lockEvidenceTarget(appointmentId).orElseThrow(this::notFound);
	}

	private AppointmentChatRepository.ExistingEvidence findEvidence(UUID appointmentId, UUID evidenceId) {
		return chats.findEvidence(appointmentId, evidenceId).orElse(null);
	}

	private String validate(AppointmentChatRepository.EvidenceTarget appointment, ChatEvidenceRequest request) {
		if (appointment.status().equals("CANCELLED") || appointment.status().equals("REJECTED")
				|| appointment.status().equals("EXPIRED")) return "APPOINTMENT_NOT_ELIGIBLE";
		var earliest = request.type() == ChatEvidenceRequest.Type.CHECK_IN
				? appointment.start().minus(WAITING_WINDOW) : appointment.start();
		if (request.occurredAt().isBefore(earliest) || !request.occurredAt().isBefore(appointment.end())) {
			return "EVIDENCE_OCCURRED_OUTSIDE_WINDOW";
		}
		return switch (request.type()) {
			case CHECK_IN -> request.intervalStartedAt() == null && request.messageId() == null
					? null : "INVALID_EVIDENCE_SHAPE";
			case ACCEPTED_MESSAGE -> request.intervalStartedAt() == null && request.messageId() != null
					? null : "INVALID_EVIDENCE_SHAPE";
			case PRESENCE_INTERVAL -> validPresence(request)
					? null : "INVALID_PRESENCE_INTERVAL";
		};
	}

	private boolean validPresence(ChatEvidenceRequest request) {
		var start = request.intervalStartedAt();
		return start != null && request.messageId() == null && start.isBefore(request.occurredAt())
				&& Duration.between(start, request.occurredAt()).compareTo(MAX_PRESENCE_INTERVAL) <= 0;
	}

	private void markEvidenceFailure(UUID appointmentId, Instant now) {
		chats.markEvidenceFailure(appointmentId, now);
	}

	private void clearEvidenceFailure(UUID appointmentId, Instant now) {
		chats.clearEvidenceFailure(appointmentId, now);
	}

	private boolean participantMatches(AppointmentChatRepository.EvidenceTarget appointment, UUID actorId, String actorRole) {
		return actorRole.equals("USER") && appointment.userId().equals(actorId)
				|| actorRole.equals("SPECIALIST") && appointment.specialistId().equals(actorId);
	}

	private ChatEvidenceResponse response(ChatEvidenceRequest request, boolean accepted, boolean duplicate,
			String reason, Instant receivedAt) {
		return new ChatEvidenceResponse(request.evidenceId(), accepted, duplicate, reason, receivedAt);
	}

	private ApiException notFound() {
		return new ApiException(HttpStatus.NOT_FOUND, "APPOINTMENT_CHAT_NOT_FOUND", "The appointment chat was not found");
	}
}
