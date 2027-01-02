package com.mentalbridge.consultation.dispute;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class AppointmentDisputeRepository {

	private static final String BASE_SELECT = """
			select d.id, d.appointment_id, d.appointment_version, d.status, d.opened_by_role,
			 d.reason_code, d.evidence_type, d.evidence_occurred_at, d.opened_at, d.eligible_until,
			 d.resolution_outcome, d.resolution_reason, d.resolved_at,
			 d.prior_appointment_status, d.prior_session_outcome,
			 d.resulting_appointment_status, d.resulting_session_outcome, d.credit_action, d.version
			from appointment_dispute d join appointment a on a.id=d.appointment_id
			""";

	private static final String IMAGE_SELECT = """
			select id, dispute_id, media_type, file_bytes, content_sha256, storage_key, storage_format, created_at
			from appointment_dispute_evidence_image
			""";

	private final JdbcClient jdbc;

	AppointmentDisputeRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	int insertDispute(UUID id, UUID appointmentId, long appointmentVersion, UUID actorId, String actorRole,
			String reason, String evidenceType, Instant evidenceAt, Instant now, Instant eligibleUntil, String idempotencyKey) {
		return jdbc.sql("""
				insert into appointment_dispute (
				 id, appointment_id, appointment_version, opened_by_account_id, opened_by_role,
				 reason_code, evidence_type, evidence_occurred_at, opened_at, eligible_until,
				 status, open_idempotency_key, created_at, updated_at
				) values (
				 :id, :appointmentId, :appointmentVersion, :actorId, :actorRole,
				 :reason, :evidenceType, :evidenceAt, :now, :eligibleUntil,
				 'OPEN', :key, :now, :now
				) on conflict (appointment_id) do nothing
				""").param("id", id).param("appointmentId", appointmentId)
				.param("appointmentVersion", appointmentVersion).param("actorId", actorId).param("actorRole", actorRole)
				.param("reason", reason).param("evidenceType", evidenceType)
				.param("evidenceAt", database(evidenceAt)).param("now", database(now))
				.param("eligibleUntil", database(eligibleUntil)).param("key", idempotencyKey).update();
	}

	List<AppointmentDisputeResponse> listByStatus(String status, int limit) {
		return jdbc.sql(BASE_SELECT + " where d.status=:status order by d.resolved_at desc, d.opened_at, d.id limit :limit")
				.param("status", status).param("limit", limit).query(this::map).list();
	}

	void resolve(UUID disputeId, long expectedVersion, UUID adminId, String outcome, String reason,
			String appointmentStatus, String sessionOutcome, String creditAction, String idempotencyKey, Instant now) {
		jdbc.sql("""
				update appointment_dispute set status='RESOLVED', resolution_outcome=:outcome,
				 resolution_reason=:reason, resolved_by=:adminId, resolved_at=:now,
				 prior_appointment_status=:appointmentStatus, prior_session_outcome=:sessionOutcome,
				 resulting_appointment_status=:appointmentStatus, resulting_session_outcome=:sessionOutcome,
				 credit_action=:creditAction, resolution_idempotency_key=:key,
				 updated_at=:now, version=version+1 where id=:id and status='OPEN' and version=:version
				""").param("outcome", outcome).param("reason", reason)
				.param("adminId", adminId).param("now", database(now)).param("appointmentStatus", appointmentStatus)
				.param("sessionOutcome", sessionOutcome).param("creditAction", creditAction)
				.param("key", idempotencyKey).param("id", disputeId).param("version", expectedVersion).update();
	}

	Optional<AppointmentDisputeResponse> findForParticipant(UUID actorId, String actorRole, UUID appointmentId) {
		return jdbc.sql(BASE_SELECT + """
				 where d.appointment_id=:appointmentId
				   and ((:actorRole='USER' and a.user_account_id=:actorId)
				     or (:actorRole='SPECIALIST' and a.specialist_account_id=:actorId))
				""").param("appointmentId", appointmentId).param("actorRole", actorRole).param("actorId", actorId)
				.query(this::map).optional();
	}

	Optional<AppointmentDisputeResponse> findByOpenCommand(UUID actorId, String key) {
		return jdbc.sql(BASE_SELECT + " where d.opened_by_account_id=:actorId and d.open_idempotency_key=:key")
				.param("actorId", actorId).param("key", key).query(this::map).optional();
	}

	Optional<AppointmentDisputeResponse> findById(UUID disputeId) {
		return jdbc.sql(BASE_SELECT + " where d.id=:id").param("id", disputeId).query(this::map).optional();
	}

	Optional<ParticipantAppointment> lockParticipantAppointment(UUID actorId, String role, UUID appointmentId) {
		return jdbc.sql("""
				select id, status, scheduled_start_at, scheduled_end_at, session_outcome, session_settled_at, version
				from appointment where id=:id
				 and ((:role='USER' and user_account_id=:actorId)
				   or (:role='SPECIALIST' and specialist_account_id=:actorId)) for update
				""").param("id", appointmentId).param("role", role).param("actorId", actorId)
				.query((row, ignored) -> new ParticipantAppointment(row.getObject("id", UUID.class), row.getString("status"),
						row.getTimestamp("scheduled_start_at").toInstant(), row.getTimestamp("scheduled_end_at").toInstant(),
						row.getString("session_outcome"),
						instant(row, "session_settled_at"), row.getLong("version"))).optional();
	}

	Optional<Dispute> lockDispute(UUID disputeId) {
		return jdbc.sql("""
				select id, appointment_id, status, resolution_outcome, resolution_reason,
				 resolution_idempotency_key, version from appointment_dispute where id=:id for update
				""").param("id", disputeId).query((row, ignored) -> new Dispute(row.getObject("id", UUID.class),
				row.getObject("appointment_id", UUID.class), row.getString("status"), row.getString("resolution_outcome"),
				row.getString("resolution_reason"), row.getString("resolution_idempotency_key"), row.getLong("version")))
				.optional();
	}

	SettlementAppointment lockAppointment(UUID appointmentId) {
		return jdbc.sql("""
				select id, user_account_id, service_credit_id, status, session_outcome
				from appointment where id=:id for update
				""").param("id", appointmentId).query((row, ignored) -> new SettlementAppointment(
				row.getObject("id", UUID.class), row.getObject("user_account_id", UUID.class),
				row.getObject("service_credit_id", UUID.class), row.getString("status"), row.getString("session_outcome")))
				.single();
	}

	boolean earningEligible(UUID appointmentId) {
		return jdbc.sql("""
				select count(*)=1 from appointment a
				where a.id=:appointmentId and a.status='COMPLETED'
				  and a.session_outcome='COMPLETED' and a.session_settled_at is not null
				  and not exists (
				    select 1 from appointment_dispute d
				    where d.appointment_id=a.id
				      and (d.status='OPEN' or d.resolution_outcome='RELEASE_USER_CREDIT')
				  )
				""").param("appointmentId", appointmentId).query(Boolean.class).single();
	}

	void insertEvidenceImage(UUID id, UUID disputeId, UUID userId, String mediaType, long bytes, String digest,
			String storageKey, String storageFormat, String idempotencyKey, Instant now) {
		jdbc.sql("""
				insert into appointment_dispute_evidence_image (
				 id, dispute_id, uploaded_by_account_id, media_type, file_bytes, content_sha256,
				 storage_key, storage_format, idempotency_key, created_at
				) values (:id, :disputeId, :userId, :mediaType, :bytes, :digest, :key, :format, :command, :now)
				""").param("id", id).param("disputeId", disputeId).param("userId", userId)
				.param("mediaType", mediaType).param("bytes", bytes).param("digest", digest)
				.param("key", storageKey).param("format", storageFormat)
				.param("command", idempotencyKey)
				.param("now", database(now))
				.update();
	}

	List<StoredImage> evidenceImagesOf(List<UUID> disputeIds) {
		return jdbc.sql(IMAGE_SELECT + " where dispute_id in (:ids) order by created_at, id")
				.param("ids", disputeIds)
				.query(this::mapImage).list();
	}

	Optional<EvidenceTarget> findEvidenceTarget(UUID userId, UUID appointmentId, boolean lock) {
		return jdbc.sql("""
				select d.id, d.status, d.opened_by_role
				from appointment_dispute d join appointment a on a.id=d.appointment_id
				where a.id=:appointmentId and a.user_account_id=:userId
				""" + (lock ? " for update of d" : "")).param("appointmentId", appointmentId).param("userId", userId)
				.query((row, ignored) -> new EvidenceTarget(row.getObject("id", UUID.class), row.getString("status"),
						row.getString("opened_by_role")))
				.optional();
	}

	long countEvidenceImages(UUID disputeId) {
		return jdbc.sql("select count(*) from appointment_dispute_evidence_image where dispute_id=:id")
				.param("id", disputeId).query(Long.class).single();
	}

	UUID appointmentIdOf(UUID disputeId) {
		return jdbc.sql("select appointment_id from appointment_dispute where id=:id")
				.param("id", disputeId).query(UUID.class).single();
	}

	Optional<StoredImage> findEvidenceCommand(UUID userId, String idempotencyKey) {
		return jdbc.sql(IMAGE_SELECT + " where uploaded_by_account_id=:userId and idempotency_key=:key")
				.param("userId", userId).param("key", idempotencyKey).query(this::mapImage).optional();
	}

	private AppointmentDisputeResponse map(ResultSet row, int ignored) throws SQLException {
		return new AppointmentDisputeResponse(row.getObject("id", UUID.class), row.getObject("appointment_id", UUID.class),
				row.getLong("appointment_version"), row.getString("status"), row.getString("opened_by_role"),
				row.getString("reason_code"), row.getString("evidence_type"), instant(row, "evidence_occurred_at"),
				row.getTimestamp("opened_at").toInstant(), row.getTimestamp("eligible_until").toInstant(),
				row.getString("status").equals("OPEN")
						|| "RELEASE_USER_CREDIT".equals(row.getString("resolution_outcome")),
				row.getString("resolution_outcome"),
				row.getString("resolution_reason"), instant(row, "resolved_at"),
				row.getString("prior_appointment_status"), row.getString("prior_session_outcome"),
				row.getString("resulting_appointment_status"), row.getString("resulting_session_outcome"),
				row.getString("credit_action"), row.getLong("version"), List.of());
	}

	private StoredImage mapImage(ResultSet row, int ignored) throws SQLException {
		return new StoredImage(row.getObject("id", UUID.class), row.getObject("dispute_id", UUID.class),
				row.getString("media_type"), row.getLong("file_bytes"), row.getString("content_sha256"),
				row.getString("storage_key"), row.getString("storage_format"),
				row.getTimestamp("created_at").toInstant());
	}

	private Instant instant(ResultSet row, String column) throws SQLException {
		var value = row.getTimestamp(column);
		return value == null ? null : value.toInstant();
	}

	private OffsetDateTime database(Instant instant) {
		return instant == null ? null : OffsetDateTime.ofInstant(instant.truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
	}

	record ParticipantAppointment(UUID id, String status, Instant start, Instant end, String sessionOutcome,
			Instant sessionSettledAt, long version) { }
	record Dispute(UUID id, UUID appointmentId, String status, String resolutionOutcome,
			String resolutionReason, String resolutionKey, long version) { }
	record SettlementAppointment(UUID id, UUID userId, UUID creditId, String status, String sessionOutcome) { }
	record EvidenceTarget(UUID disputeId, String status, String openedByRole) { }
	record StoredImage(UUID id, UUID disputeId, String mediaType, long fileBytes, String contentSha256,
			String storageKey, String storageFormat, Instant createdAt) { }
}
