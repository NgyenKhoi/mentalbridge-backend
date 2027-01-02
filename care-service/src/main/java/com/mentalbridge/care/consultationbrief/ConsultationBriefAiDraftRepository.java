package com.mentalbridge.care.consultationbrief;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.care.consultationbrief.ConsultationBriefAiDraftClient.DraftProviderResponse;
import com.mentalbridge.care.consultationbrief.ConsultationBriefAiDraftService.JobView;
import com.mentalbridge.care.consultationbrief.ConsultationBriefService.AiDraftSource;

@Repository
class ConsultationBriefAiDraftRepository {

	private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() { };

	private final JdbcClient jdbc;
	private final ObjectMapper json;

	ConsultationBriefAiDraftRepository(JdbcClient jdbc, ObjectMapper json) {
		this.jdbc = jdbc;
		this.json = json;
	}

	void insertRunning(UUID id, UUID appointmentId, AiDraftSource source, UUID userId, String idempotencyKey,
			String fingerprint, Instant now) {
		jdbc.sql("""
				insert into consultation_brief_ai_draft_job (
				 id,appointment_id,brief_id,user_id,brief_version,support_evaluation_id,idempotency_key,
				 request_fingerprint,source_set_version,status,attempt_count,created_at,updated_at
				) values (:id,:appointmentId,:briefId,:userId,:briefVersion,:evaluationId,:key,
				 :fingerprint,:sourceSet,'RUNNING',0,:now,:now)
				""").param("id", id).param("appointmentId", appointmentId).param("briefId", source.briefId())
				.param("userId", userId).param("briefVersion", source.briefVersion())
				.param("evaluationId", source.supportEvaluationId()).param("key", idempotencyKey)
				.param("fingerprint", fingerprint).param("sourceSet", ConsultationBriefAiDraftService.SOURCE_SET_VERSION)
				.param("now", Timestamp.from(now)).update();
	}

	Optional<UUID> findOwner(UUID id, UUID appointmentId) {
		return jdbc.sql("select user_id from consultation_brief_ai_draft_job where id=:id and appointment_id=:appointmentId")
				.param("id", id).param("appointmentId", appointmentId).query(UUID.class).optional();
	}

	void failIfStalled(UUID id, Instant now, Instant stalledBefore) {
		jdbc.sql("""
				update consultation_brief_ai_draft_job set status='FAILED',terminal_reason='PROVIDER_UNAVAILABLE',
				 completed_at=:now,updated_at=:now
				where id=:id and status='RUNNING' and updated_at<:stalledBefore
				""").param("now", Timestamp.from(now)).param("id", id)
				.param("stalledBefore", Timestamp.from(stalledBefore)).update();
	}

	JobView find(UUID id) {
		return jdbc.sql("""
				select id,appointment_id,brief_id,brief_version,support_evaluation_id,source_set_version,status,
				 attempt_count,terminal_reason,suggested_current_situation,suggested_user_goals::text,
				 consent_policy_version,service_plan,entitlement_source,entitlement_policy_version,
				 entitlement_version,routing_policy_version,provider_approval_version,provider,model,
				 prompt_version,schema_version,created_at,updated_at,completed_at
				from consultation_brief_ai_draft_job where id=:id
				""").param("id", id).query((rs, row) -> new JobView(rs.getObject("id", UUID.class),
				rs.getObject("appointment_id", UUID.class), rs.getObject("brief_id", UUID.class),
				rs.getLong("brief_version"), rs.getObject("support_evaluation_id", UUID.class),
				rs.getString("source_set_version"), rs.getString("status"), rs.getInt("attempt_count"),
				rs.getString("terminal_reason"), rs.getString("suggested_current_situation"),
				rs.getString("suggested_user_goals") == null ? null : decode(rs.getString("suggested_user_goals")),
				rs.getString("consent_policy_version"), rs.getString("service_plan"),
				rs.getString("entitlement_source"), rs.getString("entitlement_policy_version"),
				(Long) rs.getObject("entitlement_version"), rs.getString("routing_policy_version"),
				rs.getString("provider_approval_version"), rs.getString("provider"), rs.getString("model"),
				rs.getString("prompt_version"), (Integer) rs.getObject("schema_version"),
				rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant(),
				rs.getTimestamp("completed_at") == null ? null : rs.getTimestamp("completed_at").toInstant())).single();
	}

