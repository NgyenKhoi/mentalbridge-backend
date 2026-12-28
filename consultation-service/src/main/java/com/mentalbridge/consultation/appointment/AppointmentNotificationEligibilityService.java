package com.mentalbridge.consultation.appointment;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import com.mentalbridge.consultation.shared.ApiException;

@Service
public class AppointmentNotificationEligibilityService {

	private final JdbcClient jdbc;
	private final Clock clock;

	public AppointmentNotificationEligibilityService(JdbcClient jdbc, Clock clock) {
		this.jdbc = jdbc;
		this.clock = clock;
	}

	public NotificationEligibility eligibility(UUID appointmentId, long appointmentVersion) {
		var row = jdbc.sql("""
				select id, user_account_id, version, status, scheduled_start_at, modality
				from appointment where id=:appointmentId
				""").param("appointmentId", appointmentId).query((result, ignored) -> new NotificationEligibility(
				result.getObject("id", UUID.class), result.getObject("user_account_id", UUID.class),
				result.getLong("version"), result.getString("status"),
				result.getTimestamp("scheduled_start_at").toInstant(),
				AppointmentModality.valueOf(result.getString("modality")), false)).optional()
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "APPOINTMENT_NOT_FOUND",
						"The appointment was not found"));
		var eligible = row.version() == appointmentVersion && row.status().equals("CONFIRMED")
				&& clock.instant().isBefore(row.scheduledStartAt());
		return new NotificationEligibility(row.appointmentId(), row.ownerAccountId(), row.version(), row.status(),
				row.scheduledStartAt(), row.modality(), eligible);
	}

	public record NotificationEligibility(UUID appointmentId, UUID ownerAccountId, long version, String status,
			Instant scheduledStartAt, AppointmentModality modality, boolean eligible) {
	}
}
