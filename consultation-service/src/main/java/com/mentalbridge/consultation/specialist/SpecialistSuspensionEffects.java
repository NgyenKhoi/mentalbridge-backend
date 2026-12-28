package com.mentalbridge.consultation.specialist;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import com.mentalbridge.consultation.appointment.AppointmentTransitions;
import com.mentalbridge.consultation.credits.ServiceCreditLedger;
import com.mentalbridge.consultation.shared.ApiException;

@Service
class SpecialistSuspensionEffects {

	private static final String CANCELLATION_REASON = "SPECIALIST_SUSPENDED";

	private final JdbcClient jdbc;
	private final AppointmentTransitions transitions;
	private final ServiceCreditLedger credits;

	SpecialistSuspensionEffects(JdbcClient jdbc, AppointmentTransitions transitions, ServiceCreditLedger credits) {
		this.jdbc = jdbc;
		this.transitions = transitions;
		this.credits = credits;
	}

	Effects apply(UUID specialistAccountId, UUID adminAccountId, Instant now) {
		var withdrawnSlots = jdbc.sql("""
				update availability_slot set status='WITHDRAWN', withdrawn_at=:now,
				updated_at=:now, version=version+1
				where specialist_account_id=:specialistId and status='ACTIVE' and start_at > :now
				""").param("specialistId", specialistAccountId).param("now", databaseInstant(now)).update();
		var appointments = jdbc.sql("""
				select id, service_credit_id, user_account_id, status from appointment
				where specialist_account_id=:specialistId and scheduled_start_at > :now
				and status in ('REQUESTED', 'CONFIRMED')
				order by scheduled_start_at, id for update
				""").param("specialistId", specialistAccountId).param("now", databaseInstant(now))
				.query((row, ignored) -> new AppointmentHold(row.getObject("id", UUID.class),
						row.getObject("service_credit_id", UUID.class), row.getObject("user_account_id", UUID.class),
						row.getString("status"))).list();
		for (var appointment : appointments) cancelAndRelease(appointment, adminAccountId, now);
		return new Effects(withdrawnSlots, appointments.size(), appointments.size());
	}

	private void cancelAndRelease(AppointmentHold appointment, UUID adminAccountId, Instant now) {
		var cancelled = transitions.cancelForSpecialistSuspension(appointment.id(), CANCELLATION_REASON,
				adminAccountId, now);
		if (cancelled != 1) throw consistencyConflict();

		if (!credits.releaseHeld(appointment.creditId(), appointment.id(), appointment.userId(),
				"specialist-suspension:" + appointment.id(), now)) throw consistencyConflict();

		transitions.recorded(appointment.id(), appointment.status(), "CANCELLED", adminAccountId,
				CANCELLATION_REASON, null, "RELEASED", now);
	}

	private ApiException consistencyConflict() {
		return new ApiException(HttpStatus.CONFLICT, "SPECIALIST_SUSPENSION_CREDIT_CONFLICT",
				"A future appointment credit could not be released safely");
	}

	private OffsetDateTime databaseInstant(Instant instant) {
		return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

	record Effects(int withdrawnAvailabilitySlots, int cancelledAppointments, int releasedCredits) {
		static Effects none() {
			return new Effects(0, 0, 0);
		}
	}

	private record AppointmentHold(UUID id, UUID creditId, UUID userId, String status) {
	}
}
