package com.mentalbridge.community.moderation;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.mentalbridge.community.moderation.CommunityModerationModels.Action;
import com.mentalbridge.community.moderation.CommunityModerationModels.ActionRecord;
import com.mentalbridge.community.moderation.CommunityModerationModels.CaseState;
import com.mentalbridge.community.moderation.CommunityModerationModels.Priority;
import com.mentalbridge.community.moderation.CommunityModerationModels.ReportReason;
import com.mentalbridge.community.moderation.CommunityModerationModels.TargetType;
import com.mentalbridge.community.moderation.CommunityModerationService.CaseRow;
import com.mentalbridge.community.moderation.CommunityModerationService.Replay;
import com.mentalbridge.community.moderation.CommunityModerationService.Reporter;
import com.mentalbridge.community.moderation.CommunityModerationService.Snapshot;
import com.mentalbridge.community.moderation.CommunityModerationService.Target;

@Repository
class CommunityModerationRepository {

	private final JdbcClient jdbc;

	CommunityModerationRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	Optional<String> findReportFingerprint(UUID reporterId, String idempotencyKey) {
		return jdbc.sql("""
				select request_fingerprint from community_report
				where reporter_profile_id = :reporter and idempotency_key = :key
				""").param("reporter", reporterId).param("key", idempotencyKey).query(String.class).optional();
	}

	Optional<UUID> findCaseId(TargetType type, UUID targetId) {
		return jdbc.sql("""
				select id from community_moderation_case where target_type = :type and target_id = :target
				""").param("type", type.name()).param("target", targetId)
				.query(UUID.class).optional();
	}

	int insertReport(UUID id, UUID reporterId, TargetType type, UUID targetId, ReportReason reason, String details,
			String idempotencyKey, String fingerprint, Instant now) {
		return jdbc.sql("""
				insert into community_report
				(id, reporter_profile_id, target_type, target_id, reason, details, idempotency_key, request_fingerprint, created_at)
				values (:id, :reporter, :type, :target, :reason, :details, :key, :fingerprint, :now)
				on conflict (reporter_profile_id, target_type, target_id) do nothing
				""").param("id", id).param("reporter", reporterId)
				.param("type", type.name()).param("target", targetId)
				.param("reason", reason.name()).param("details", details)
				.param("key", idempotencyKey).param("fingerprint", fingerprint).param("now", timestamp(now)).update();
	}

	void reopenResolvedCase(UUID caseId, Instant now) {
		jdbc.sql("update community_moderation_case set state = 'OPEN', updated_at = :now, version = version + 1 where id = :id and state = 'RESOLVED'")
				.param("now", timestamp(now)).param("id", caseId).update();
	}

	void raiseCasePriority(UUID caseId, Instant now) {
		jdbc.sql("""
				update community_moderation_case set priority = 'HIGH', updated_at = :now, version = version + 1
				where id = :id and priority <> 'HIGH'
				""").param("now", timestamp(now)).param("id", caseId).update();
	}

	void insertHide(UUID profileId, TargetType type, UUID targetId, Instant now) {
		jdbc.sql("""
				insert into community_content_hide (hider_profile_id, target_type, target_id, created_at)
				values (:profile, :type, :target, :now) on conflict do nothing
				""").param("profile", profileId).param("type", type.name()).param("target", targetId)
				.param("now", timestamp(now)).update();
	}

	void deleteHide(UUID profileId, TargetType type, UUID targetId) {
		jdbc.sql("delete from community_content_hide where hider_profile_id = :profile and target_type = :type and target_id = :target")
				.param("profile", profileId).param("type", type.name()).param("target", targetId).update();
	}

	List<UUID> findCaseIds(CaseState state, TargetType targetType, Priority priority) {
		var sql = new StringBuilder("select id from community_moderation_case where 1 = 1");
		if (state != null) sql.append(" and state = :state");
		if (targetType != null) sql.append(" and target_type = :type");
		if (priority != null) sql.append(" and priority = :priority");
		sql.append(" order by case when priority = 'HIGH' then 0 else 1 end, created_at, id limit 100");
		var statement = jdbc.sql(sql.toString());
		if (state != null) statement = statement.param("state", state.name());
		if (targetType != null) statement = statement.param("type", targetType.name());
		if (priority != null) statement = statement.param("priority", priority.name());
		return statement.query(UUID.class).list();
	}

	long countOpenCases() {
		return jdbc.sql("select count(*) from community_moderation_case where state = 'OPEN'")
				.query(Long.class).single();
	}

	long countCases() {
		return jdbc.sql("select count(*) from community_moderation_case")
				.query(Long.class).single();
	}

