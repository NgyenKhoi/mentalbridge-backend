package com.mentalbridge.consultation.specialist;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.List;
import java.util.UUID;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.listener.MessageListenerContainer;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.fasterxml.jackson.databind.ObjectMapper;

class AccountLifecycleRetryTests {

	private static final TopicPartition PARTITION = new TopicPartition("mentalbridge.identity.account-lifecycle.v1", 0);

	private final SpecialistAccountLifecycleService lifecycle = mock(SpecialistAccountLifecycleService.class);
	private final AccountLifecycleConsumer listener = new AccountLifecycleConsumer(lifecycle, new ObjectMapper());
	private final DefaultErrorHandler errors = new AccountLifecycleKafkaConfiguration().accountLifecycleErrorHandler();
	private final Consumer<?, ?> kafka = mock(Consumer.class);

	@Test
	void databaseOutageKeepsTheDisabledEventUntilItSucceeds() {
		doThrow(new DataAccessResourceFailureException("database unavailable"))
				.when(lifecycle).handleAccountStateChanged(any(), any(), any(), any(), any());
		var message = disabledEvent(UUID.randomUUID());

		for (var attempt = 1; attempt <= 12; attempt++) {
			assertThatThrownBy(() -> deliver(message)).as("attempt %d", attempt).hasMessageContaining("not yet recovered");
		}

		verify(kafka, times(12)).seek(PARTITION, 7L);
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
		var logger = (Logger) LoggerFactory.getLogger(AccountLifecycleConsumer.class);
		var events = new ListAppender<ILoggingEvent>();
		events.start();
		logger.addAppender(events);
		try {
			catchThrowableOfType(RuntimeException.class, () -> listener.onMessage(disabledEvent(messageId)));
		}
		finally {
			logger.detachAppender(events);
		}

		assertThat(events.list).singleElement().satisfies(event -> assertThat(event.getFormattedMessage())
				.contains(messageId.toString()).doesNotContain("POLICY_VIOLATION", "accountId"));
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