	JobRow findByKey(UUID userId, String key) {
		return jdbc.sql("select id,request_fingerprint from consultation_brief_ai_draft_job where user_id=:userId and idempotency_key=:key")
				.param("userId", userId).param("key", key)
				.query((rs, row) -> new JobRow(rs.getObject("id", UUID.class), rs.getString("request_fingerprint")))
				.optional().orElse(null);
	}

	boolean markAttempt(UUID id, int attempt, Instant now) {
		return jdbc.sql("update consultation_brief_ai_draft_job set attempt_count=:attempt,updated_at=:now where id=:id and status='RUNNING'")
				.param("attempt", attempt).param("now", Timestamp.from(now)).param("id", id).update() == 1;
	}

	void complete(UUID id, DraftProviderResponse result, Instant now) {
		jdbc.sql("""
				update consultation_brief_ai_draft_job set status='SUCCEEDED',terminal_reason=null,
				 suggested_current_situation=:situation,suggested_user_goals=cast(:goals as jsonb),
				 consent_policy_version=:consentPolicy,service_plan=:servicePlan,
				 entitlement_source=:entitlementSource,entitlement_policy_version=:entitlementPolicy,
				 entitlement_version=:entitlementVersion,routing_policy_version=:routingPolicy,
				 provider_approval_version=:providerApproval,provider=:provider,model=:model,
				 prompt_version=:promptVersion,schema_version=:schemaVersion,completed_at=:now,updated_at=:now
				where id=:id and status='RUNNING'
				""").param("situation", result.currentSituation()).param("goals", encode(result.userGoals()))
				.param("consentPolicy", result.consentPolicyVersion()).param("servicePlan", result.servicePlan())
				.param("entitlementSource", result.entitlementSource())
				.param("entitlementPolicy", result.entitlementPolicyVersion())
				.param("entitlementVersion", result.entitlementVersion())
				.param("routingPolicy", result.routingPolicyVersion())
				.param("providerApproval", result.providerApprovalVersion()).param("provider", result.provider())
				.param("model", result.model()).param("promptVersion", result.promptVersion())
				.param("schemaVersion", result.schemaVersion()).param("now", Timestamp.from(now))
				.param("id", id).update();
	}

	void failRunning(UUID id, String reason, Instant now) {
		jdbc.sql("""
				update consultation_brief_ai_draft_job set status='FAILED',terminal_reason=:reason,
				 suggested_current_situation=null,suggested_user_goals=null,completed_at=:now,updated_at=:now
				where id=:id and status='RUNNING'
				""").param("reason", reason).param("now", Timestamp.from(now)).param("id", id).update();
	}

	void failForDeletedBrief(UUID briefId, Instant now) {
		jdbc.sql("""
				update consultation_brief_ai_draft_job set status='FAILED',terminal_reason='SOURCE_DELETED',
				 suggested_current_situation=null,suggested_user_goals=null,completed_at=:now,updated_at=:now
				where brief_id=:briefId and status<>'FAILED'
				""").param("now", Timestamp.from(now)).param("briefId", briefId).update();
	}

	private List<String> decode(String value) {
		try { return json.readValue(value, STRING_LIST); }
		catch (JsonProcessingException exception) { throw new IllegalStateException("Stored AI draft goals are invalid", exception); }
	}

	private String encode(Object value) {
		try { return json.writeValueAsString(value); }
		catch (JsonProcessingException exception) { throw new IllegalStateException("Could not encode AI draft", exception); }
	}

	record JobRow(UUID id, String requestFingerprint) { }
}
