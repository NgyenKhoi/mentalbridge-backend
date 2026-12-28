package com.mentalbridge.consultation.specialist;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.consultation.shared.ApiException;

class AccountLifecycleRetryTests {

	private static final TopicPartition PARTITION = new TopicPartition("mentalbridge.identity.account-lifecycle.v1", 0);

	private final SpecialistAccountLifecycleService lifecycle = mock(SpecialistAccountLifecycleService.class);
	private final AccountLifecycleConsumer listener = new AccountLifecycleConsumer(lifecycle, new ObjectMapper());
	private final DefaultErrorHandler errors = new AccountLifecycleKafkaConfiguration()
			.accountLifecycleErrorHandler(new ObjectMapper());
	private final Consumer<?, ?> kafka = mock(Consumer.class);

	@ParameterizedTest
	@MethodSource("databaseOutages")
	void databaseOutageKeepsTheDisabledEventUntilItSucceeds(RuntimeException outage) {
		doThrow(outage).when(lifecycle).handleAccountStateChanged(any(), any(), any(), any(), any());
		var message = disabledEvent(UUID.randomUUID());

		for (var attempt = 1; attempt <= 12; attempt++) {
			assertThatThrownBy(() -> deliver(message)).as("attempt %d", attempt).hasMessageContaining("not yet recovered");
		}

		verify(kafka, times(12)).seek(PARTITION, 7L);
	}

	static List<RuntimeException> databaseOutages() {
		return List.of(new DataAccessResourceFailureException("database unavailable"),
				new CannotAcquireLockException("lock timeout"),
				new CannotCreateTransactionException("no connection"),
				new TransactionSystemException("commit failed", new SQLException("connection lost", "08006")));
	}

	@Test
	@SuppressWarnings("unchecked")
	void permanentFailureLeavesThePartitionAfterBoundedAttempts() {
		doThrow(new ApiException(HttpStatus.CONFLICT, "ACCOUNT_SUSPENSION_CREDIT_CONFLICT", "credit conflict"))
				.when(lifecycle).handleAccountStateChanged(any(), any(), any(), any(), any());
		var messageId = UUID.randomUUID();
		var record = new ConsumerRecord<Object, Object>(PARTITION.topic(), 0, 7L, "key", disabledEvent(messageId));
		var due = new AtomicBoolean(true);
		var broker = (Consumer<Object, Object>) kafka;
		doAnswer(call -> {
			call.getArgument(1, ConsumerRebalanceListener.class).onPartitionsAssigned(List.of(PARTITION));
			return null;
		}).when(broker).subscribe(anyCollection(), any(ConsumerRebalanceListener.class));
		doAnswer(call -> {
			due.set(true);
			return null;
		}).when(broker).seek(PARTITION, 7L);
		when(broker.poll(any(Duration.class))).thenAnswer(call -> {
			if (due.getAndSet(false)) return new ConsumerRecords<>(Map.of(PARTITION, List.of(record)), Map.of());
			Thread.sleep(20);
			return ConsumerRecords.empty();
		});
		var consumers = mock(ConsumerFactory.class);
		when(consumers.getConfigurationProperties()).thenReturn(Map.of("group.id", "lifecycle-test"));
		when(consumers.createConsumer(any(), any(), any(), any())).thenReturn(broker);

		var log = capture(AccountLifecycleKafkaConfiguration.class, () -> new ApplicationContextRunner()
				.withConfiguration(AutoConfigurations.of(KafkaAutoConfiguration.class))
				.withUserConfiguration(AccountLifecycleKafkaConfiguration.class)
				.withPropertyValues("mentalbridge.consultation.account-lifecycle.enabled=true")
				.withBean(ObjectMapper.class)
				.withBean(ConsumerFactory.class, () -> consumers)
				.withBean(AccountLifecycleConsumer.class, () -> listener)
				.run(started -> {
					assertThat(started).hasNotFailed();
					verify(broker, timeout(20_000)).commitSync(
							argThat((Map<TopicPartition, OffsetAndMetadata> offsets) -> offsets.get(PARTITION).offset() == 8L),
							any(Duration.class));
				}));

		verify(lifecycle, times(5)).handleAccountStateChanged(any(), any(), any(), any(), any());
		assertThat(log).singleElement().satisfies(event -> {
			assertThat(event.getLevel()).isEqualTo(Level.ERROR);
			assertThat(event.getFormattedMessage()).contains(messageId.toString(), "ACCOUNT_SUSPENSION_CREDIT_CONFLICT")
					.doesNotContain("POLICY_VIOLATION", "accountId");
		});
	}

	@ParameterizedTest
	@ValueSource(strings = { "{not json",
			"{\"messageType\":\"identity.account.state-changed\",\"payload\":{\"accountId\":\"not-a-uuid\"}}",
			"{\"messageType\":\"identity.account.state-changed\",\"occurredAt\":\"yesterday\",\"payload\":{}}" })
	void malformedEventIsSkippedOnTheFirstAttempt(String message) {
		deliver(message);

		verify(kafka, times(0)).seek(PARTITION, 7L);
		verifyNoInteractions(lifecycle);
	}

	@Test
	void failureLogNamesTheMessageWithoutItsContent() {
		doThrow(new DataAccessResourceFailureException("database unavailable"))
				.when(lifecycle).handleAccountStateChanged(any(), any(), any(), any(), any());
		var messageId = UUID.randomUUID();
		var log = capture(AccountLifecycleConsumer.class, () -> catchThrowableOfType(RuntimeException.class,
				() -> listener.onMessage(disabledEvent(messageId))));

		assertThat(log).singleElement().satisfies(event -> assertThat(event.getFormattedMessage())
				.contains(messageId.toString()).doesNotContain("POLICY_VIOLATION", "accountId"));
	}

	private static List<ILoggingEvent> capture(Class<?> source, Runnable action) {
		var logger = (Logger) LoggerFactory.getLogger(source);
		var events = new ListAppender<ILoggingEvent>();
		events.start();
		logger.addAppender(events);
		try {
			action.run();
		}
		finally {
			logger.detachAppender(events);
		}
		return events.list;
	}

	private void deliver(String message) {
		try {
			listener.onMessage(message);
		}
		catch (Exception exception) {
			errors.handleRemaining(new ListenerExecutionFailedException("listener failed", exception),
					List.of(new ConsumerRecord<>(PARTITION.topic(), PARTITION.partition(), 7L, "key", message)),
					kafka, mock(MessageListenerContainer.class));
		}
	}

	private static String disabledEvent(UUID messageId) {
		return """
				{"messageId":"%s","messageType":"identity.account.state-changed","occurredAt":"2026-10-02T10:00:00Z",
				 "payload":{"accountId":"%s","status":"DISABLED","role":"SPECIALIST","reasonCode":"POLICY_VIOLATION"}}
				""".formatted(messageId, UUID.randomUUID());
	}
}
