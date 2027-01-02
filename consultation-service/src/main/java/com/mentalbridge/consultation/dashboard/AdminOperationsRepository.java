package com.mentalbridge.consultation.dashboard;

import java.util.HashMap;
import java.util.Map;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class AdminOperationsRepository {

	private final JdbcClient jdbc;

	AdminOperationsRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	Map<String, Long> countSpecialistsByApprovalStatus() {
		Map<String, Long> specialistCounts = new HashMap<>();
		jdbc.sql("select approval_status, count(*) as cnt from specialist_profile group by approval_status")
				.query((row, ignored) -> {
					specialistCounts.put(row.getString("approval_status"), row.getLong("cnt"));
					return null;
				})
				.list();
		return specialistCounts;
	}

	long countAppointments() {
		return jdbc.sql("select count(*) from appointment").query(Long.class).single();
	}

	Map<String, Long> countAppointmentsByStatus() {
		Map<String, Long> appointmentCounts = new HashMap<>();
		jdbc.sql("select status, count(*) as cnt from appointment group by status")
				.query((row, ignored) -> {
					appointmentCounts.put(row.getString("status"), row.getLong("cnt"));
					return null;
				})
				.list();
		return appointmentCounts;
	}

	Map<String, Long> countAppointmentsBySessionOutcome() {
		Map<String, Long> outcomeCounts = new HashMap<>();
		jdbc.sql("select session_outcome, count(*) as cnt from appointment where session_outcome is not null group by session_outcome")
				.query((row, ignored) -> {
					outcomeCounts.put(row.getString("session_outcome"), row.getLong("cnt"));
					return null;
				})
				.list();
		return outcomeCounts;
	}
}
