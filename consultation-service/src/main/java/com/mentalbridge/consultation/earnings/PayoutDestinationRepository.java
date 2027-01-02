package com.mentalbridge.consultation.earnings;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class PayoutDestinationRepository {

	private final JdbcClient jdbc;

	PayoutDestinationRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	Optional<Stored> findCurrent(UUID owner) {
		return jdbc.sql("select * from specialist_payout_destination where specialist_account_id=:owner and is_current")
				.param("owner", owner).query(this::row).optional();
	}

	Optional<Stored> findCurrentForUpdate(UUID owner) {
		return jdbc.sql("""
				select * from specialist_payout_destination
				where specialist_account_id=:owner and is_current for update
				""").param("owner", owner).query(this::row).optional();
	}

	Optional<Stored> findById(UUID id) {
		return jdbc.sql("select * from specialist_payout_destination where id=:id").param("id", id)
				.query(this::row).optional();
	}

	Optional<Stored> findOwned(UUID owner, UUID id) {
		return jdbc.sql("select * from specialist_payout_destination where id=:id and specialist_account_id=:owner")
				.param("id", id).param("owner", owner).query(this::row).optional();
	}

	Stored lockById(UUID id) {
		return jdbc.sql("select * from specialist_payout_destination where id=:id for update")
				.param("id", id).query(this::row).single();
	}

	List<Stored> listCurrent(String status, int limit, int offset) {
		return jdbc.sql("""
				select * from specialist_payout_destination where is_current and (:status='ALL' or status=:status)
				order by updated_at desc, id desc limit :limit offset :offset
				""").param("status", status).param("limit", limit).param("offset", offset)
				.query(this::row).list();
	}

	void disableCurrent(UUID owner, OffsetDateTime now) {
		jdbc.sql("""
				update specialist_payout_destination set is_current=false, status='DISABLED',
				 updated_at=:now, version=version+1 where specialist_account_id=:owner and is_current
				""").param("now", now).param("owner", owner).update();
	}

	void insert(UUID id, UUID owner, String provider, String type, String ciphertext, String keyVersion,
			String fingerprint, String hint, String status, OffsetDateTime now, boolean bankVerified) {
		jdbc.sql("""
				insert into specialist_payout_destination (id,specialist_account_id,payout_provider,destination_type,
				 destination_ciphertext,encryption_key_version,destination_fingerprint,display_hint,status,
				 verified_at,created_at,updated_at,is_current,verified_by_bank_lookup)
				values (:id,:owner,:provider,:type,:ciphertext,:keyVersion,:fingerprint,:hint,:status,
				 :verifiedAt,:now,:now,true,:bankVerified)
				""").param("id", id).param("owner", owner).param("provider", provider).param("type", type)
				.param("ciphertext", ciphertext).param("keyVersion", keyVersion)
				.param("fingerprint", fingerprint).param("hint", hint)
				.param("status", status)
				.param("verifiedAt", now).param("now", now)
				.param("bankVerified", bankVerified).update();
	}

	void markVerified(UUID id, UUID actor, OffsetDateTime now) {
		jdbc.sql("""
				update specialist_payout_destination set status='VERIFIED', verified_at=:now, confirmed_by=:actor,
				 updated_at=:now, version=version+1 where id=:id
				""").param("now", now).param("actor", actor).param("id", id).update();
	}

	void advisoryLock(String scope) {
		jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:scope,0))")
				.param("scope", scope).query().singleRow();
	}

	Optional<Map<String, Object>> findConfirmation(UUID actor, String key) {
		return jdbc.sql("""
				select destination_id, expected_version, reason_code from payout_destination_confirmation_command
				where actor_account_id=:actor and idempotency_key=:key
				""").param("actor", actor).param("key", key).query().listOfRows().stream().findFirst();
	}

	void insertConfirmation(UUID actor, String key, UUID destination, long version, String reason, long resultVersion,
			OffsetDateTime now) {
		jdbc.sql("""
				insert into payout_destination_confirmation_command
				 (id,actor_account_id,idempotency_key,destination_id,expected_version,reason_code,result_version,created_at)
				values (:id,:actor,:key,:destination,:version,:reason,:resultVersion,:now)
				""").param("id", UUID.randomUUID()).param("actor", actor).param("key", key).param("destination", destination)
				.param("version", version).param("reason", reason)
				.param("resultVersion", resultVersion).param("now", now).update();
	}

	Optional<String> approvalStatus(UUID id, boolean lock) {
		return jdbc.sql("select approval_status from specialist_profile where account_id=:id"
				+ (lock ? " for update" : "")).param("id", id).query(String.class).optional();
	}

	void lockProfile(UUID owner) {
		jdbc.sql("select account_id from specialist_profile where account_id=:owner for update")
				.param("owner", owner).query(UUID.class).single();
	}

	Optional<String> displayName(UUID id) {
		return jdbc.sql("select display_name from specialist_profile where account_id=:id")
				.param("id", id).query(String.class).optional();
	}

	private Stored row(ResultSet row, int ignored) throws SQLException {
		return new Stored(row.getObject("id", UUID.class), row.getObject("specialist_account_id", UUID.class),
				row.getString("payout_provider"), row.getString("destination_type"), row.getString("destination_ciphertext"),
				row.getString("encryption_key_version"), row.getString("destination_fingerprint"), row.getString("display_hint"),
				row.getString("status"), instant(row, "verified_at"), row.getLong("version"), instant(row, "updated_at"),
				row.getBoolean("is_current"), row.getObject("confirmed_by", UUID.class));
	}

	private Instant instant(ResultSet row, String column) throws SQLException {
		var timestamp = row.getTimestamp(column);
		return timestamp == null ? null : timestamp.toInstant();
	}

	record Stored(UUID id, UUID owner, String provider, String type, String ciphertext, String keyVersion,
			String fingerprint, String hint, String status, Instant verifiedAt, long version, Instant updatedAt,
			boolean current, UUID confirmedBy) {}
}
