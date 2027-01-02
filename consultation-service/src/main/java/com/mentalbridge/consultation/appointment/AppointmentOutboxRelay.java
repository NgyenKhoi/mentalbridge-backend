package com.mentalbridge.consultation.appointment;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(prefix = "mentalbridge.consultation.appointment-notifications", name = "relay-enabled", havingValue = "true")
public class AppointmentOutboxRelay {

	private static final Logger LOGGER = LoggerFactory.getLogger(AppointmentOutboxRelay.class);
	private final AppointmentStatusOutbox outbox;
	private final AppointmentNotificationProperties properties;
	private final KafkaTemplate<String, String> kafka;
	private final ObjectMapper mapper;
	private final Clock clock;
	private final TransactionTemplate transactions;

	public AppointmentOutboxRelay(AppointmentStatusOutbox outbox, AppointmentNotificationProperties properties,
			KafkaTemplate<String, String> kafka, ObjectMapper mapper, Clock clock,
			PlatformTransactionManager transactionManager) {
		this.outbox = outbox;
		this.properties = properties;
		this.kafka = kafka;
		this.mapper = mapper;
		this.clock = clock;
		this.transactions = new TransactionTemplate(transactionManager);
	}

	@Scheduled(fixedDelayString = "${mentalbridge.consultation.appointment-notifications.relay-interval}")
	public void publishDue() {
		// One row per claim: a slow broker must not outlast the lease of rows that still wait for their send.
		for (var attempts = 0; attempts < properties.batchSize(); attempts++) {
			var event = transactions.execute(ignored -> claim());
			if (event == null || !publish(event)) return;
		}
	}

	private PendingEvent claim() {
		var now = clock.instant();
		var event = outbox.lockNextDue(now).orElse(null);
		if (event == null) return null;
		outbox.lease(event.id(), event.attempt(), now.plus(properties.sendTimeout()).plusSeconds(5));
		return event;
	}

	private boolean publish(PendingEvent event) {
		try {
			var value = serialize(event);
			kafka.send(properties.topic(), event.appointmentId().toString(), value)
					.get(properties.sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
			outbox.markPublished(event.id(), clock.instant());
			return true;
		}
		catch (Exception exception) {
			var delay = retryDelay(event.attempt());
			outbox.scheduleRetry(event.id(), clock.instant().plus(delay));
			LOGGER.warn("Appointment outbox publish failed messageId={} attempt={}", event.id(), event.attempt());
			return false;
		}
	}

	String serialize(PendingEvent event) throws Exception {
		return mapper.writeValueAsString(new Envelope(event.id(), "consultation.appointment.status-changed",
				event.occurredAt(), "consultation-service", "2.0", event.correlationId(), event.appointmentId(),
				event.version(), mapper.readTree(event.payload())));
	}

	private Duration retryDelay(int attempt) {
		var delay = properties.retryBase().multipliedBy(1L << Math.min(Math.max(attempt - 1, 0), 20));
		return delay.compareTo(properties.retryMaximum()) > 0 ? properties.retryMaximum() : delay;
	}

	record PendingEvent(UUID id, UUID appointmentId, long version, UUID correlationId, String payload,
			java.time.Instant occurredAt, int attempt) {
	}

	record Envelope(UUID messageId, String messageType, java.time.Instant occurredAt, String producer,
			String schemaVersion, UUID correlationId, UUID aggregateId, long aggregateVersion, JsonNode payload) {
	}
}
