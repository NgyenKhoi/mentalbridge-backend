package com.mentalbridge.care.consultationbrief;

import java.sql.ResultSet;
import java.sql.SQLException;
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
import com.mentalbridge.care.consultationbrief.ConsultationBriefService.SaveDraftCommand;
import com.mentalbridge.care.consultationbrief.ConsultationBriefService.ScreeningContext;
import com.mentalbridge.care.consultationbrief.ConsultationBriefService.SpecialistBriefView;

@Repository
class ConsultationBriefRepository {

	private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() { };
	private static final TypeReference<List<ScreeningContext>> SCREENING_LIST = new TypeReference<>() { };

	private final JdbcClient jdbc;
	private final ObjectMapper json;

	ConsultationBriefRepository(JdbcClient jdbc, ObjectMapper json) {
		this.jdbc = jdbc;
		this.json = json;
	}

	void insertDraft(UUID id, AppointmentContext context, UUID userId, SaveDraftCommand command, Instant now) {
		jdbc.sql("""
				insert into consultation_brief (
				 id,appointment_id,user_id,specialist_id,appointment_start_at,appointment_end_at,
				 appointment_version,status,current_situation,support_evaluation_id,user_goals,
				 version,created_at,updated_at
				) values (:id,:appointmentId,:userId,:specialistId,:startAt,:endAt,:appointmentVersion,
				 'DRAFT',:situation,:evaluationId,cast(:goals as jsonb),0,:now,:now)
				""").param("id", id).param("appointmentId", context.appointmentId())
				.param("userId", userId).param("specialistId", context.specialistAccountId())
				.param("startAt", Timestamp.from(context.scheduledStartAt()))
				.param("endAt", Timestamp.from(context.scheduledEndAt()))
				.param("appointmentVersion", context.version()).param("situation", command.currentSituation().trim())
				.param("evaluationId", command.supportEvaluationId()).param("goals", encode(command.userGoals()))
				.param("now", Timestamp.from(now)).update();
	}

	int updateDraft(UUID id, long version, AppointmentContext context, SaveDraftCommand command, Instant now) {
		return jdbc.sql("""
				update consultation_brief set specialist_id=:specialistId,appointment_start_at=:startAt,
				 appointment_end_at=:endAt,appointment_version=:appointmentVersion,status='DRAFT',
				 current_situation=:situation,support_evaluation_id=:evaluationId,
				 user_goals=cast(:goals as jsonb),version=version+1,updated_at=:now
				where id=:id and version=:version
				""").param("specialistId", context.specialistAccountId())
				.param("startAt", Timestamp.from(context.scheduledStartAt()))
				.param("endAt", Timestamp.from(context.scheduledEndAt()))
				.param("appointmentVersion", context.version()).param("situation", command.currentSituation().trim())
				.param("evaluationId", command.supportEvaluationId()).param("goals", encode(command.userGoals()))
				.param("now", Timestamp.from(now)).param("id", id).param("version", version).update();
	}

	void revokeGrant(UUID grantId, Instant now) {
		jdbc.sql("update consultation_brief_grant set status='REVOKED',revoked_at=:now,version=version+1 where id=:id")
				.param("now", Timestamp.from(now)).param("id", grantId).update();
	}

	void insertSnapshot(UUID id, BriefRow brief, long snapshotVersion, AppointmentContext context, UUID userId,
			List<ScreeningContext> screening, Instant now) {
		jdbc.sql("""
				insert into consultation_brief_snapshot (
				 id,brief_id,snapshot_version,appointment_id,user_id,specialist_id,current_situation,
				 support_evaluation_id,screening_context,user_goals,created_at
				) values (:id,:briefId,:snapshotVersion,:appointmentId,:userId,:specialistId,:situation,
				 :evaluationId,cast(:screening as jsonb),cast(:goals as jsonb),:now)
				""").param("id", id).param("briefId", brief.id()).param("snapshotVersion", snapshotVersion)
				.param("appointmentId", context.appointmentId()).param("userId", userId)
				.param("specialistId", context.specialistAccountId()).param("situation", brief.currentSituation())
				.param("evaluationId", brief.supportEvaluationId()).param("screening", encode(screening))
				.param("goals", encode(brief.userGoals())).param("now", Timestamp.from(now)).update();
	}