	Optional<CaseRow> findCase(UUID caseId) {
		return jdbc.sql("select * from community_moderation_case where id = :id")
				.param("id", caseId).query((rs, rowNum) -> new CaseRow(rs.getObject("id", UUID.class),
						TargetType.valueOf(rs.getString("target_type")), rs.getObject("target_id", UUID.class),
						CaseState.valueOf(rs.getString("state")), Priority.valueOf(rs.getString("priority")),
						rs.getString("evidence_content"), rs.getString("evidence_state"), rs.getLong("evidence_version"),
						rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant(),
						rs.getLong("version"))).optional();
	}

	List<String> findReportReasons(TargetType type, UUID targetId) {
		return jdbc.sql("select distinct reason from community_report where target_type = :type and target_id = :target order by reason")
				.param("type", type.name()).param("target", targetId).query(String.class).list();
	}

	List<String> findReportContexts(TargetType type, UUID targetId) {
		return jdbc.sql("""
				select details from community_report
				where target_type = :type and target_id = :target and details is not null
				order by created_at, id limit 20
				""").param("type", type.name()).param("target", targetId)
				.query(String.class).list();
	}

	List<ActionRecord> findActions(UUID caseId) {
		return jdbc.sql("select * from community_moderation_action where case_id = :id order by created_at, id")
				.param("id", caseId).query((rs, rowNum) -> new ActionRecord(rs.getObject("id", UUID.class),
						Action.valueOf(rs.getString("action")), rs.getString("reason_code"),
						rs.getObject("actor_subject", UUID.class), rs.getString("prior_state"),
						rs.getString("resulting_state"), rs.getLong("target_version"),
						rs.getTimestamp("created_at").toInstant())).list();
	}

	Optional<Replay> findActionReplay(UUID actorSubject, String idempotencyKey) {
		return jdbc.sql("select request_fingerprint, case_id from community_moderation_action where actor_subject = :actor and idempotency_key = :key")
				.param("actor", actorSubject).param("key", idempotencyKey)
				.query((rs, rowNum) -> new Replay(rs.getString(1), rs.getObject(2, UUID.class))).optional();
	}

	Optional<Target> lockCaseTarget(UUID caseId) {
		return jdbc.sql("select target_type, target_id, target_author_profile_id from community_moderation_case where id = :id for update")
				.param("id", caseId).query((rs, rowNum) -> new Target(TargetType.valueOf(rs.getString(1)),
						rs.getObject(2, UUID.class), rs.getObject(3, UUID.class))).optional();
	}

	void insertAction(UUID id, UUID caseId, UUID actorSubject, Action action, String reasonCode, String priorState,
			String resultingState, long targetVersion, String idempotencyKey, String fingerprint, Instant now) {
		jdbc.sql("""
				insert into community_moderation_action
				(id, case_id, actor_subject, action, reason_code, prior_state, resulting_state, target_version, idempotency_key, request_fingerprint, created_at)
				values (:id, :caseId, :actor, :action, :reason, :prior, :result, :version, :key, :fingerprint, :now)
				""").param("id", id).param("caseId", caseId).param("actor", actorSubject)
				.param("action", action.name()).param("reason", reasonCode)
				.param("prior", priorState).param("result", resultingState)
				.param("version", targetVersion)
				.param("key", idempotencyKey).param("fingerprint", fingerprint).param("now", timestamp(now)).update();
	}

	void resolveCase(UUID caseId, Instant now) {
		jdbc.sql("update community_moderation_case set state = 'RESOLVED', updated_at = :now, version = version + 1 where id = :id")
				.param("now", timestamp(now)).param("id", caseId).update();
	}

	void insertAuditOutbox(UUID id, String deduplicationKey, UUID targetId, String payloadJson, Instant now) {
		jdbc.sql("""
				insert into community_interaction_outbox (
				    id, deduplication_key, target_id, event_payload, occurred_at, created_at
				) values (
				    :id, :dedupKey, :targetId, :payload::jsonb, :occurredAt, :createdAt
				) on conflict (deduplication_key) do nothing
				""").param("id", id)
				.param("dedupKey", deduplicationKey)
				.param("targetId", targetId)
				.param("payload", payloadJson)
				.param("occurredAt", timestamp(now))
				.param("createdAt", timestamp(now))
				.update();
	}

