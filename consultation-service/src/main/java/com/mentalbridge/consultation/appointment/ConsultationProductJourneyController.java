package com.mentalbridge.consultation.appointment;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;

import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.mentalbridge.consultation.shared.ApiException;

@RestController
@RequestMapping("/api/v1/admin/product-journey-metrics")
@PreAuthorize("hasRole('ADMIN')")
public class ConsultationProductJourneyController {

	private static final Duration MAXIMUM_WINDOW = Duration.ofDays(366);
	private final AdminAppointmentQueryService appointments;
	private final Clock clock;

	public ConsultationProductJourneyController(AdminAppointmentQueryService appointments, Clock clock) {
		this.appointments = appointments;
		this.clock = clock;
	}

	@GetMapping
	public Response metrics(@RequestParam String from, @RequestParam String to) {
		Instant start = instant(from);
		Instant end = instant(to);
		validate(start, end);
		var counts = appointments.productJourney(start, end);
		return new Response("CONSULTATION", "consultation-product-journey-v3", clock.instant(),
				counts.requested(), counts.confirmed(), counts.completed());
	}

	private Instant instant(String value) {
		try {
			return Instant.parse(value);
		}
		catch (DateTimeParseException exception) {
			throw invalid();
		}
	}

	private void validate(Instant from, Instant to) {
		if (!from.isBefore(to) || Duration.between(from, to).compareTo(MAXIMUM_WINDOW) > 0
				|| to.isAfter(clock.instant().plusSeconds(30))) throw invalid();
	}

	private ApiException invalid() {
		return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PRODUCT_JOURNEY_WINDOW",
				"from and to must define a completed UTC window of at most 366 days");
	}

	public record Response(String source, String sourceVersion, Instant asOf,
			long consultationsRequested, long consultationsConfirmed, long consultationsCompleted) { }
}
