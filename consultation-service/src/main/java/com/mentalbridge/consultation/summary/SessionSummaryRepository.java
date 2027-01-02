package com.mentalbridge.consultation.summary;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class SessionSummaryRepository {

	private final JdbcClient jdbc;

	SessionSummaryRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	Optional<Command> findCommand(UUID specialistId, String idempotencyKey) {
		return jdbc.sql("""
				select id, appointment_id, request_hash from session_summary
				where specialist_account_id=:specialistId and idempotency_key=:key
				""").param("specialistId", specialistId).param("key", idempotencyKey)
				.query((rs, row) -> new Command(rs.getObject("id", UUID.class),
						rs.getObject("appointment_id", UUID.class), rs.getString("request_hash")))
				.optional();
	}

	Optional<AppointmentAuthority> lockSpecialistAppointment(UUID appointmentId, UUID specialistId) {
		return jdbc.sql("""
				select id, user_account_id, specialist_account_id, status, completion_fact_id
				from appointment where id=:appointmentId and specialist_account_id=:specialistId
				for update
				""").param("appointmentId", appointmentId).param("specialistId", specialistId)
				.query((rs, row) -> new AppointmentAuthority(rs.getObject("user_account_id", UUID.class),
						rs.getString("status"), rs.getObject("completion_fact_id", UUID.class)))
				.optional();
	}

	Optional<PreviousSummary> findLatest(UUID appointmentId) {
		return jdbc.sql("""
				select id, summary_version from session_summary
				where appointment_id=:appointmentId order by summary_version desc limit 1
				""").param("appointmentId", appointmentId)
				.query((rs, row) -> new PreviousSummary(rs.getObject("id", UUID.class), rs.getLong("summary_version")))
				.optional();
	}

	void insertSummary(UUID summaryId, UUID appointmentId, UUID userId, UUID specialistId, long version,
			String schemaVersion, String topicsJson, String progressSummary, String noteForUser, boolean followUp,
			UUID amendsId, String idempotencyKey, String requestHash, Instant publishedAt) {
		jdbc.sql("""
				insert into session_summary (
				 id, appointment_id, user_account_id, specialist_account_id, summary_version,
				 schema_version, topics_discussed, progress_summary, specialist_note_for_user,
				 follow_up_suggested, amends_summary_id, idempotency_key, request_hash, published_at
				) values (:id, :appointmentId, :userId, :specialistId, :version,
				 :schemaVersion, cast(:topics as jsonb), :progressSummary, :noteForUser,
				 :followUp, :amendsId, :key, :requestHash, :publishedAt)
				""").param("id", summaryId).param("appointmentId", appointmentId)
				.param("userId", userId).param("specialistId", specialistId)
				.param("version", version).param("schemaVersion", schemaVersion)
				.param("topics", topicsJson)
				.param("progressSummary", progressSummary)
				.param("noteForUser", noteForUser)
				.param("followUp", followUp)
				.param("amendsId", amendsId)
				.param("key", idempotencyKey).param("requestHash", requestHash)
				.param("publishedAt", Timestamp.from(publishedAt)).update();
	}

	void insertNextStep(UUID stepId, UUID summaryId, int ordinal, String type, String title, String details,
			UUID resourceId, String resourceVersion, String reasonCode, UUID userId, Instant now) {
		jdbc.sql("""
				insert into agreed_next_step (
				 id, summary_id, ordinal, step_type, title, details, resource_id, resource_version,
				 resource_proposal_reason_code, created_at
				) values (:id, :summaryId, :ordinal, :type, :title, :details, :resourceId, :resourceVersion,
				 :reasonCode, :now)
				""").param("id", stepId).param("summaryId", summaryId).param("ordinal", ordinal)
				.param("type", type).param("title", title)
				.param("details", details).param("resourceId", resourceId)
				.param("resourceVersion", resourceVersion)
				.param("reasonCode", reasonCode)
				.param("now", Timestamp.from(now)).update();
		jdbc.sql("""
				insert into agreed_next_step_state (next_step_id, user_account_id, updated_at)
				values (:stepId, :userId, :now)
				""").param("stepId", stepId).param("userId", userId)
				.param("now", Timestamp.from(now)).update();
	}

	void insertReuseConsent(UUID summaryId, UUID userId, Instant now) {
		jdbc.sql("""
				insert into session_summary_reuse_consent (summary_id, user_account_id, updated_at)
				values (:summaryId, :userId, :now)
				""").param("summaryId", summaryId).param("userId", userId)
				.param("now", Timestamp.from(now)).update();
	}

	Optional<Consent> lockConsent(UUID summaryId, UUID userId) {
		return jdbc.sql("""
				select c.version, c.approved from session_summary_reuse_consent c
				join session_summary s on s.id=c.summary_id
				where c.summary_id=:summaryId and s.user_account_id=:userId for update
				""").param("summaryId", summaryId).param("userId", userId)
				.query((rs, row) -> new Consent(rs.getLong("version"), rs.getBoolean("approved")))
				.optional();
	}

	void updateConsent(UUID summaryId, boolean approved, Instant now) {
		jdbc.sql("""
				update session_summary_reuse_consent
				set approved=:approved, version=version+1, updated_at=:now,
				    approved_at=case when :approved then cast(:now as timestamptz) else null end,
				    revoked_at=case when :approved then null else cast(:now as timestamptz) end
				where summary_id=:summaryId
				""").param("approved", approved).param("now", Timestamp.from(now))
				.param("summaryId", summaryId).update();
	}

	Optional<StepOwner> lockStepOwner(UUID nextStepId, UUID userId) {
		return jdbc.sql("""
				select s.id as summary_id, st.version
				from agreed_next_step_state st
				join agreed_next_step ns on ns.id=st.next_step_id
				join session_summary s on s.id=ns.summary_id
				where st.next_step_id=:stepId and st.user_account_id=:userId for update
				""").param("stepId", nextStepId).param("userId", userId)
				.query((rs, row) -> new StepOwner(rs.getObject("summary_id", UUID.class), rs.getLong("version")))
				.optional();
	}

	void updateStepState(UUID nextStepId, String state, boolean hidden, Instant now) {
		jdbc.sql("""
				update agreed_next_step_state
				set state=:state, hidden=:hidden, version=version+1, updated_at=:now
				where next_step_id=:stepId
				""").param("state", state).param("hidden", hidden)
				.param("now", Timestamp.from(now)).param("stepId", nextStepId).update();
	}

	Optional<ReuseTarget> findReuseTarget(UUID appointmentId, boolean user, boolean specialist, UUID actorId) {
		return jdbc.sql("""
				select user_account_id, status, scheduled_start_at from appointment
				where id=:appointmentId and ((:userRole and user_account_id=:actorId)
				 or (:specialistRole and specialist_account_id=:actorId))
				""").param("appointmentId", appointmentId).param("userRole", user)
				.param("specialistRole", specialist).param("actorId", actorId)
				.query((rs, row) -> new ReuseTarget(rs.getObject("user_account_id", UUID.class),
						rs.getString("status"), rs.getTimestamp("scheduled_start_at").toInstant()))
				.optional();
	}

	Optional<ReuseTarget> findSpecialistReuseTarget(UUID appointmentId, UUID specialistId) {
		return jdbc.sql("""
				select user_account_id, status, scheduled_start_at from appointment
				where id=:appointmentId and specialist_account_id=:specialistId
				""").param("appointmentId", appointmentId).param("specialistId", specialistId)
				.query((rs, row) -> new ReuseTarget(rs.getObject("user_account_id", UUID.class),
						rs.getString("status"), rs.getTimestamp("scheduled_start_at").toInstant()))
				.optional();
	}

	Optional<ReuseSource> findReuseSource(UUID summaryId) {
		return jdbc.sql("""
				select s.appointment_id, s.user_account_id, s.summary_version, c.approved,
				       source.scheduled_end_at
				from session_summary s
				join session_summary_reuse_consent c on c.summary_id=s.id
				join appointment source on source.id=s.appointment_id
				where s.id=:summaryId
				""").param("summaryId", summaryId)
				.query((rs, row) -> new ReuseSource(rs.getObject("appointment_id", UUID.class),
						rs.getObject("user_account_id", UUID.class), rs.getLong("summary_version"),
						rs.getBoolean("approved"), rs.getTimestamp("scheduled_end_at").toInstant()))
				.optional();
	}

	List<ReusableRow> findReusable(UUID userId, UUID targetAppointmentId, Instant targetStart) {
		return jdbc.sql("""
				select s.id, s.specialist_account_id, source.scheduled_start_at, p.display_name
				from session_summary s
				join session_summary_reuse_consent c on c.summary_id=s.id
				join appointment source on source.id=s.appointment_id
				join specialist_profile p on p.account_id=s.specialist_account_id
				where s.user_account_id=:userId and c.approved
				  and s.appointment_id<>:targetId and source.scheduled_end_at<:targetStart
				  and s.summary_version=(select max(latest.summary_version) from session_summary latest
				                         where latest.appointment_id=s.appointment_id)
				order by source.scheduled_start_at desc
				""").param("userId", userId).param("targetId", targetAppointmentId)
				.param("targetStart", Timestamp.from(targetStart))
				.query((rs, row) -> new ReusableRow(rs.getObject("id", UUID.class),
						rs.getObject("specialist_account_id", UUID.class),
						rs.getTimestamp("scheduled_start_at").toInstant(), rs.getString("display_name")))
				.list();
	}

	Optional<ProposalRow> findProposal(UUID proposalId, UUID actorId) {
		return jdbc.sql("""
				select ns.id, ns.summary_id, ns.resource_id, ns.resource_version,
				       ns.resource_proposal_reason_code, ns.title, ns.details,
				       s.appointment_id, s.user_account_id, s.specialist_account_id,
				       s.summary_version, s.schema_version, s.published_at,
				       a.status, a.completion_fact_id,
				       st.state, st.hidden,
				       (select max(latest.summary_version) from session_summary latest
				        where latest.appointment_id=s.appointment_id) as latest_summary_version
				from agreed_next_step ns
				join session_summary s on s.id=ns.summary_id
				join appointment a on a.id=s.appointment_id
				join agreed_next_step_state st on st.next_step_id=ns.id
				where ns.id=:proposalId and ns.step_type='PLATFORM_RESOURCE'
				  and (s.user_account_id=:actorId or s.specialist_account_id=:actorId)
				""").param("proposalId", proposalId).param("actorId", actorId)
				.query((rs, row) -> new ProposalRow(
						rs.getObject("id", UUID.class), rs.getObject("summary_id", UUID.class),
						rs.getObject("appointment_id", UUID.class), rs.getObject("user_account_id", UUID.class),
						rs.getObject("specialist_account_id", UUID.class), rs.getLong("summary_version"),
						rs.getLong("latest_summary_version"), rs.getString("schema_version"),
						rs.getTimestamp("published_at").toInstant(), rs.getString("status"),
						rs.getObject("completion_fact_id", UUID.class), rs.getObject("resource_id", UUID.class),
						rs.getString("resource_version"), rs.getString("resource_proposal_reason_code"),
						rs.getString("title"), rs.getString("details"), rs.getString("state"),
						rs.getBoolean("hidden")))
				.optional();
	}

	List<UUID> findIdsByAppointment(UUID appointmentId) {
		return jdbc.sql("""
				select id from session_summary where appointment_id=:appointmentId
				order by summary_version desc
				""").param("appointmentId", appointmentId).query(UUID.class).list();
	}

	SummaryRow findSummary(UUID id) {
		return jdbc.sql("""
				select s.*, c.approved, c.version as consent_version, c.updated_at as consent_updated_at
				from session_summary s join session_summary_reuse_consent c on c.summary_id=s.id
				where s.id=:id
				""").param("id", id).query((rs, row) -> new SummaryRow(rs.getObject("id", UUID.class),
						rs.getObject("appointment_id", UUID.class),
						rs.getObject("user_account_id", UUID.class), rs.getObject("specialist_account_id", UUID.class),
						rs.getLong("summary_version"), rs.getString("schema_version"), rs.getString("topics_discussed"),
						rs.getString("progress_summary"), rs.getString("specialist_note_for_user"),
						rs.getBoolean("follow_up_suggested"), rs.getObject("amends_summary_id", UUID.class),
						rs.getTimestamp("published_at").toInstant(), new SessionSummaryResponse.ReuseConsent(
							rs.getBoolean("approved"), rs.getLong("consent_version"),
							rs.getTimestamp("consent_updated_at").toInstant()))).single();
	}

	List<SessionSummaryResponse.AgreedNextStep> findSteps(UUID summaryId, boolean includeUserState) {
		return jdbc.sql("""
				select ns.*, st.state, st.hidden, st.version as state_version, st.updated_at as state_updated_at
				from agreed_next_step ns join agreed_next_step_state st on st.next_step_id=ns.id
				where ns.summary_id=:id order by ns.ordinal
				""").param("id", summaryId).query((rs, row) -> new SessionSummaryResponse.AgreedNextStep(
					rs.getObject("id", UUID.class), AgreedNextStepType.valueOf(rs.getString("step_type")),
					rs.getString("title"), rs.getString("details"), rs.getObject("resource_id", UUID.class),
					rs.getString("resource_version"), rs.getString("resource_proposal_reason_code") == null ? null
							: ResourceProposalReasonCode.valueOf(rs.getString("resource_proposal_reason_code")),
					includeUserState ? AgreedNextStepState.valueOf(rs.getString("state")) : null,
					includeUserState && rs.getBoolean("hidden"), includeUserState ? rs.getLong("state_version") : null,
					includeUserState ? rs.getTimestamp("state_updated_at").toInstant() : null)).list();
	}

	long countAppointmentActor(UUID appointmentId, UUID actorId, boolean user) {
		var column = user ? "user_account_id" : "specialist_account_id";
		return jdbc.sql("select count(*) from appointment where id=:id and " + column + "=:actorId")
				.param("id", appointmentId).param("actorId", actorId).query(Long.class).single();
	}

	record AppointmentAuthority(UUID userId, String status, UUID completionFactId) { }
	record PreviousSummary(UUID id, long version) { }
	record Command(UUID id, UUID appointmentId, String requestHash) { }
	record Consent(long version, boolean approved) { }
	record StepOwner(UUID summaryId, long version) { }
	record ReuseTarget(UUID userId, String status, Instant scheduledStartAt) { }
	record ReuseSource(UUID appointmentId, UUID userId, long version, boolean approved,
			Instant scheduledEndAt) { }
	record ReusableRow(UUID summaryId, UUID specialistId, Instant sessionStartedAt,
			String specialistDisplayName) { }
	record ProposalRow(UUID id, UUID summaryId, UUID appointmentId, UUID userId,
			UUID specialistId, long summaryVersion, long latestSummaryVersion, String schemaVersion,
			Instant proposedAt, String appointmentStatus, UUID completionFactId, UUID resourceId,
			String resourceVersion, String reasonCode, String title, String details, String state,
			boolean hidden) { }
	record SummaryRow(UUID id, UUID appointmentId, UUID userId, UUID specialistId, long version,
			String schemaVersion, String topicsJson, String progressSummary, String noteForUser,
			boolean followUpSuggested, UUID amendsId, Instant publishedAt,
			SessionSummaryResponse.ReuseConsent consent) { }
}
