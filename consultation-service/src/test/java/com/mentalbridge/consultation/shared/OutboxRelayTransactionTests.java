package com.mentalbridge.consultation.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.consultation.RecordingTransactionManager;
import com.mentalbridge.consultation.appointment.AppointmentNotificationProperties;
import com.mentalbridge.consultation.appointment.AppointmentOutboxRelay;
import com.mentalbridge.consultation.specialist.ConsultationAdminAuditRelay;

class OutboxRelayTransactionTests {

	private final JdbcClient jdbc = mock(JdbcClient.class);
	private final List<Boolean> claimsInTransaction = new ArrayList<>();
	private final ApplicationContextRunner context = new ApplicationContextRunner()
			.withInitializer(started -> started.getBeanFactory()
					.setConversionService(ApplicationConversionService.getSharedInstance()))
			.withUserConfiguration(Transactions.class)
			.withPropertyValues("mentalbridge.consultation.appointment-notifications.relay-enabled=true")
			.withBean(RecordingTransactionManager.class)
			.withBean(JdbcClient.class, () -> jdbc)
			.withBean(KafkaTemplate.class, () -> mock(KafkaTemplate.class))
			.withBean(ObjectMapper.class)
			.withBean(Clock.class, Clock::systemUTC)
			.withBean(AppointmentNotificationProperties.class, () -> new AppointmentNotificationProperties("", true, "topic",
					10, Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofMinutes(5)));

	@Test
	void appointmentRelayClaimsRowsInsideOneTransaction() {
		recordClaims();
		context.withBean(AppointmentOutboxRelay.class).run(started -> {
			started.getBean(AppointmentOutboxRelay.class).publishDue();
			assertThat(claimsInTransaction).containsExactly(true);
			assertThat(started.getBean(RecordingTransactionManager.class).commits()).isOne();
		});
	}

	@Test
	void adminAuditRelayClaimsRowsInsideOneTransaction() {
		recordClaims();
		context.withBean(ConsultationAdminAuditRelay.class).run(started -> {
			started.getBean(ConsultationAdminAuditRelay.class).publishDue();
			assertThat(claimsInTransaction).containsExactly(true);
			assertThat(started.getBean(RecordingTransactionManager.class).commits()).isOne();
		});
	}

	@SuppressWarnings("unchecked")
	private void recordClaims() {
		var statement = mock(JdbcClient.StatementSpec.class);
		when(jdbc.sql(anyString())).thenAnswer(ignored -> {
			claimsInTransaction.add(TransactionSynchronizationManager.isActualTransactionActive());
			return statement;
		});
		when(statement.param(anyString(), any())).thenReturn(statement);
		var rows = mock(JdbcClient.MappedQuerySpec.class);
		when(statement.query(any(RowMapper.class))).thenReturn(rows);
		when(rows.list()).thenReturn(List.of());
	}

	@Configuration(proxyBeanMethods = false)
	@EnableTransactionManagement(proxyTargetClass = true)
	static class Transactions { }
}
