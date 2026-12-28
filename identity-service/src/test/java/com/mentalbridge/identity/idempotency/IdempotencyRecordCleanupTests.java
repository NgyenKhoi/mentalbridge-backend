package com.mentalbridge.identity.idempotency;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

class IdempotencyRecordCleanupTests {

	private static final Instant NOW = Instant.parse("2026-12-28T00:00:00Z");

	private final IdempotencyRecordRepository records = mock(IdempotencyRecordRepository.class);
	private final IdempotencyRecordCleanup cleanup = new IdempotencyRecordCleanup(records,
			Clock.fixed(NOW, ZoneOffset.UTC));

	@Test
	void stopsAfterTheFirstPartialBatch() {
		when(records.deleteExpired(NOW, IdempotencyRecordCleanup.BATCH_SIZE))
				.thenReturn(IdempotencyRecordCleanup.BATCH_SIZE, 3);

		cleanup.deleteExpired();

		verify(records, times(2)).deleteExpired(NOW, IdempotencyRecordCleanup.BATCH_SIZE);
	}

	@Test
	void limitsTheWorkOfOneRunWhenABacklogRemains() {
		when(records.deleteExpired(NOW, IdempotencyRecordCleanup.BATCH_SIZE))
				.thenReturn(IdempotencyRecordCleanup.BATCH_SIZE);

		cleanup.deleteExpired();

		verify(records, times(IdempotencyRecordCleanup.MAX_BATCHES)).deleteExpired(NOW,
				IdempotencyRecordCleanup.BATCH_SIZE);
	}

}
