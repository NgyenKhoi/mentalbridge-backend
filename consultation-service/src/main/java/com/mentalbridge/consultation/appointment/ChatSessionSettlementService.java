package com.mentalbridge.consultation.appointment;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mentalbridge.consultation.credits.CreditEventType;
import com.mentalbridge.consultation.credits.ServiceCreditService;
import com.mentalbridge.consultation.earnings.SpecialistEarningService;

@Service
public class ChatSessionSettlementService {

	private static final int BATCH_SIZE = 100;

	private final AppointmentChatRepository chats;
	private final ServiceCreditService credits;
	private final SpecialistEarningService earnings;
	private final ChatSessionCompletionPolicy policy;
	private final Clock clock;
	private final AppointmentTransitions transitions;

	ChatSessionSettlementService(AppointmentChatRepository chats, ServiceCreditService credits,
			SpecialistEarningService earnings, ChatSessionCompletionPolicy policy, Clock clock,
			AppointmentTransitions transitions) {
		this.chats = chats;
		this.credits = credits;
		this.earnings = earnings;
		this.policy = policy;
		this.clock = clock;
		this.transitions = transitions;
	}

	@Transactional(readOnly = true)
	public List<UUID> dueEndIds() {
		return chats.dueEndIds(clock.instant(), BATCH_SIZE);
	}

	@Transactional(readOnly = true)
	public List<UUID> dueSettlementIds() {
		return chats.dueSettlementIds(clock.instant(), BATCH_SIZE);
	}

	@Transactional
	public void end(UUID appointmentId) {
		var now = clock.instant();
		var appointment = findForUpdate(appointmentId);
		if (appointment == null || !List.of("CONFIRMED", "IN_PROGRESS").contains(appointment.status())
				|| now.isBefore(appointment.end())) return;
		transitions.endChatSession(appointmentId, appointment.status(), ChatSessionCompletionPolicy.VERSION, now);
	}

	@Transactional
	public void settle(UUID appointmentId) {
		var now = clock.instant();
		var appointment = findForUpdate(appointmentId);
		if (appointment == null || !appointment.status().equals("SESSION_ENDED")
				|| appointment.outcome() != null || now.isBefore(appointment.end().plus(ChatSessionCompletionPolicy.GRACE))) {
			return;
		}
		if (appointment.evidenceFailureReason() != null) {
			if (now.isBefore(appointment.end().plus(ChatSessionCompletionPolicy.RECONCILIATION))) {
				chats.markEvidenceReviewStarted(appointmentId, now);
				return;
			}
			finalize(appointment, new ChatSessionCompletionPolicy.Decision(ChatSessionOutcome.EVIDENCE_REVIEW,
					"SYSTEM_EVIDENCE_UNAVAILABLE_TIMEOUT"), now);
			return;
		}
		var evidence = chats.evidenceBefore(appointmentId, appointment.end());
		finalize(appointment, policy.evaluate(appointment.start(), appointment.end(), evidence), now);
	}

	private void finalize(AppointmentChatRepository.SettlementTarget appointment,
			ChatSessionCompletionPolicy.Decision decision, Instant now) {
		var creditEvent = switch (decision.outcome()) {
			case COMPLETED -> CreditEventType.CONSUMED;
			case USER_NO_SHOW -> CreditEventType.FORFEITED;
			case SPECIALIST_NO_SHOW, BOTH_NO_SHOW, INSUFFICIENT_EVIDENCE, EVIDENCE_REVIEW -> CreditEventType.RELEASED;
		};
		credits.transition(appointment.userId(), appointment.creditId(), appointment.id(), creditEvent,
				"session-settle:" + appointment.id());
		var completed = decision.outcome() == ChatSessionOutcome.COMPLETED;
		transitions.settleChatSession(appointment.id(), completed, decision.outcome().name(), decision.reason(), now);
		if (completed) earnings.createForCompletedAppointment(appointment.id());
	}

	private AppointmentChatRepository.SettlementTarget findForUpdate(UUID id) {
		return chats.lockSettlementTarget(id).orElse(null);
	}
}
