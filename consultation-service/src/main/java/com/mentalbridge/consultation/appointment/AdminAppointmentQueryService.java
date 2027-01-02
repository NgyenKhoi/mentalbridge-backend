package com.mentalbridge.consultation.appointment;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.Set;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mentalbridge.consultation.shared.ApiException;

@Service
public class AdminAppointmentQueryService {

	private static final String SOURCE = "CONSULTATION";
	private static final String DATA_STATE = "CURRENT";
	private static final int DEFAULT_LIMIT = 20;
	private static final int MAX_LIMIT = 100;
	private static final Duration MAX_RANGE = Duration.ofDays(180);
	private static final Set<String> STATUSES = Set.of("REQUESTED", "CONFIRMED", "IN_PROGRESS",
			"SESSION_ENDED", "COMPLETED", "REJECTED", "EXPIRED", "CANCELLED");

	private final AppointmentRepository appointments;
	private final Clock clock;

	AdminAppointmentQueryService(AppointmentRepository appointments, Clock clock) {
		this.appointments = appointments;
		this.clock = clock;
	}

	@Transactional(readOnly = true)
	public AdminAppointmentResponse.Page search(String status, AppointmentModality modality, Instant from,
			Instant to, UUID userAccountId, UUID specialistAccountId, String encodedCursor,
			Integer requestedLimit) {
		validate(status, from, to, requestedLimit);
		var limit = requestedLimit == null ? DEFAULT_LIMIT : requestedLimit;
		var cursor = encodedCursor == null ? null : decodeCursor(encodedCursor);
		var found = appointments.adminSearch(status, modality, from, to, userAccountId, specialistAccountId,
				cursor == null ? null : cursor.scheduledStartAt(), cursor == null ? null : cursor.appointmentId(),
				limit + 1);
		var hasNext = found.size() > limit;
		var items = found.subList(0, Math.min(limit, found.size()));
		var nextCursor = hasNext ? encodeCursor(items.getLast()) : null;
		return new AdminAppointmentResponse.Page(SOURCE, DATA_STATE, clock.instant(), from, to,
				items, items.size(), nextCursor);
	}

	private void validate(String status, Instant from, Instant to, Integer limit) {
		if (status != null && !STATUSES.contains(status)) invalid("Unsupported appointment status");
		if (from == null || to == null || !to.isAfter(from) || Duration.between(from, to).compareTo(MAX_RANGE) > 0) {
			invalid("Appointment range must be positive and no longer than 180 days");
		}
		if (limit != null && (limit < 1 || limit > MAX_LIMIT)) invalid("Limit must be between 1 and 100");
	}

	private String encodeCursor(AdminAppointmentResponse.Item item) {
		var raw = item.scheduledStartAt() + "|" + item.appointmentId();
		return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
	}

	private Cursor decodeCursor(String encoded) {
		try {
			if (encoded.isBlank() || encoded.length() > 512) throw new IllegalArgumentException();
			var raw = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
			var parts = raw.split("\\|", -1);
			if (parts.length != 2) throw new IllegalArgumentException();
			return new Cursor(Instant.parse(parts[0]), UUID.fromString(parts[1]));
		}
		catch (IllegalArgumentException | DateTimeParseException exception) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ADMIN_APPOINTMENT_QUERY",
					"Appointment cursor is invalid");
		}
	}

	public ProductJourneyCounts productJourney(Instant start, Instant end) {
		return appointments.productJourney(start, end);
	}

	private void invalid(String detail) {
		throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ADMIN_APPOINTMENT_QUERY", detail);
	}

	private record Cursor(Instant scheduledStartAt, UUID appointmentId) {
	}

	public record ProductJourneyCounts(long requested, long confirmed, long completed) { }
}