	void insertGrant(UUID id, UUID briefId, UUID snapshotId, AppointmentContext context, UUID userId,
			Instant accessStart, Instant accessEnd, Instant now) {
		jdbc.sql("""
				insert into consultation_brief_grant (
				 id,brief_id,snapshot_id,appointment_id,user_id,specialist_id,purpose,status,
				 access_start_at,access_end_at,approved_at,version
				) values (:id,:briefId,:snapshotId,:appointmentId,:userId,:specialistId,
				 'APPOINTMENT_PREPARATION','ACTIVE',:accessStart,:accessEnd,:now,0)
				""").param("id", id).param("briefId", briefId).param("snapshotId", snapshotId)
				.param("appointmentId", context.appointmentId()).param("userId", userId)
				.param("specialistId", context.specialistAccountId())
				.param("accessStart", Timestamp.from(accessStart))
				.param("accessEnd", Timestamp.from(accessEnd))
				.param("now", Timestamp.from(now)).update();
	}

	void markApproved(UUID id, long version, long nextVersion, AppointmentContext context, Instant now) {
		jdbc.sql("""
				update consultation_brief set status='APPROVED',specialist_id=:specialistId,
				 appointment_start_at=:startAt,appointment_end_at=:endAt,appointment_version=:appointmentVersion,
				 version=:nextVersion,updated_at=:now where id=:id and version=:version
				""").param("specialistId", context.specialistAccountId())
				.param("startAt", Timestamp.from(context.scheduledStartAt()))
				.param("endAt", Timestamp.from(context.scheduledEndAt()))
				.param("appointmentVersion", context.version()).param("nextVersion", nextVersion)
				.param("now", Timestamp.from(now)).param("id", id).param("version", version).update();
	}

	void bumpVersion(UUID id, long version, Instant now) {
		jdbc.sql("update consultation_brief set version=version+1,updated_at=:now where id=:id and version=:version")
				.param("now", Timestamp.from(now)).param("id", id).param("version", version).update();
	}

	void markDeleted(UUID id, long version, Instant now) {
		jdbc.sql("""
				update consultation_brief set status='DELETED',current_situation=null,support_evaluation_id=null,
				 user_goals=null,deleted_at=:now,updated_at=:now,version=version+1
				where id=:id and version=:version
				""").param("now", Timestamp.from(now)).param("id", id).param("version", version).update();
	}

	void clearSnapshots(UUID briefId, Instant now) {
		jdbc.sql("""
				update consultation_brief_snapshot set current_situation=null,support_evaluation_id=null,
				 screening_context=null,user_goals=null,deleted_at=:now
				where brief_id=:briefId and deleted_at is null
				""").param("now", Timestamp.from(now)).param("briefId", briefId).update();
	}

	Optional<UUID> findLiveId(UUID appointmentId, UUID userId) {
		return jdbc.sql("""
				select id from consultation_brief where appointment_id=:appointmentId and user_id=:userId and status<>'DELETED'
				""").param("appointmentId", appointmentId).param("userId", userId).query(UUID.class).optional();
	}

	BriefRow findLive(UUID briefId) {
		return jdbc.sql("""
				select id,appointment_id,status,current_situation,support_evaluation_id,user_goals::text,
				 version,updated_at from consultation_brief where id=:id and status<>'DELETED'
				""").param("id", briefId).query((rs, row) -> new BriefRow(rs.getObject("id", UUID.class),
					rs.getObject("appointment_id", UUID.class), rs.getString("status"), rs.getString("current_situation"),
					rs.getObject("support_evaluation_id", UUID.class), decode(rs.getString("user_goals"), STRING_LIST),
					rs.getLong("version"), rs.getTimestamp("updated_at").toInstant())).single();
	}

	Optional<List<ScreeningContext>> findSnapshotScreening(UUID snapshotId) {
		return jdbc.sql("select screening_context::text from consultation_brief_snapshot where id=:id")
				.param("id", snapshotId).query(String.class).optional()
				.map(stored -> decode(stored, SCREENING_LIST));
	}

