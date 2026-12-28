package com.mentalbridge.consultation.specialist;

import java.sql.SQLException;
import java.time.format.DateTimeParseException;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.util.backoff.FixedBackOff;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.consultation.shared.ApiException;

@Configuration
@ConditionalOnProperty(prefix = "mentalbridge.consultation.account-lifecycle", name = "enabled", havingValue = "true")
public class AccountLifecycleKafkaConfiguration {

	private static final Logger LOGGER = LoggerFactory.getLogger(AccountLifecycleKafkaConfiguration.class);
	private static final long RETRY_INTERVAL_MILLIS = 1_000;
	private static final long PERMANENT_FAILURE_RETRIES = 4;

	@Bean
	public DefaultErrorHandler accountLifecycleErrorHandler(ObjectMapper objectMapper) {
		var errorHandler = new DefaultErrorHandler((record, exception) -> LOGGER.error(
				"Account lifecycle message skipped messageId={} error={} partition={} offset={}",
				messageId(objectMapper, record), errorCode(exception), record.partition(), record.offset()),
				new FixedBackOff(RETRY_INTERVAL_MILLIS, PERMANENT_FAILURE_RETRIES));
		errorHandler.setBackOffFunction((record, exception) -> databaseUnavailable(exception)
				? new FixedBackOff(RETRY_INTERVAL_MILLIS, FixedBackOff.UNLIMITED_ATTEMPTS) : null);
		errorHandler.addNotRetryableExceptions(IllegalArgumentException.class, JsonProcessingException.class,
				DateTimeParseException.class);
		return errorHandler;
	}

	private static boolean databaseUnavailable(Throwable exception) {
		for (var cause = exception; cause != null; cause = cause.getCause()) {
			if (cause instanceof TransientDataAccessException || cause instanceof DataAccessResourceFailureException
					|| cause instanceof CannotCreateTransactionException) return true;
			// SQLSTATE class 08 is a connection failure; a commit reports it without a Spring translation.
			if (cause instanceof SQLException sql && sql.getSQLState() != null && sql.getSQLState().startsWith("08")) return true;
		}
		return false;
	}

	private static String errorCode(Throwable exception) {
		var cause = exception;
		while (cause.getCause() != null && !(cause instanceof ApiException)) cause = cause.getCause();
		return cause instanceof ApiException api ? api.code() : cause.getClass().getSimpleName();
	}

	private static String messageId(ObjectMapper objectMapper, ConsumerRecord<?, ?> record) {
		try {
			return objectMapper.readTree(String.valueOf(record.value())).path("messageId").asText();
		}
		catch (JsonProcessingException exception) {
			return "unreadable";
		}
	}
}
