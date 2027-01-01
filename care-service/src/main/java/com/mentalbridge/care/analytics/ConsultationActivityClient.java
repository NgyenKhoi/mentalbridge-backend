package com.mentalbridge.care.analytics;

import static com.mentalbridge.care.analytics.ActivitySource.malformed;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Component;

@Component
class ConsultationActivityClient {

	private final ConsultationActivityHttpClient httpClient;

	ConsultationActivityClient(ConsultationActivityHttpClient httpClient) {
		this.httpClient = httpClient;
	}

	ActivitySource<Instant> appointmentRequests(String bearerToken, UUID correlationId, int limit) {
		try {
			var page = httpClient.appointments("Bearer " + bearerToken, correlationId.toString());
			if (page == null || page.items() == null || page.count() != page.items().size()) throw malformed("appointments");
			List<Instant> requestedAt = new ArrayList<>();
			for (var appointment : page.items()) {
				if (appointment == null || appointment.history() == null) throw malformed("appointments");
				for (var event : appointment.history()) {
					if (event == null || event.eventId() == null || event.reason() == null || event.occurredAt() == null) {
						throw malformed("appointments");
					}
					if ("APPOINTMENT_REQUESTED".equals(event.reason())) requestedAt.add(event.occurredAt());
				}
			}
			return new ActivitySource<>(List.copyOf(requestedAt), page.count() >= limit, null);
		}
		catch (RuntimeException exception) {
			return ActivitySource.failed(exception);
		}
	}
}