	Optional<SnapshotRow> findLiveSnapshot(GrantRow grant) {
		return jdbc.sql("""
				select s.id,s.appointment_id,s.user_id,s.current_situation,s.support_evaluation_id,
				 s.screening_context::text,s.user_goals::text,s.snapshot_version,s.created_at
				from consultation_brief_snapshot s
				join consultation_brief b on b.id=s.brief_id and b.status<>'DELETED'
				where s.id=:id and s.deleted_at is null
				""").param("id", grant.snapshotId()).query((rs, row) -> new SnapshotRow(
					rs.getObject("user_id", UUID.class), new SpecialistBriefView(
					rs.getObject("id", UUID.class), rs.getObject("appointment_id", UUID.class),
					rs.getString("current_situation"), rs.getObject("support_evaluation_id", UUID.class),
					decode(rs.getString("screening_context"), SCREENING_LIST),
					decode(rs.getString("user_goals"), STRING_LIST), rs.getLong("snapshot_version"),
					rs.getTimestamp("created_at").toInstant(), grant.accessStartAt(), grant.accessEndAt(),
					"CONSULTATION_BRIEF"))).optional();
	}

	BriefRow findByAppointmentForUpdate(UUID appointmentId) {
		return jdbc.sql("""
				select id,appointment_id,user_id,status,current_situation,support_evaluation_id,user_goals::text,
				 version,updated_at from consultation_brief where appointment_id=:appointmentId for update
				""").param("appointmentId", appointmentId).query((rs, row) -> new BriefRow(
					rs.getObject("id", UUID.class), rs.getObject("appointment_id", UUID.class), rs.getString("status"),
					rs.getString("current_situation"), rs.getObject("support_evaluation_id", UUID.class),
					decode(rs.getString("user_goals"), STRING_LIST), rs.getLong("version"),
					rs.getTimestamp("updated_at").toInstant())).optional().orElse(null);
	}

	UUID findUserId(UUID briefId) {
		return jdbc.sql("select user_id from consultation_brief where id=:id").param("id", briefId)
				.query(UUID.class).single();
	}

	Optional<SourceState> findSourceStateForUpdate(UUID briefId) {
		return jdbc.sql("select status,version from consultation_brief where id=:id for update")
				.param("id", briefId).query((rs, row) -> new SourceState(rs.getString("status"),
					rs.getLong("version"))).optional();
	}

	GrantRow findActiveGrantForUpdate(UUID briefId) {
		return jdbc.sql("""
				select id,snapshot_id,status,access_start_at,access_end_at from consultation_brief_grant
				where brief_id=:briefId and status='ACTIVE' for update
				""").param("briefId", briefId).query(this::grant).optional().orElse(null);
	}

	GrantRow findLatestGrant(UUID briefId) {
		return jdbc.sql("""
				select id,snapshot_id,status,access_start_at,access_end_at from consultation_brief_grant
				where brief_id=:briefId order by approved_at desc,id desc limit 1
				""").param("briefId", briefId).query(this::grant).optional().orElse(null);
	}

	GrantRow findLatestGrantForAppointmentForUpdate(UUID appointmentId, UUID specialistId) {
		return jdbc.sql("""
				select id,snapshot_id,status,access_start_at,access_end_at from consultation_brief_grant
				where appointment_id=:appointmentId and specialist_id=:specialistId
				order by approved_at desc,id desc limit 1 for update
				""").param("appointmentId", appointmentId).param("specialistId", specialistId)
				.query(this::grant).optional().orElse(null);
	}

	boolean matchesApprovedAppointment(UUID grantId, AppointmentContext context) {
		return jdbc.sql("""
				select exists (
				 select 1 from consultation_brief_grant g
				 join consultation_brief b on b.id=g.brief_id
				 where g.id=:grantId and g.appointment_id=:appointmentId
				   and g.user_id=:userId and g.specialist_id=:specialistId
				   and b.appointment_start_at=:startAt and b.appointment_end_at=:endAt
				)
				""").param("grantId", grantId).param("appointmentId", context.appointmentId())
				.param("userId", context.userAccountId()).param("specialistId", context.specialistAccountId())
				.param("startAt", Timestamp.from(context.scheduledStartAt()))
				.param("endAt", Timestamp.from(context.scheduledEndAt())).query(Boolean.class).single();
	}

