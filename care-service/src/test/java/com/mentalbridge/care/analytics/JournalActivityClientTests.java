package com.mentalbridge.care.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class JournalActivityClientTests {

	private final JournalActivityHttpClient httpClient = mock(JournalActivityHttpClient.class);
	private final JournalActivityClient client = new JournalActivityClient(httpClient);

	@Test
	void unknownEmotionMakesTheWholeSourceUnavailable() {
		when(httpClient.emotions(any(), any(), anyInt())).thenReturn(new JournalActivityHttpClient.EmotionPage(
				List.of(new JournalActivityHttpClient.EmotionItem(UUID.randomUUID(), "GOOD", Instant.EPOCH),
						new JournalActivityHttpClient.EmotionItem(UUID.randomUUID(), "ELATED", Instant.EPOCH)),
				new JournalActivityHttpClient.Page(90, false)));

		var result = client.emotions("token", UUID.randomUUID(), 90);

		assertThat(result.items()).isEmpty();
		assertThat(result.failure()).isInstanceOf(IllegalStateException.class)
				.hasMessage("Malformed emotions activity response");
	}

	@Test
	void transportFailureIsReturnedInsteadOfThrown() {
		var failure = new IllegalStateException("connection reset");
		when(httpClient.journals(any(), any(), anyInt())).thenThrow(failure);

		var result = client.journals("token", UUID.randomUUID(), 50);

		assertThat(result.items()).isEmpty();
		assertThat(result.limited()).isFalse();
		assertThat(result.failure()).isSameAs(failure);
	}
}
