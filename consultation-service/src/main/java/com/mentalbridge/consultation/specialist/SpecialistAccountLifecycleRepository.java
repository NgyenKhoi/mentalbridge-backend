package com.mentalbridge.consultation.specialist;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class SpecialistAccountLifecycleRepository {

	private final JdbcClient jdbc;

	SpecialistAccountLifecycleRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	int withdrawFutureActiveSlots(UUID specialistAccountId, Instant now) {
		return jdbc.sql("""
				update availability_slot set status='WITHDRAWN', withdrawn_at=:now,
				updated_at=:now, version=version+1
				where specialist_account_id=:specialistId and status='ACTIVE' and start_at > :now
				""").param("specialistId", specialistAccountId).param("now", databaseInstant(now)).update();
	}

	List<SpecialistAppointmentHold> lockUpcomingSpecialistAppointments(UUID specialistAccountId, Instant now) {
		return jdbc.sql("""
				select id, service_credit_id, user_account_id, status from appointment
				where specialist_account_id=:specialistId and scheduled_start_at > :now
				and status in ('REQUESTED', 'CONFIRMED')
				order by scheduled_start_at, id for update
				""").param("specialistId", specialistAccountId).param("now", databaseInstant(now))
				.query((row, ignored) -> new SpecialistAppointmentHold(row.getObject("id", UUID.class),
						row.getObject("service_credit_id", UUID.class), row.getObject("user_account_id", UUID.class),
						row.getString("status"))).list();
	}

	List<UserAppointmentHold> lockUpcomingUserAppointments(UUID userId, Instant now) {
		return jdbc.sql("""
				select id, service_credit_id, status from appointment
				where user_account_id=:userId and scheduled_start_at > :now
				and status in ('REQUESTED', 'CONFIRMED')
				order by scheduled_start_at, id for update
				""").param("userId", userId).param("now", databaseInstant(now))
				.query((row, ignored) -> new UserAppointmentHold(row.getObject("id", UUID.class),
						row.getObject("service_credit_id", UUID.class), row.getString("status")))
				.list();
	}

	private OffsetDateTime databaseInstant(Instant instant) {
		return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

	record SpecialistAppointmentHold(UUID id, UUID creditId, UUID userId, String status) {
	}

	record UserAppointmentHold(UUID id, UUID creditId, String status) {
	}
}
