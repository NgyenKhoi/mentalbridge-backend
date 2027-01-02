package com.mentalbridge.consultation.dashboard;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class SpecialistDashboardRepository {

	private final JdbcClient jdbc;

	SpecialistDashboardRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	Optional<ProfileRow> findProfile(UUID specialistId) {
		return jdbc.sql("""
				select display_name, timezone, approval_status
				from specialist_profile where account_id=:specialistId
				""").param("specialistId", specialistId)
				.query((row, ignored) -> new ProfileRow(row.getString("display_name"), row.getString("timezone"),
						row.getString("approval_status")))
				.optional();
	}

	Optional<RatingRow> findRatingAggregate(UUID specialistId) {
		return jdbc.sql("""
				select rating_count, rating_sum
				from specialist_rating_aggregate where specialist_account_id=:specialistId
				""").param("specialistId", specialistId)
				.query((result, ignored) -> new RatingRow(result.getLong("rating_count"),
						result.getLong("rating_sum"))).optional();
	}

	AppointmentRows todayAppointments(UUID specialistId, Instant now, Instant windowStart, Instant windowEnd,
			int limit) {
		return appointments(specialistId, now, """
				a.status in ('CONFIRMED', 'IN_PROGRESS')
				and a.scheduled_start_at >= :windowStart and a.scheduled_start_at < :windowEnd
				""", windowStart, windowEnd, "a.scheduled_start_at, a.id", limit);
	}

	AppointmentRows pendingAppointments(UUID specialistId, Instant now, int limit) {
		return appointments(specialistId, now, """
				a.status = 'REQUESTED' and a.decision_deadline_at > :now
				""", null, null, "a.decision_deadline_at, a.scheduled_start_at, a.id", limit);
	}

	private AppointmentRows appointments(UUID specialistId, Instant now, String predicate,
			Instant windowStart, Instant windowEnd, String orderBy, int limit) {
		var base = """
				from appointment a
				where a.specialist_account_id=:specialistId and %s
				""".formatted(predicate);
		var countQuery = jdbc.sql("select count(*) " + base)
				.param("specialistId", specialistId);
		var itemsQuery = jdbc.sql("""
				select a.id, a.status, a.modality, a.scheduled_start_at, a.scheduled_end_at,
				       a.display_timezone, a.decision_deadline_at
				%s order by %s limit :limit
				""".formatted(base, orderBy))
				.param("specialistId", specialistId).param("limit", limit);
		if (predicate.contains(":now")) {
			countQuery.param("now", database(now));
			itemsQuery.param("now", database(now));
		}
		if (windowStart != null) {
			countQuery.param("windowStart", database(windowStart)).param("windowEnd", database(windowEnd));
			itemsQuery.param("windowStart", database(windowStart)).param("windowEnd", database(windowEnd));
		}
		var count = Math.toIntExact(countQuery.query(Long.class).single());
		var items = itemsQuery.query((row, ignored) -> appointment(row)).list();
		return new AppointmentRows(count, items);
	}

	Optional<AppointmentRow> findNextAppointment(UUID specialistId, Instant now) {
		return jdbc.sql("""
				select a.id, a.status, a.modality, a.scheduled_start_at, a.scheduled_end_at,
				       a.display_timezone, a.decision_deadline_at
				from appointment a
				where a.specialist_account_id=:specialistId
				  and a.status in ('CONFIRMED', 'IN_PROGRESS') and a.scheduled_end_at > :now
				order by a.scheduled_start_at, a.id limit 1
				""").param("specialistId", specialistId).param("now", database(now))
				.query((row, ignored) -> appointment(row)).optional();
	}

	AvailabilityRows openAvailability(UUID specialistId, Instant now, int limit) {
		var predicate = """
				s.specialist_account_id=:specialistId and s.status='ACTIVE' and s.start_at > :now
				and not exists (
				  select 1 from appointment a where a.availability_slot_id=s.id
				    and a.status in ('REQUESTED', 'CONFIRMED', 'IN_PROGRESS')
				)
				""";
		var count = Math.toIntExact(jdbc.sql("select count(*) from availability_slot s where " + predicate)
				.param("specialistId", specialistId).param("now", database(now)).query(Long.class).single());
		var items = jdbc.sql("""
				select s.id, s.modality, s.start_at, s.end_at, s.timezone
				from availability_slot s where %s order by s.start_at, s.id limit :limit
				""".formatted(predicate))
				.param("specialistId", specialistId).param("now", database(now)).param("limit", limit)
				.query((row, ignored) -> new AvailabilityRow(row.getObject("id", UUID.class),
						row.getString("modality"), instant(row, "start_at"), instant(row, "end_at"),
						row.getString("timezone"))).list();
		return new AvailabilityRows(count, items);
	}

	private AppointmentRow appointment(ResultSet row) throws SQLException {
		return new AppointmentRow(row.getObject("id", UUID.class), row.getString("status"),
				row.getString("modality"), instant(row, "scheduled_start_at"), instant(row, "scheduled_end_at"),
				row.getString("display_timezone"), instant(row, "decision_deadline_at"));
	}

	private Instant instant(ResultSet row, String column) throws SQLException {
		var timestamp = row.getTimestamp(column);
		return timestamp == null ? null : timestamp.toInstant();
	}

	private OffsetDateTime database(Instant instant) {
		return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

	record ProfileRow(String displayName, String timezone, String approvalStatus) {
	}

	record RatingRow(long count, long sum) {
	}

	record AppointmentRow(UUID id, String status, String modality, Instant scheduledStartAt,
			Instant scheduledEndAt, String displayTimezone, Instant decisionDeadlineAt) {
	}

	record AppointmentRows(int count, List<AppointmentRow> items) {
	}

	record AvailabilityRow(UUID id, String modality, Instant startAt, Instant endAt, String timezone) {
	}

	record AvailabilityRows(int count, List<AvailabilityRow> items) {
	}
}
