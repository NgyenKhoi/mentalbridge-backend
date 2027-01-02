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
public class AppointmentChatEligibilityService {

	private static final Duration WAITING_WINDOW = Duration.ofMinutes(10);

	private final AppointmentChatRepository chats;
	private final Clock clock;

	AppointmentChatEligibilityService(AppointmentChatRepository chats, Clock clock) {
		this.chats = chats;
		this.clock = clock;
	}

	@Transactional(readOnly = true)
	public AppointmentChatEligibility decide(UUID actorId, String actorRole, UUID conversationId,
			AppointmentChatEligibility.Operation operation) {
		var appointment = chats.findChat(conversationId, actorId)
				.orElseThrow(this::notFound);
		if (!participantMatches(appointment, actorId, actorRole)) throw notFound();
		var now = clock.instant();
		var decision = classify(appointment, now);
		return response(appointment, decision, now);
	}

	private Decision classify(AppointmentChatRepository.ChatTarget appointment, Instant now) {
		if (appointment.modality() != AppointmentModality.IN_APP_CHAT || !appointment.wasConfirmed()) {
			return new Decision(AppointmentChatEligibility.Phase.NOT_AVAILABLE, "APPOINTMENT_NOT_CONFIRMED", false, false, false, false);
		}
		if (appointment.status().equals("CANCELLED")) {
			var rescheduled = appointment.wasRescheduled();
			return new Decision(rescheduled ? AppointmentChatEligibility.Phase.RESCHEDULED : AppointmentChatEligibility.Phase.CANCELLED,
					rescheduled ? "APPOINTMENT_RESCHEDULED" : "APPOINTMENT_CANCELLED", false, false, true, false);
		}
		if (appointment.sessionOutcome() != null) {
			return new Decision(AppointmentChatEligibility.Phase.valueOf(appointment.sessionOutcome()),
					"SESSION_" + appointment.sessionOutcome(), false, false, true, false);
		}
		if (appointment.status().equals("SESSION_ENDED") || !now.isBefore(appointment.scheduledEndAt())) {
			var review = appointment.evidenceFailureReason() != null;
			return new Decision(review ? AppointmentChatEligibility.Phase.EVIDENCE_REVIEW
					: AppointmentChatEligibility.Phase.ENDED_PROCESSING,
					review ? "SESSION_EVIDENCE_REVIEW" : "SESSION_OUTCOME_PROCESSING", false, false, true, false);
		}
		if (now.isBefore(appointment.scheduledStartAt().minus(WAITING_WINDOW))) {
			return new Decision(AppointmentChatEligibility.Phase.TOO_EARLY, "CHAT_ENTRY_TOO_EARLY", false, false, false, false);
		}
		if (now.isBefore(appointment.scheduledStartAt())) {
			return new Decision(AppointmentChatEligibility.Phase.WAITING, "APPOINTMENT_WAITING", true, false, true, true);
		}
		if (!appointment.status().equals("CONFIRMED") && !appointment.status().equals("IN_PROGRESS")) {
			return new Decision(AppointmentChatEligibility.Phase.NOT_AVAILABLE, "APPOINTMENT_NOT_CONFIRMED", false, false, true, false);
		}
		return new Decision(AppointmentChatEligibility.Phase.ACTIVE, "APPOINTMENT_ACTIVE", true, true, true, true);
	}

	private boolean participantMatches(AppointmentChatRepository.ChatTarget appointment, UUID actorId, String actorRole) {
		return actorRole.equals("USER") && appointment.userId().equals(actorId)
				|| actorRole.equals("SPECIALIST") && appointment.specialistId().equals(actorId);
	}

	private AppointmentChatEligibility response(AppointmentChatRepository.ChatTarget appointment, Decision decision, Instant now) {
		return new AppointmentChatEligibility(appointment.id(), appointment.id(), appointment.userId(),
				appointment.specialistId(), decision.phase(), decision.reasonCode(), decision.subscribeAllowed(),
				decision.sendAllowed(), decision.historyAllowed(), decision.checkInAllowed(), appointment.participantCheckedIn(),
				appointment.sessionOutcome(), appointment.creditState(), appointment.scheduledStartAt(),
				appointment.scheduledEndAt(), now);
	}

	private ApiException notFound() {
		return new ApiException(HttpStatus.NOT_FOUND, "APPOINTMENT_CHAT_NOT_FOUND", "The appointment chat was not found");
	}

	private record Decision(AppointmentChatEligibility.Phase phase, String reasonCode,
			boolean subscribeAllowed, boolean sendAllowed, boolean historyAllowed, boolean checkInAllowed) { }
}
