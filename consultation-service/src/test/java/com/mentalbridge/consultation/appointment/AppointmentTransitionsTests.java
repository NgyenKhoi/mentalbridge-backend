package com.mentalbridge.consultation.appointment;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

class AppointmentTransitionsTests {

	private final JdbcClient jdbc = mock(JdbcClient.class);
	private final JdbcClient.StatementSpec statement = mock(JdbcClient.StatementSpec.class);
	private final AppointmentStatusOutbox outbox = mock(AppointmentStatusOutbox.class);
	private final AppointmentTransitions transitions = new AppointmentTransitions(jdbc, outbox);
	private final UUID id = UUID.randomUUID();
	private final Instant now = Instant.parse("2026-12-31T03:00:00Z");

	@BeforeEach
	void statements() {
		when(jdbc.sql(anyString())).thenReturn(statement);
		when(statement.param(anyString(), any())).thenReturn(statement);
	}

	@Test
	void chatSessionStatusChangesRecordTheirStatusEvent() {
		when(statement.update()).thenReturn(1);

		transitions.startChatSession(id, now);
		transitions.endChatSession(id, "IN_PROGRESS", ChatSessionCompletionPolicy.VERSION, now);
		transitions.settleChatSession(id, true, "COMPLETED", "EVIDENCE_REQUIREMENTS_MET", now);

		verify(outbox, times(3)).record(eq(id), any(UUID.class), eq(now));
	}

	@Test
	void chatSessionWritesThatChangeNoStatusRecordNoEvent() {
		when(statement.update()).thenReturn(0);
		transitions.startChatSession(id, now);
		transitions.endChatSession(id, "IN_PROGRESS", ChatSessionCompletionPolicy.VERSION, now);
		transitions.settleChatSession(id, true, "COMPLETED", "EVIDENCE_REQUIREMENTS_MET", now);

		when(statement.update()).thenReturn(1);
		transitions.settleChatSession(id, false, "USER_NO_SHOW", "USER_ABSENT", now);

		verifyNoInteractions(outbox);
	}
}
