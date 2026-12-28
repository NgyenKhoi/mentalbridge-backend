package com.mentalbridge.consultation.specialist;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mentalbridge.consultation.appointment.AppointmentTransitions;
import com.mentalbridge.consultation.shared.ApiException;

@Service
public class SpecialistAccountLifecycleService {

	private static final Logger LOGGER = LoggerFactory.getLogger(SpecialistAccountLifecycleService.class);
	public static final UUID SYSTEM_ACTOR_ID = new UUID(0, 0);

	private final SpecialistProfileRepository profiles;
	private final SpecialistProfileStatusHistoryRepository history;
	private final SpecialistSuspensionEffects suspensionEffects;
	private final JdbcClient jdbc;
	private final AppointmentTransitions transitions;

	public SpecialistAccountLifecycleService(SpecialistProfileRepository profiles,
			SpecialistProfileStatusHistoryRepository history,
			SpecialistSuspensionEffects suspensionEffects,
			JdbcClient jdbc, AppointmentTransitions transitions) {
		this.profiles = profiles;
		this.history = history;
		this.suspensionEffects = suspensionEffects;
		this.jdbc = jdbc;
		this.transitions = transitions;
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
		var appointments = jdbc.sql("""
				select id, service_credit_id, status from appointment
				where user_account_id=:userId and scheduled_start_at > :now
				and status in ('REQUESTED', 'CONFIRMED')
				order by scheduled_start_at, id for update
				""").param("userId", userId).param("now", databaseInstant(now))
				.query((row, ignored) -> new UserAppointmentHold(row.getObject("id", UUID.class),
						row.getObject("service_credit_id", UUID.class), row.getString("status")))
				.list();

		for (var appt : appointments) {
			cancelAndReleaseUserAppointment(appt, userId, now);
		}
	}

	private void cancelAndReleaseUserAppointment(UserAppointmentHold appt, UUID userId, Instant now) {
		var cancelled = transitions.cancelForDisabledUser(appt.id(), userId, now);
		if (cancelled != 1) throw consistencyConflict();

		var released = jdbc.sql("""
				update service_credit credit set state='AVAILABLE', appointment_id=null,
				updated_at=:now, version=version+1
				where credit.id=:creditId and credit.state='HELD'
				and credit.appointment_id=:appointmentId
				and exists (
				    select 1 from service_credit_period period
				    where period.id=credit.period_id and period.account_id=:userId
				)
				""").param("now", databaseInstant(now)).param("creditId", appt.creditId())
				.param("appointmentId", appt.id()).param("userId", userId).update();
		if (released != 1) throw consistencyConflict();

		jdbc.sql("""
				insert into service_credit_ledger (
				    id, credit_id, account_id, event_type, appointment_id, idempotency_key, occurred_at
				) values (:id, :creditId, :accountId, 'RELEASED', :appointmentId, :key, :now)
				""").param("id", UUID.randomUUID()).param("creditId", appt.creditId())
				.param("accountId", userId).param("appointmentId", appt.id())
				.param("key", "user-suspension:" + appt.id()).param("now", databaseInstant(now)).update();

		transitions.recorded(appt.id(), appt.status(), "CANCELLED", SYSTEM_ACTOR_ID, "USER_CANCELLED", null,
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

	private OffsetDateTime databaseInstant(Instant instant) {
		return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

	private record UserAppointmentHold(UUID id, UUID creditId, String status) {
	}
}
