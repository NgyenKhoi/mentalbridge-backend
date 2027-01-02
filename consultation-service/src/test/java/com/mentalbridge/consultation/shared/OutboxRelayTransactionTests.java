package com.mentalbridge.consultation.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

import org.junit.jupiter.api.Named;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.consultation.RecordingTransactionManager;
import com.mentalbridge.consultation.appointment.AppointmentNotificationProperties;
import com.mentalbridge.consultation.appointment.AppointmentOutboxRelay;
import com.mentalbridge.consultation.appointment.AppointmentStatusOutbox;
import com.mentalbridge.consultation.specialist.ConsultationAdminAuditOutboxRepository;
import com.mentalbridge.consultation.specialist.ConsultationAdminAuditRelay;

class OutboxRelayTransactionTests {

	private static final String SENT_AFTER_COMMIT = "sent open=false commits=";

	private final JdbcClient jdbc = mock(JdbcClient.class);
	@SuppressWarnings("unchecked")
	private final KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
	private final RecordingTransactionManager transactions = new RecordingTransactionManager();
	private final Deque<UUID> pending = new ArrayDeque<>();
	private final List<String> steps = new ArrayList<>();
	private final ApplicationContextRunner context = new ApplicationContextRunner()
			.withInitializer(started -> started.getBeanFactory()
					.setConversionService(ApplicationConversionService.getSharedInstance()))
			.withPropertyValues("mentalbridge.consultation.appointment-notifications.relay-enabled=true")
			.withBean(RecordingTransactionManager.class, () -> transactions)
			.withBean(JdbcClient.class, () -> jdbc)
			.withBean(AppointmentStatusOutbox.class)
			.withBean(ConsultationAdminAuditOutboxRepository.class)
			.withBean(KafkaTemplate.class, () -> kafka)
			.withBean(ObjectMapper.class, () -> new ObjectMapper().findAndRegisterModules())
			.withBean(Clock.class, Clock::systemUTC)
			.withBean(AppointmentNotificationProperties.class, () -> new AppointmentNotificationProperties("", true, "topic",
					10, Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofMinutes(5)));

	static Stream<Named<Class<?>>> relays() {
		return Stream.of(Named.of("appointment", AppointmentOutboxRelay.class),
				Named.of("admin audit", ConsultationAdminAuditRelay.class));
	}

	@ParameterizedTest
	@MethodSource("relays")
	void leasesEachRowInACommittedTransactionJustBeforeItsSend(Class<?> relay) {
		pending.addAll(List.of(UUID.randomUUID(), UUID.randomUUID()));

		publishDue(relay, CompletableFuture.completedFuture(null));

		assertThat(steps).startsWith("claimed open=true", "leased open=true", SENT_AFTER_COMMIT + 1,
				"claimed open=true", "leased open=true", SENT_AFTER_COMMIT + 2);
	}

	@ParameterizedTest
	@MethodSource("relays")
	void stopsAtTheFirstSendFailure(Class<?> relay) {
		pending.addAll(List.of(UUID.randomUUID(), UUID.randomUUID()));

		publishDue(relay, CompletableFuture.failedFuture(new IllegalStateException("broker unavailable")));

		assertThat(steps).containsExactly("claimed open=true", "leased open=true", SENT_AFTER_COMMIT + 1);
		assertThat(pending).hasSize(1);
	}

	private void publishDue(Class<?> relay, CompletableFuture<SendResult<String, String>> outcome) {
		when(jdbc.sql(anyString())).thenAnswer(call -> statement(call.getArgument(0)));
		when(kafka.send(anyString(), anyString(), anyString())).thenAnswer(ignored -> {
			steps.add("sent open=" + open() + " commits=" + transactions.commits());
			return outcome;
		});
		context.withBean(relay).run(started -> {
			var bean = started.getBean(relay);
			relay.getMethod("publishDue").invoke(bean);
		});
	}

	@SuppressWarnings("unchecked")
	private JdbcClient.StatementSpec statement(String sql) {
		var statement = mock(JdbcClient.StatementSpec.class);
		var parameters = new HashMap<String, Object>();
		when(statement.param(anyString(), any())).thenAnswer(call -> {
			parameters.put(call.getArgument(0), call.getArgument(1));
			return statement;
		});
		when(statement.query(any(RowMapper.class))).thenAnswer(call -> {
			if (!pending.isEmpty()) steps.add("claimed open=" + open());
			var limit = parameters.containsKey("limit") ? (Integer) parameters.get("limit") : 1;
			var mapped = new ArrayList<>();
			while (!pending.isEmpty() && mapped.size() < limit) {
				mapped.add(call.getArgument(0, RowMapper.class).mapRow(row(pending.poll()), 0));
			}
			var rows = mock(JdbcClient.MappedQuerySpec.class);
			when(rows.list()).thenReturn(mapped);
			when(rows.optional()).thenReturn(mapped.stream().findFirst());
			return rows;
		});
		when(statement.update()).thenAnswer(ignored -> {
			if (sql.contains("attempt_count")) steps.add("leased open=" + open());
			return 1;
		});
		return statement;
	}

	private static ResultSet row(UUID id) throws SQLException {
		var row = mock(ResultSet.class);
		when(row.getObject(anyString(), eq(UUID.class))).thenReturn(id);
		when(row.getString("payload")).thenReturn("{}");
		when(row.getTimestamp("occurred_at")).thenReturn(Timestamp.from(Instant.EPOCH));
		return row;
	}

	private static boolean open() {
		return TransactionSynchronizationManager.isActualTransactionActive();
	}
}