	List<Reporter> findActiveReporters(TargetType type, UUID targetId) {
		return jdbc.sql("""
				select report.id, profile.account_subject from community_report report
				join community_profile profile on profile.id = report.reporter_profile_id
				where report.target_type = :type and report.target_id = :target and profile.status = 'ACTIVE'
				order by report.created_at, report.id
				""").param("type", type.name()).param("target", targetId)
				.query((rs, rowNum) -> new Reporter(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class))).list();
	}

	UUID findCommentPostId(UUID commentId) {
		return jdbc.sql("select post_id from community_comment where id = :id").param("id", commentId)
				.query(UUID.class).single();
	}

	Optional<UUID> findAccountSubject(UUID profileId) {
		return jdbc.sql("select account_subject from community_profile where id = :profileId")
				.param("profileId", profileId).query(UUID.class).optional();
	}

	boolean isRestricted(UUID subject) {
		return jdbc.sql("""
				select exists(select 1 from community_access_restriction restriction
				join community_profile profile on profile.id = restriction.profile_id
				where profile.account_subject = :subject and restriction.lifted_at is null)
				""").param("subject", subject).query(Boolean.class).single();
	}

	void insertCaseIfAbsent(UUID id, TargetType type, UUID targetId, String priority, Snapshot snapshot, Instant now) {
		jdbc.sql("""
				insert into community_moderation_case
				(id, target_type, target_id, target_author_profile_id, state, priority, evidence_content, evidence_state, evidence_version, created_at, updated_at, version)
				values (:id, :type, :target, :author, 'OPEN', :priority, :content, :state, :version, :now, :now, 0)
				on conflict (target_type, target_id) do nothing
				""").param("id", id).param("type", type.name()).param("target", targetId)
				.param("author", snapshot.authorId()).param("priority", priority)
				.param("content", snapshot.content()).param("state", snapshot.state()).param("version", snapshot.version())
				.param("now", timestamp(now)).update();
	}

	UUID getCaseId(TargetType type, UUID targetId) {
		return jdbc.sql("select id from community_moderation_case where target_type = :type and target_id = :target")
				.param("type", type.name()).param("target", targetId).query(UUID.class).single();
	}

	Optional<Snapshot> findVisibleSnapshot(TargetType type, UUID targetId, UUID viewerId) {
		var sql = type == TargetType.POST ? """
				select post.content, post.state, post.version, post.author_profile_id, post.sensitive_content_warning
				from community_post post where post.id = :target and post.state = 'ACTIVE'
				and not exists (select 1 from community_block block where
				(block.blocker_profile_id = :viewer and block.blocked_profile_id = post.author_profile_id)
				or (block.blocker_profile_id = post.author_profile_id and block.blocked_profile_id = :viewer))
				and not exists (select 1 from community_content_hide hide where hide.hider_profile_id = :viewer and hide.target_type = 'POST' and hide.target_id = post.id)
				""" : """
				select comment.content, comment.state, comment.version, comment.author_profile_id, cast(null as varchar)
				from community_comment comment join community_post post on post.id = comment.post_id
				where comment.id = :target and comment.state = 'ACTIVE' and post.state = 'ACTIVE'
				and not exists (select 1 from community_block block where
				(block.blocker_profile_id = :viewer and block.blocked_profile_id in (comment.author_profile_id, post.author_profile_id))
				or (block.blocked_profile_id = :viewer and block.blocker_profile_id in (comment.author_profile_id, post.author_profile_id)))
				and not exists (select 1 from community_content_hide hide where hide.hider_profile_id = :viewer and ((hide.target_type = 'POST' and hide.target_id = post.id) or (hide.target_type = 'COMMENT' and hide.target_id = comment.id)))
				""";
		return jdbc.sql(sql).param("target", targetId).param("viewer", viewerId)
				.query((rs, rowNum) -> new Snapshot(rs.getString(1), rs.getString(2), rs.getLong(3),
						rs.getObject(4, UUID.class), rs.getString(5)))
				.optional();
	}

	Optional<Snapshot> lockTargetSnapshot(Target target) {
		var table = target.type() == TargetType.POST ? "community_post" : "community_comment";
		var warning = target.type() == TargetType.POST ? "sensitive_content_warning" : "cast(null as varchar)";
		return jdbc.sql("select content, state, version, author_profile_id, " + warning + " from " + table
				+ " where id = :id for update")
				.param("id", target.id()).query((rs, rowNum) -> new Snapshot(rs.getString(1), rs.getString(2),
						rs.getLong(3), rs.getObject(4, UUID.class), rs.getString(5))).optional();
	}

	void upsertAccessRestriction(UUID profileId, UUID caseId, String reasonCode, UUID actor, Instant now) {
		jdbc.sql("""
				insert into community_access_restriction
				(profile_id, case_id, reason_code, restricted_by_subject, restricted_at)
				values (:profile, :caseId, :reason, :actor, :now)
				on conflict (profile_id) do update set case_id = excluded.case_id, reason_code = excluded.reason_code,
				restricted_by_subject = excluded.restricted_by_subject, restricted_at = excluded.restricted_at,
				lifted_by_subject = null, lifted_at = null
				""").param("profile", profileId).param("caseId", caseId).param("reason", reasonCode)
				.param("actor", actor).param("now", timestamp(now)).update();
	}

	boolean activeProfileExists(UUID id) {
		return jdbc.sql("select exists(select 1 from community_profile where id = :id and status = 'ACTIVE')")
				.param("id", id).query(Boolean.class).single();
	}

	private static Timestamp timestamp(Instant value) {
		return Timestamp.from(value);
	}
}
