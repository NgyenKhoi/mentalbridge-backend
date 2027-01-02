package com.mentalbridge.consultation.appointment;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.mentalbridge.consultation.shared.ApiException;

@Service
public class AppointmentNotificationEligibilityService {

	private final AppointmentRepository appointments;
	private final Clock clock;

	AppointmentNotificationEligibilityService(AppointmentRepository appointments, Clock clock) {
		this.appointments = appointments;
		this.clock = clock;
	}

	public NotificationEligibility eligibility(UUID appointmentId, long appointmentVersion) {
		var row = appointments.findNotificationTarget(appointmentId)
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
