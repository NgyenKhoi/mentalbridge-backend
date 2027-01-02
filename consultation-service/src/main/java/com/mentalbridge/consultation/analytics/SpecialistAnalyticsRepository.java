package com.mentalbridge.consultation.analytics;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class SpecialistAnalyticsRepository {

	private final JdbcClient jdbc;

	SpecialistAnalyticsRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	Optional<ProfileRow> findProfile(UUID specialistId) {
		return jdbc.sql("""
				select timezone, approval_status from specialist_profile where account_id=:specialistId
				""").param("specialistId", specialistId)
				.query((row, ignored) -> new ProfileRow(row.getString("timezone"), row.getString("approval_status")))
				.optional();
	}

	AvailabilityRow availability(UUID specialistId, Instant from, Instant to) {
		return jdbc.sql("""
				select count(*) as published_count,
				       count(*) filter (where exists (
				         select 1 from appointment a
				         join appointment_status_history h on h.appointment_id=a.id
				         where a.availability_slot_id=s.id and h.to_status='CONFIRMED'
				       )) as utilized_count
				from availability_slot s
				where s.specialist_account_id=:specialistId
				  and s.start_at >= :from and s.start_at < :to
				""").param("specialistId", specialistId).param("from", database(from))
				.param("to", database(to))
				.query((result, ignored) -> new AvailabilityRow(result.getLong("published_count"),
						result.getLong("utilized_count"))).single();
	}

	LifecycleRow lifecycle(UUID specialistId, Instant from, Instant to) {
		return jdbc.sql("""
				select count(*) filter (where h.to_status='REQUESTED') as requested_count,
				       count(*) filter (where h.to_status='CONFIRMED') as accepted_count,
				       count(*) filter (where h.to_status='REJECTED') as rejected_count,
				       count(*) filter (where h.to_status='EXPIRED') as expired_count,
				       count(*) filter (where h.to_status='CANCELLED' and h.reason <> 'USER_RESCHEDULED') as cancelled_count,
				       count(*) filter (where h.to_status='CANCELLED' and h.reason = 'USER_RESCHEDULED') as rescheduled_count,
				       count(*) filter (where h.to_status='COMPLETED') as completed_count
				from appointment_status_history h
				join appointment a on a.id=h.appointment_id
				where a.specialist_account_id=:specialistId
				  and h.changed_at >= :from and h.changed_at < :to
				""").param("specialistId", specialistId).param("from", database(from))
				.param("to", database(to)).query(this::lifecycle).single();
	}

	NoShowRow noShows(UUID specialistId, Instant from, Instant to) {
		return jdbc.sql("""
				select count(*) filter (where session_outcome='USER_NO_SHOW') as user_no_show_count,
				       count(*) filter (where session_outcome='SPECIALIST_NO_SHOW') as specialist_no_show_count,
				       count(*) filter (where session_outcome='BOTH_NO_SHOW') as both_no_show_count
				from appointment
				where specialist_account_id=:specialistId
				  and session_settled_at >= :from and session_settled_at < :to
				""").param("specialistId", specialistId).param("from", database(from))
				.param("to", database(to)).query(this::noShows).single();
	}

	Optional<RatingRow> findRatingAggregate(UUID specialistId) {
		return jdbc.sql("""
				select rating_count, rating_sum from specialist_rating_aggregate
				where specialist_account_id=:specialistId
				""").param("specialistId", specialistId)
				.query((result, ignored) -> new RatingRow(result.getLong("rating_count"), result.getLong("rating_sum")))
				.optional();
	}

	FinancialRow financials(UUID specialistId, Instant from, Instant to) {
		return jdbc.sql("""
				select coalesce((
				         select sum(specialist_amount_minor)
				         from specialist_earning
				         where specialist_account_id=:specialistId
				           and status <> 'REVERSED'
				           and earned_at >= :from and earned_at < :to
				       ), 0) as earned_amount_minor,
				       coalesce((
				         select sum(amount_minor)
				         from specialist_payout
				         where specialist_account_id=:specialistId
				           and status='SUCCEEDED'
				           and completed_at >= :from and completed_at < :to
				       ), 0) as paid_amount_minor
				""").param("specialistId", specialistId).param("from", database(from))
				.param("to", database(to))
				.query((result, ignored) -> new FinancialRow(result.getLong("earned_amount_minor"),
						result.getLong("paid_amount_minor"))).single();
	}

	private LifecycleRow lifecycle(ResultSet row, int ignored) throws SQLException {
		return new LifecycleRow(row.getLong("requested_count"), row.getLong("accepted_count"),
				row.getLong("rejected_count"), row.getLong("expired_count"), row.getLong("cancelled_count"),
				row.getLong("rescheduled_count"), row.getLong("completed_count"));
	}

	private NoShowRow noShows(ResultSet row, int ignored) throws SQLException {
		return new NoShowRow(row.getLong("user_no_show_count"), row.getLong("specialist_no_show_count"),
				row.getLong("both_no_show_count"));
	}

	private OffsetDateTime database(Instant instant) {
		return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

	record ProfileRow(String timezone, String approvalStatus) { }
	record AvailabilityRow(long published, long utilized) { }
	record RatingRow(long count, long sum) { }
	record LifecycleRow(long requested, long accepted, long rejected, long expired, long cancelled,
			long rescheduled, long completed) {
		long total() { return requested + accepted + rejected + expired + cancelled + rescheduled + completed; }
	}
	record NoShowRow(long user, long specialist, long both) {
		long total() { return user + specialist + both; }
	}
	record FinancialRow(long earned, long paid) { }
}
