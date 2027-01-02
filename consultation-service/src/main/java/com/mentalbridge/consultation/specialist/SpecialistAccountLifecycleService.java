package com.mentalbridge.consultation.specialist;

import java.time.Instant;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mentalbridge.consultation.appointment.AppointmentTransitions;
import com.mentalbridge.consultation.credits.ServiceCreditLedger;
import com.mentalbridge.consultation.shared.ApiException;
import com.mentalbridge.consultation.specialist.SpecialistAccountLifecycleRepository.UserAppointmentHold;

@Service
public class SpecialistAccountLifecycleService {

	private static final Logger LOGGER = LoggerFactory.getLogger(SpecialistAccountLifecycleService.class);
	public static final UUID SYSTEM_ACTOR_ID = new UUID(0, 0);

	private final SpecialistProfileRepository profiles;
	private final SpecialistProfileStatusHistoryRepository history;
	private final SpecialistSuspensionEffects suspensionEffects;
	private final SpecialistAccountLifecycleRepository lifecycle;
	private final AppointmentTransitions transitions;
	private final ServiceCreditLedger credits;

	public SpecialistAccountLifecycleService(SpecialistProfileRepository profiles,
			SpecialistProfileStatusHistoryRepository history,
			SpecialistSuspensionEffects suspensionEffects,
			SpecialistAccountLifecycleRepository lifecycle, AppointmentTransitions transitions, ServiceCreditLedger credits) {
		this.profiles = profiles;
		this.history = history;
		this.suspensionEffects = suspensionEffects;
		this.lifecycle = lifecycle;
		this.transitions = transitions;
		this.credits = credits;
	}

	@Transactional
	public void handleAccountStateChanged(UUID accountId, String status, String role, String reasonCode,
			Instant occurredAt) {
		var timestamp = occurredAt != null ? occurredAt : Instant.now();
		if ("SPECIALIST".equalsIgnoreCase(role)) {
			handleSpecialistStateChanged(accountId, status, reasonCode, timestamp);
		}
		else if ("USER".equalsIgnoreCase(role)) {
			handleUserStateChanged(accountId, status, reasonCode, timestamp);
		}
	}

	private void handleSpecialistStateChanged(UUID specialistId, String status, String reasonCode, Instant occurredAt) {
		var profileOpt = profiles.findByIdForUpdate(specialistId);
		if (profileOpt.isEmpty()) {
			LOGGER.info("No specialist profile found for accountId={}, skipping lifecycle transition", specialistId);
			return;
		}
		var profile = profileOpt.get();

		if ("DISABLED".equalsIgnoreCase(status)) {
			if (profile.approvalStatus() == SpecialistApprovalStatus.APPROVED) {
				var decisionReason = mapSuspensionReason(reasonCode);
				suspensionEffects.apply(specialistId, SYSTEM_ACTOR_ID, occurredAt);
				profile.suspend(SYSTEM_ACTOR_ID, decisionReason, occurredAt);
				profiles.saveAndFlush(profile);
				history.saveAndFlush(new SpecialistProfileStatusHistoryEntity(specialistId,
						SpecialistApprovalStatus.SUSPENDED, SYSTEM_ACTOR_ID,
						SpecialistProfileStatusHistoryEntity.ActorRole.ADMIN, decisionReason, occurredAt));
				LOGGER.info("Specialist profile suspended via lifecycle fact: accountId={}", specialistId);
			}
			else if (profile.approvalStatus() == SpecialistApprovalStatus.SUSPENDED) {
				LOGGER.debug("Specialist profile already SUSPENDED: accountId={}", specialistId);
			}
		}
		else if ("ACTIVE".equalsIgnoreCase(status)) {
			if (profile.approvalStatus() == SpecialistApprovalStatus.SUSPENDED) {
				profile.restore(SYSTEM_ACTOR_ID, occurredAt);
				profiles.saveAndFlush(profile);
				history.saveAndFlush(new SpecialistProfileStatusHistoryEntity(specialistId,
						SpecialistApprovalStatus.APPROVED, SYSTEM_ACTOR_ID,
						SpecialistProfileStatusHistoryEntity.ActorRole.ADMIN, occurredAt));
				LOGGER.info("Specialist profile restored via lifecycle fact: accountId={}", specialistId);
			}
			else if (profile.approvalStatus() == SpecialistApprovalStatus.APPROVED) {
				LOGGER.debug("Specialist profile already APPROVED: accountId={}", specialistId);
			}
		}
	}

	private void handleUserStateChanged(UUID userId, String status, String reasonCode, Instant occurredAt) {
		if ("DISABLED".equalsIgnoreCase(status)) {
			cancelUserUpcomingAppointmentsAndReleaseCredits(userId, occurredAt);
		}
	}

	private void cancelUserUpcomingAppointmentsAndReleaseCredits(UUID userId, Instant now) {
		var appointments = lifecycle.lockUpcomingUserAppointments(userId, now);

		for (var appt : appointments) {
			cancelAndReleaseUserAppointment(appt, userId, now);
		}
	}

	private void cancelAndReleaseUserAppointment(UserAppointmentHold appt, UUID userId, Instant now) {
		var cancelled = transitions.cancelForDisabledUser(appt.id(), userId, now);
		if (cancelled != 1) throw consistencyConflict();

		if (!credits.releaseHeld(appt.creditId(), appt.id(), userId, "user-suspension:" + appt.id(), now)) {
			throw consistencyConflict();
		}

		transitions.recorded(appt.id(), appt.status(), "CANCELLED", userId, "USER_CANCELLED", null,
				"RELEASED", now);
	}

	private ApiException consistencyConflict() {
		return new ApiException(HttpStatus.CONFLICT, "ACCOUNT_SUSPENSION_CREDIT_CONFLICT",
				"A future appointment credit could not be released safely");
	}

	private SpecialistDecisionReasonCode mapSuspensionReason(String reasonCode) {
		if (reasonCode == null) return SpecialistDecisionReasonCode.ACCOUNT_REVIEW_REQUIRED;
		return switch (reasonCode) {
			case "POLICY_VIOLATION" -> SpecialistDecisionReasonCode.POLICY_VIOLATION;
			case "ACCOUNT_REVIEW_REQUIRED" -> SpecialistDecisionReasonCode.ACCOUNT_REVIEW_REQUIRED;
			case "SAFETY_CONCERN" -> SpecialistDecisionReasonCode.POLICY_VIOLATION;
			default -> SpecialistDecisionReasonCode.ACCOUNT_REVIEW_REQUIRED;
		};
	}
}
