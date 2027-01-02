package com.mentalbridge.care.consultationbrief;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.care.profile.UserProfileRepository;

class SpecialistClientContinuityServiceTests {
	private static final Instant NOW = Instant.parse("2026-12-28T03:00:00Z");
	private static final Instant START = Instant.parse("2026-12-28T02:55:00Z");
	private static final long APPROVED_VERSION = 1;
	private final AppointmentContextClient appointments = mock(AppointmentContextClient.class);

	@Test
	void sharedBriefStaysAvailableWhenOnlyTheAppointmentVersionAdvances() throws Exception {
		assertThat(accessState("IN_PROGRESS", START, APPROVED_VERSION + 1)).isEqualTo("AVAILABLE");
	}

	@Test
	void changedScheduleStillMakesTheSharedBriefStale() throws Exception {
		assertThat(accessState("CONFIRMED", START.plusSeconds(3_600), APPROVED_VERSION + 1)).isEqualTo("STALE");
	}

	private String accessState(String status, Instant startAt, long appointmentVersion) throws Exception {
		var relationship = new SpecialistClientRelationshipProjection.Item(UUID.randomUUID(), UUID.randomUUID(),
				status, "IN_APP_CHAT", startAt, startAt.plusSeconds(3_600), appointmentVersion);
		when(appointments.clientRelationships(anyString(), any())).thenReturn(
				new SpecialistClientRelationshipProjection(List.of(relationship), 1, NOW, NOW,
						"specialist-client-continuity-v1"));
		var service = new SpecialistClientContinuityService(appointments, mock(UserProfileRepository.class),
				new ConsultationBriefRepository(approvedBrief(), new ObjectMapper()),
				new TransactionTemplate(mock(PlatformTransactionManager.class)), Clock.fixed(NOW, ZoneOffset.UTC));
		return service.list(UUID.randomUUID(), "synthetic-token", UUID.randomUUID()).items().getFirst()
				.briefAccessState();
	}

	private JdbcClient approvedBrief() throws Exception {
		var row = mock(ResultSet.class);
		when(row.getObject("id", UUID.class)).thenReturn(UUID.randomUUID());
		when(row.getString("status")).thenReturn("ACTIVE");
		when(row.getString("brief_status")).thenReturn("APPROVED");
		when(row.getTimestamp("access_start_at")).thenReturn(Timestamp.from(START.minusSeconds(60)));
		when(row.getTimestamp("access_end_at")).thenReturn(Timestamp.from(START.plusSeconds(86_400)));
		when(row.getTimestamp("appointment_start_at")).thenReturn(Timestamp.from(START));
		when(row.getTimestamp("appointment_end_at")).thenReturn(Timestamp.from(START.plusSeconds(3_600)));
		when(row.getLong("appointment_version")).thenReturn(APPROVED_VERSION);
		var statement = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
		doAnswer(invocation -> {
			var mapped = invocation.<RowMapper<?>>getArgument(0).mapRow(row, 0);
			var access = mock(JdbcClient.MappedQuerySpec.class);
			when(access.optional()).thenReturn(Optional.of(mapped));
			return access;
		}).when(statement).query(any(RowMapper.class));
		var jdbc = mock(JdbcClient.class);
		when(jdbc.sql(anyString())).thenReturn(statement);
		return jdbc;
	}
}
