package com.mentalbridge.consultation.credits;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

class ServiceCreditLedgerTests {

	private final JdbcClient jdbc = mock(JdbcClient.class);
	private final JdbcClient.StatementSpec statement = mock(JdbcClient.StatementSpec.class);
	private final ServiceCreditLedger ledger = new ServiceCreditLedger(jdbc);
	private final Instant now = Instant.parse("2026-12-31T03:00:00Z");

	@BeforeEach
	void statements() {
		when(jdbc.sql(anyString())).thenReturn(statement);
		when(statement.param(anyString(), any())).thenReturn(statement);
		when(statement.update()).thenReturn(1);
	}

	@Test
	void revokingAHeldCreditRecordsTheAppointmentThatHeldIt() {
		var appointmentId = UUID.randomUUID();

		assertThat(ledger.revokeHeld(UUID.randomUUID(), appointmentId, UUID.randomUUID(), now)).isTrue();

		// once to match the held credit, once on the REVOKED ledger row
		verify(statement, times(2)).param("appointmentId", appointmentId);
	}

	@Test
	void revokingAnUnheldCreditRecordsNoAppointment() {
		assertThat(ledger.revokeUnused(UUID.randomUUID(), UUID.randomUUID(), now)).isTrue();

		verify(statement).param("appointmentId", null);
	}
}
