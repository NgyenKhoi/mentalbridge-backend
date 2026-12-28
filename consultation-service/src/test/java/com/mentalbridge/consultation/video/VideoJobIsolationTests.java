package com.mentalbridge.consultation.video;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

class VideoJobIsolationTests {

	private final UUID failing = UUID.randomUUID();
	private final UUID later = UUID.randomUUID();

	@Test
	void failedCompletionDoesNotBlockLaterAppointments() {
		var transactions = mock(VideoCompletionTransactions.class);
		when(transactions.pendingIds()).thenReturn(List.of(failing, later));
		doThrow(new DataIntegrityViolationException("anomaly")).when(transactions).reconcile(failing);

		new VideoCompletionService(transactions, mock(VideoSessionService.class)).reconcilePending();

		verify(transactions).reconcile(later);
	}

	@Test
	void failedEvidencePurgeDoesNotBlockLaterRooms() {
		var evidence = mock(VideoEvidenceService.class);
		when(evidence.expiredRooms()).thenReturn(List.of(failing, later));
		doThrow(new DataIntegrityViolationException("anomaly")).when(evidence).purge(failing);

		new VideoEvidenceRetention(evidence).cleanup();

		verify(evidence).purge(later);
	}
}
