package com.mentalbridge.consultation.rating;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class AppointmentRatingRepository {

	private final JdbcClient jdbc;

	AppointmentRatingRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	void insert(UUID appointmentId, UUID userId, UUID specialistId, int value, Instant now) {
		jdbc.sql("""
				insert into appointment_rating (
				 appointment_id, user_account_id, specialist_account_id, rating, created_at, updated_at
				) values (:appointmentId, :userId, :specialistId, :rating, :now, :now)
				""").param("appointmentId", appointmentId).param("userId", userId)
				.param("specialistId", specialistId).param("rating", value)
				.param("now", database(now)).update();
		jdbc.sql("""
				insert into specialist_rating_aggregate (
				 specialist_account_id, rating_count, rating_sum, updated_at
				) values (:specialistId, 1, :rating, :now)
				on conflict (specialist_account_id) do update
				set rating_count=specialist_rating_aggregate.rating_count+1,
				    rating_sum=specialist_rating_aggregate.rating_sum+:rating,
				    version=specialist_rating_aggregate.version+1,
				    updated_at=:now
				""").param("specialistId", specialistId).param("rating", value)
				.param("now", database(now)).update();
	}

	int updateRating(UUID appointmentId, int value, long expectedVersion, Instant now) {
		return jdbc.sql("""
				update appointment_rating set rating=:rating, updated_at=:now, version=version+1
				where appointment_id=:appointmentId and version=:version
				""").param("rating", value).param("now", database(now))
				.param("appointmentId", appointmentId).param("version", expectedVersion).update();
	}

	void addToAggregateSum(UUID specialistId, int delta, Instant now) {
		jdbc.sql("""
				update specialist_rating_aggregate
				set rating_sum=rating_sum+:delta, version=version+1, updated_at=:now
				where specialist_account_id=:specialistId
				""").param("delta", delta).param("now", database(now))
				.param("specialistId", specialistId).update();
	}

	Optional<Appointment> findOwnedAppointment(UUID userId, UUID appointmentId, boolean lock) {
		var sql = """
				select specialist_account_id, status, session_outcome, completion_fact_id
				from appointment where id=:appointmentId and user_account_id=:userId
				""" + (lock ? " for update" : "");
		return jdbc.sql(sql).param("appointmentId", appointmentId).param("userId", userId)
				.query((row, ignored) -> new Appointment(row.getObject("specialist_account_id", UUID.class),
						"COMPLETED".equals(row.getString("status"))
								&& "COMPLETED".equals(row.getString("session_outcome"))
								&& row.getObject("completion_fact_id", UUID.class) != null))
				.optional();
	}

	Optional<AppointmentRatingResponse> find(UUID appointmentId) {
		return jdbc.sql("""
				select r.appointment_id, r.specialist_account_id, r.rating, r.created_at, r.updated_at, r.version,
				       a.rating_count, a.rating_sum
				from appointment_rating r
				join specialist_rating_aggregate a on a.specialist_account_id=r.specialist_account_id
				where r.appointment_id=:appointmentId
				""").param("appointmentId", appointmentId).query((row, ignored) -> {
					var count = row.getLong("rating_count");
					var average = BigDecimal.valueOf(row.getLong("rating_sum"))
							.divide(BigDecimal.valueOf(count), 2, RoundingMode.HALF_UP);
					return new AppointmentRatingResponse(row.getObject("appointment_id", UUID.class),
							row.getObject("specialist_account_id", UUID.class), row.getInt("rating"),
							row.getTimestamp("created_at").toInstant(), row.getTimestamp("updated_at").toInstant(),
							row.getLong("version"), new AppointmentRatingResponse.SpecialistAggregate(average, count));
				}).optional();
	}

	private OffsetDateTime database(Instant instant) {
		return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

	record Appointment(UUID specialistId, boolean rateable) { }
}
