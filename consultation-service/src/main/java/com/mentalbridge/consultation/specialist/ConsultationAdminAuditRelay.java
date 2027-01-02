package com.mentalbridge.consultation.specialist;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.mentalbridge.consultation.specialist.ConsultationAdminAuditOutboxRepository.PendingOutboxEvent;

@Component
@ConditionalOnProperty(prefix = "mentalbridge.consultation.admin-audit", name = "relay-enabled", havingValue = "true", matchIfMissing = true)
public class ConsultationAdminAuditRelay {

	private static final Logger LOGGER = LoggerFactory.getLogger(ConsultationAdminAuditRelay.class);

	private final ConsultationAdminAuditOutboxRepository outbox;
	private final ObjectProvider<KafkaTemplate<String, String>> kafkaProvider;
	private final Clock clock;
	private final String topic;
	private final Duration sendTimeout;
	private final int batchSize;
	private final TransactionTemplate transactions;

	public ConsultationAdminAuditRelay(
			ConsultationAdminAuditOutboxRepository outbox,
			ObjectProvider<KafkaTemplate<String, String>> kafkaProvider,
			Clock clock,
			PlatformTransactionManager transactionManager,
			@Value("${mentalbridge.consultation.admin-audit.topic:mentalbridge.admin.audit-event.v1}") String topic,
			@Value("${mentalbridge.consultation.admin-audit.send-timeout:PT5S}") Duration sendTimeout,
			@Value("${mentalbridge.consultation.admin-audit.batch-size:50}") int batchSize) {
		this.outbox = outbox;
		this.kafkaProvider = kafkaProvider;
		this.clock = clock;
		this.topic = topic;
		this.sendTimeout = sendTimeout;
		this.batchSize = batchSize;
		this.transactions = new TransactionTemplate(transactionManager);
	}

	@Scheduled(fixedDelayString = "${mentalbridge.consultation.admin-audit.relay-interval:PT5S}")
	public void publishDue() {
		var kafka = kafkaProvider.getIfAvailable();
		if (kafka == null) {
			LOGGER.debug("Kafka template unavailable for consultation admin audit relay; will retry");
			return;
		}
		// One row per claim: a slow broker must not outlast the lease of rows that still wait for their send.
		for (var attempts = 0; attempts < batchSize; attempts++) {
			var event = transactions.execute(ignored -> claim());
			if (event == null || !publish(kafka, event)) return;
		}
	}

	private PendingOutboxEvent claim() {
		var now = clock.instant();
		var leaseUntil = now.plus(sendTimeout).plusSeconds(5);
		var event = outbox.lockNextDue(now).orElse(null);
		if (event == null) return null;
		outbox.lease(event.id(), event.attempt(), leaseUntil);
		return event;
	}

	private boolean publish(KafkaTemplate<String, String> kafka, PendingOutboxEvent event) {
		try {
			String messageKey = event.targetAccountId() != null ? event.targetAccountId().toString() : event.id().toString();
			kafka.send(topic, messageKey, event.payload()).get(sendTimeout.toMillis(), TimeUnit.MILLISECONDS);
			outbox.markPublished(event.id(), clock.instant());
			LOGGER.info("Published consultation admin audit event from outbox: eventId={}", event.id());
			return true;
		}
		catch (Exception exception) {
			var delay = Duration.ofSeconds(Math.min((long) Math.pow(2, Math.min(event.attempt(), 6)), 300));
			outbox.scheduleRetry(event.id(), clock.instant().plus(delay));
			LOGGER.warn("Failed to publish consultation admin audit event eventId={}, attempt={}, error={}", event.id(), event.attempt(), exception.getMessage());
			return false;
		}
	}
}