	AccessRow findContinuityAccess(UUID appointmentId, UUID userId, UUID specialistId) {
		return jdbc.sql("""
				select g.id,g.status,g.access_start_at,g.access_end_at,s.snapshot_version,
				       b.status as brief_status,b.appointment_start_at,b.appointment_end_at,
				       s.deleted_at
				from consultation_brief b
				left join consultation_brief_grant g on g.brief_id=b.id
				left join consultation_brief_snapshot s on s.id=g.snapshot_id
				where b.appointment_id=:appointmentId and b.user_id=:userId and b.specialist_id=:specialistId
				order by g.approved_at desc nulls last,g.id desc limit 1
				""").param("appointmentId", appointmentId)
				.param("userId", userId).param("specialistId", specialistId)
				.query((rs, row) -> new AccessRow(rs.getObject("id", UUID.class), rs.getString("status"),
						rs.getTimestamp("access_start_at") == null ? null : rs.getTimestamp("access_start_at").toInstant(),
						rs.getTimestamp("access_end_at") == null ? null : rs.getTimestamp("access_end_at").toInstant(),
						rs.getObject("snapshot_version") == null ? null : rs.getLong("snapshot_version"),
						rs.getString("brief_status"), rs.getTimestamp("appointment_start_at").toInstant(),
						rs.getTimestamp("appointment_end_at").toInstant(),
						rs.getTimestamp("deleted_at") == null ? null : rs.getTimestamp("deleted_at").toInstant()))
				.optional().orElse(null);
	}

	void insertAudit(UUID appointmentId, UUID grantId, UUID actorId, String actorType, String action,
			String outcome, String reason, UUID correlationId, Instant now) {
		jdbc.sql("""
				insert into consultation_brief_audit (
				 id,appointment_id,grant_id,actor_id,actor_type,action,outcome,reason_code,correlation_id,occurred_at
				) values (:id,:appointmentId,:grantId,:actorId,:actorType,:action,:outcome,:reason,:correlationId,:now)
				""").param("id", UUID.randomUUID()).param("appointmentId", appointmentId).param("grantId", grantId)
				.param("actorId", actorId).param("actorType", actorType).param("action", action)
				.param("outcome", outcome).param("reason", reason).param("correlationId", correlationId)
				.param("now", Timestamp.from(now)).update();
	}

	void insertSpecialistReadAudit(UUID appointmentId, UUID grantId, UUID specialistId, UUID correlationId,
			String reason, Instant now) {
		jdbc.sql("""
				insert into consultation_brief_audit (
				 id,appointment_id,grant_id,actor_id,actor_type,action,outcome,reason_code,correlation_id,occurred_at
				) values (:id,:appointmentId,:grantId,:actorId,'SPECIALIST','READ','ALLOWED',:reason,:correlationId,:now)
				""").param("id", UUID.randomUUID()).param("appointmentId", appointmentId)
				.param("grantId", grantId).param("actorId", specialistId).param("reason", reason)
				.param("correlationId", correlationId).param("now", Timestamp.from(now)).update();
	}

	private GrantRow grant(ResultSet rs, int row) throws SQLException {
		return new GrantRow(rs.getObject("id", UUID.class), rs.getObject("snapshot_id", UUID.class),
				rs.getString("status"), rs.getTimestamp("access_start_at").toInstant(),
				rs.getTimestamp("access_end_at").toInstant());
	}

	private String encode(Object value) {
		try { return json.writeValueAsString(value); }
		catch (JsonProcessingException exception) { throw new IllegalStateException("Could not encode consultation brief", exception); }
	}

	private <T> T decode(String value, TypeReference<T> type) {
		try { return json.readValue(value, type); }
		catch (JsonProcessingException exception) { throw new IllegalStateException("Stored consultation brief is invalid", exception); }
	}

	record BriefRow(UUID id, UUID appointmentId, String status, String currentSituation,
			UUID supportEvaluationId, List<String> userGoals, long version, Instant updatedAt) { }
	record GrantRow(UUID id, UUID snapshotId, String status, Instant accessStartAt, Instant accessEndAt) { }
	record SnapshotRow(UUID userId, SpecialistBriefView view) { }
	record SourceState(String status, long version) { }
	record AccessRow(UUID grantId, String grantStatus, Instant accessStartAt, Instant accessEndAt,
			Long snapshotVersion, String briefStatus, Instant appointmentStartAt, Instant appointmentEndAt,
			Instant deletedAt) { }
}
