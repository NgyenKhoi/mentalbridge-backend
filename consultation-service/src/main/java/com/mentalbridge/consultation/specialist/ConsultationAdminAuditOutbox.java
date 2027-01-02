package com.mentalbridge.consultation.specialist;

import java.time.Clock;

import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

@Service
public class ConsultationAdminAuditOutbox {

	private final ConsultationAdminAuditOutboxRepository outbox;
	private final ObjectMapper mapper;
	private final Clock clock;

	public ConsultationAdminAuditOutbox(ConsultationAdminAuditOutboxRepository outbox, ObjectMapper mapper, Clock clock) {
		this.outbox = outbox;
		this.mapper = mapper;
		this.clock = clock;
	}

	public void record(String deduplicationKey, ConsultationAdminAuditEvent event) {
		String payloadJson;
		try {
			payloadJson = mapper.writeValueAsString(event);
		}
		catch (JsonProcessingException e) {
			throw new IllegalStateException("Failed to serialize consultation admin audit event", e);
		}

		outbox.insertIfAbsent(deduplicationKey, event, payloadJson, clock.instant());
	}
}
