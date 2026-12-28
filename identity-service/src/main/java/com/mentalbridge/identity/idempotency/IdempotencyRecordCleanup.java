package com.mentalbridge.identity.idempotency;

import java.time.Clock;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class IdempotencyRecordCleanup {

	static final int BATCH_SIZE = 500;
	static final int MAX_BATCHES = 10;

	private final IdempotencyRecordRepository records;
	private final Clock clock;

	public IdempotencyRecordCleanup(IdempotencyRecordRepository records, Clock clock) {
		this.records = records;
		this.clock = clock;
	}

	@Scheduled(fixedDelay = 60000)
	public void deleteExpired() {
		var now = clock.instant();
		for (int batch = 0; batch < MAX_BATCHES && records.deleteExpired(now, BATCH_SIZE) == BATCH_SIZE; batch++) {
		}
	}

}
