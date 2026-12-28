package com.mentalbridge.consultation.specialist;

import java.time.format.DateTimeParseException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

import com.fasterxml.jackson.core.JsonProcessingException;

@Configuration
@ConditionalOnProperty(prefix = "mentalbridge.consultation.account-lifecycle", name = "enabled", havingValue = "true")
public class AccountLifecycleKafkaConfiguration {

	private static final Logger LOGGER = LoggerFactory.getLogger(AccountLifecycleKafkaConfiguration.class);
	private static final long RETRY_INTERVAL_MILLIS = 1_000;

	@Bean
	public DefaultErrorHandler accountLifecycleErrorHandler() {
		var errorHandler = new DefaultErrorHandler((record, exception) -> LOGGER.error(
				"Malformed account lifecycle message skipped at topic {} partition {} offset {}",
				record.topic(), record.partition(), record.offset()),
				new FixedBackOff(RETRY_INTERVAL_MILLIS, FixedBackOff.UNLIMITED_ATTEMPTS));
		errorHandler.addNotRetryableExceptions(IllegalArgumentException.class, JsonProcessingException.class,
				DateTimeParseException.class);
		return errorHandler;
	}
}
