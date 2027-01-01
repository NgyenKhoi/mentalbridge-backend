package com.mentalbridge.care.analytics;

import static com.mentalbridge.care.analytics.ActivitySource.malformed;

import java.time.Instant;
import java.util.UUID;

import org.springframework.stereotype.Component;

@Component
class JournalActivityClient {

	private final JournalActivityHttpClient httpClient;

	JournalActivityClient(JournalActivityHttpClient httpClient) {
		this.httpClient = httpClient;
	}

	ActivitySource<Instant> journals(String bearerToken, UUID correlationId, int limit) {
		try {
			var page = httpClient.journals("Bearer " + bearerToken, correlationId.toString(), limit);
			if (page == null || page.items() == null || page.page() == null) throw malformed("journals");
			var items = page.items().stream().map(value -> {
				if (value == null || value.id() == null || value.occurredAt() == null) throw malformed("journals");
				return value.occurredAt();
			}).toList();
			return new ActivitySource<>(items, page.page().hasMore(), null);
		}
		catch (RuntimeException exception) {
			return ActivitySource.failed(exception);
		}
	}

	ActivitySource<EmotionCheckIn> emotions(String bearerToken, UUID correlationId, int limit) {
		try {
			var page = httpClient.emotions("Bearer " + bearerToken, correlationId.toString(), limit);
			if (page == null || page.items() == null || page.page() == null) throw malformed("emotions");
			var items = page.items().stream().map(value -> {
				if (value == null || value.id() == null || value.emotion() == null || value.recordedAt() == null) {
					throw malformed("emotions");
				}
				return new EmotionCheckIn(value.recordedAt(), emotionLevel(value.emotion()));
			}).toList();
			return new ActivitySource<>(items, page.page().hasMore(), null);
		}
		catch (RuntimeException exception) {
			return ActivitySource.failed(exception);
		}
	}

	private int emotionLevel(String emotion) {
		return switch (emotion) {
			case "GREAT" -> 5;
			case "GOOD" -> 4;
			case "OKAY" -> 3;
			case "LOW" -> 2;
			case "VERY_LOW" -> 1;
			default -> throw malformed("emotions");
		};
	}

	record EmotionCheckIn(Instant recordedAt, int level) { }
}
