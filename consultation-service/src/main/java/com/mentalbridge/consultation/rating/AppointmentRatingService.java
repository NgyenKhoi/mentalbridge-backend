package com.mentalbridge.consultation.rating;

import java.time.Clock;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mentalbridge.consultation.rating.AppointmentRatingRepository.Appointment;
import com.mentalbridge.consultation.shared.ApiException;

@Service
public class AppointmentRatingService {

	private final AppointmentRatingRepository ratings;
	private final Clock clock;

	AppointmentRatingService(AppointmentRatingRepository ratings, Clock clock) {
		this.ratings = ratings;
		this.clock = clock;
	}

	@Transactional(readOnly = true)
	public AppointmentRatingResponse current(UUID userId, UUID appointmentId) {
		requireOwnedAppointment(userId, appointmentId, false);
		return find(appointmentId);
	}

	@Transactional
	public AppointmentRatingResponse save(UUID userId, UUID appointmentId, int value, Long expectedVersion) {
		var appointment = requireOwnedAppointment(userId, appointmentId, true);
		if (!appointment.rateable()) {
			throw new ApiException(HttpStatus.CONFLICT, "APPOINTMENT_NOT_RATEABLE",
					"Only an evidence-completed appointment can be rated");
		}
		var existing = ratings.find(appointmentId).orElse(null);
		var now = clock.instant();
		if (existing == null) {
			if (expectedVersion != null) throw stale();
			ratings.insert(appointmentId, userId, appointment.specialistId(), value, now);
		}
		else {
			if (expectedVersion == null) {
				throw new ApiException(HttpStatus.PRECONDITION_REQUIRED, "RATING_VERSION_REQUIRED",
						"If-Match must contain the quoted current rating version");
			}
			if (existing.version() != expectedVersion) throw stale();
			if (existing.rating() == value) return existing;
			var changed = ratings.updateRating(appointmentId, value, expectedVersion, now);
			if (changed != 1) throw stale();
			ratings.addToAggregateSum(appointment.specialistId(), value - existing.rating(), now);
		}
		return find(appointmentId);
	}

	private Appointment requireOwnedAppointment(UUID userId, UUID appointmentId, boolean lock) {
		return ratings.findOwnedAppointment(userId, appointmentId, lock)
				.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "APPOINTMENT_NOT_FOUND",
						"The appointment was not found"));
	}

	private AppointmentRatingResponse find(UUID appointmentId) {
		return ratings.find(appointmentId).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,
				"APPOINTMENT_RATING_NOT_FOUND", "The appointment has not been rated"));
	}

	private ApiException stale() {
		return new ApiException(HttpStatus.PRECONDITION_FAILED, "RATING_VERSION_MISMATCH",
				"The rating version is stale");
	}
}
