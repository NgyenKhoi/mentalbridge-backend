package com.mentalbridge.consultation.appointment;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class AppointmentRepository {

	private final JdbcClient jdbc;

	AppointmentRepository(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	Optional<AppointmentResponse> findOwnedByCommand(UUID userId, String key) {
		return jdbc.sql("""
				select a.*, p.display_name, case when c.appointment_id=a.id or c.state='REVOKED' then c.state else 'AVAILABLE' end as credit_state,
				       replacement.id as replaced_by_appointment_id
				from appointment a
				join specialist_profile p on p.account_id=a.specialist_account_id
				join service_credit c on c.id=a.service_credit_id
				left join appointment replacement on replacement.replaces_appointment_id=a.id
				where a.user_account_id=:userId and a.idempotency_key=:key
				""").param("userId", userId).param("key", key).query(AppointmentRowMapper::map).optional()
				.map(this::withHistory);
	}

	AppointmentResponse findOwned(UUID userId, UUID id) {
		var appointment = jdbc.sql("""
				select a.*, p.display_name, case when c.appointment_id=a.id or c.state='REVOKED' then c.state else 'AVAILABLE' end as credit_state,
				       replacement.id as replaced_by_appointment_id
				from appointment a
				join specialist_profile p on p.account_id=a.specialist_account_id
				join service_credit c on c.id=a.service_credit_id
				left join appointment replacement on replacement.replaces_appointment_id=a.id
				where a.user_account_id=:userId and a.id=:id
				""").param("userId", userId).param("id", id).query(AppointmentRowMapper::map).single();
		return withHistory(appointment);
	}

	AppointmentResponse findAssigned(UUID appointmentId, UUID specialistId) {
		var appointment = jdbc.sql("""
				select a.*, p.display_name, case when c.appointment_id=a.id or c.state='REVOKED' then c.state else 'AVAILABLE' end as credit_state,
				       replacement.id as replaced_by_appointment_id
				from appointment a
				join specialist_profile p on p.account_id=a.specialist_account_id
				join service_credit c on c.id=a.service_credit_id
				left join appointment replacement on replacement.replaces_appointment_id=a.id
				where a.id=:appointmentId and a.specialist_account_id=:specialistId
				""").param("appointmentId", appointmentId).param("specialistId", specialistId)
				.query(AppointmentRowMapper::map).single();
		return withHistory(appointment);
	}

	List<AppointmentResponse> listOwned(UUID userId, UUID originatingPlanActionId, int limit) {
		var filter = originatingPlanActionId == null ? "" : " and a.originating_plan_action_id=:originatingPlanActionId";
		var statement = jdbc.sql("""
				select a.*, p.display_name, case when c.appointment_id=a.id or c.state='REVOKED' then c.state else 'AVAILABLE' end as credit_state,
				       replacement.id as replaced_by_appointment_id
				from appointment a
				join specialist_profile p on p.account_id=a.specialist_account_id
				join service_credit c on c.id=a.service_credit_id
				left join appointment replacement on replacement.replaces_appointment_id=a.id
				where a.user_account_id=:userId
				%s
				order by a.scheduled_start_at desc, a.id desc limit :limit
				""".formatted(filter)).param("userId", userId).param("limit", limit);
		if (originatingPlanActionId != null) {
			statement = statement.param("originatingPlanActionId", originatingPlanActionId);
		}
		return withHistory(statement.query(AppointmentRowMapper::map).list());
	}

	List<AppointmentResponse> listAssigned(UUID specialistId, Instant now, int limit) {
		var items = jdbc.sql("""
				select a.*, p.display_name, case when c.appointment_id=a.id or c.state='REVOKED' then c.state else 'AVAILABLE' end as credit_state,
				       replacement.id as replaced_by_appointment_id
				from appointment a
				join specialist_profile p on p.account_id=a.specialist_account_id
				join service_credit c on c.id=a.service_credit_id
				left join appointment replacement on replacement.replaces_appointment_id=a.id
				where a.specialist_account_id=:specialistId
				order by case when a.status='REQUESTED' then 0 when a.scheduled_start_at>=:now then 1 else 2 end,
				         case when a.status='REQUESTED' then a.decision_deadline_at end,
				         case when a.scheduled_start_at>=:now then a.scheduled_start_at end,
				         a.scheduled_start_at desc, a.id
				limit :limit
				""").param("specialistId", specialistId).param("now", database(now)).param("limit", limit)
				.query(AppointmentRowMapper::map).list();
		return withHistory(items);
	}

	List<AppointmentResponse.BookableSlot> bookableSlots(Instant from, Instant to, boolean videoEnabled) {
		return jdbc.sql("""
				select s.id, s.specialist_account_id, p.display_name, s.start_at, s.end_at, s.timezone, s.modality
				from availability_slot s join specialist_profile p on p.account_id=s.specialist_account_id
				where s.status='ACTIVE' and p.approval_status='APPROVED'
				and s.end_at>:from and s.start_at<:to
				and not exists (select 1 from appointment a where a.availability_slot_id=s.id and a.status in (:blockingStatuses))
				and (s.modality<>'IN_APP_VIDEO' or :videoEnabled)
				order by s.start_at, s.id limit 200
				""").param("from", database(from)).param("to", database(to))
				.param("videoEnabled", videoEnabled)
				.param("blockingStatuses", AppointmentService.SLOT_BLOCKING_STATUSES)
				.query((row, ignored) -> new AppointmentResponse.BookableSlot(row.getObject("id", UUID.class),
						row.getObject("specialist_account_id", UUID.class), row.getString("display_name"),
						row.getTimestamp("start_at").toInstant(), row.getTimestamp("end_at").toInstant(),
						row.getString("timezone"), AppointmentModality.valueOf(row.getString("modality")))).list();
	}

	Optional<UUID> findSlotSpecialist(UUID slotId) {
		return jdbc.sql("select specialist_account_id from availability_slot where id=:slotId")
				.param("slotId", slotId).query(UUID.class).optional();
	}

	Optional<Slot> lockSlot(UUID slotId, UUID specialistId) {
		return jdbc.sql("""
				select specialist_account_id, start_at, end_at, timezone, modality, status
				from availability_slot where id=:slotId and specialist_account_id=:specialistId for update
				""").param("slotId", slotId).param("specialistId", specialistId).query((row, ignored) -> new Slot(
				row.getObject("specialist_account_id", UUID.class), row.getTimestamp("start_at").toInstant(),
				row.getTimestamp("end_at").toInstant(), row.getString("timezone"),
				AppointmentModality.valueOf(row.getString("modality")), row.getString("status"))).optional();
	}

	boolean slotHeld(UUID slotId) {
		return jdbc.sql("select exists(select 1 from appointment where availability_slot_id=:slotId and status in (:blockingStatuses))")
				.param("slotId", slotId).param("blockingStatuses", AppointmentService.SLOT_BLOCKING_STATUSES).query(Boolean.class).single();
	}

	Optional<Replacement> lockReplacement(UUID userId, UUID appointmentId) {
		return jdbc.sql("""
				select a.id, a.service_credit_id, a.status, a.scheduled_start_at, a.version,
				       a.originating_plan_action_id,
				       p.period_start, p.period_end
				from appointment a
				join service_credit c on c.id=a.service_credit_id
				join service_credit_period p on p.id=c.period_id
				where a.id=:appointmentId and a.user_account_id=:userId
				for update of a
				""").param("appointmentId", appointmentId).param("userId", userId)
				.query((row, ignored) -> new Replacement(row.getObject("id", UUID.class),
						row.getObject("service_credit_id", UUID.class), row.getString("status"),
						row.getTimestamp("scheduled_start_at").toInstant(), row.getLong("version"),
						row.getObject("originating_plan_action_id", UUID.class),
						row.getTimestamp("period_start").toInstant(), row.getTimestamp("period_end").toInstant()))
				.optional();
	}

	Optional<OriginReference> findPlanActionOrigin(UUID userId, UUID appointmentId) {
		return jdbc.sql("""
				select originating_plan_action_id
				from appointment
				where id=:appointmentId and user_account_id=:userId
				""").param("appointmentId", appointmentId).param("userId", userId)
				.query((row, ignored) -> new OriginReference(row.getObject("originating_plan_action_id", UUID.class)))
				.optional();
	}

	Optional<UUID> lockAvailableCredit(UUID userId, Instant appointmentStart, Instant now) {
		return jdbc.sql("""
				select c.id from service_credit c join service_credit_period p on p.id=c.period_id
				where p.account_id=:userId and c.state='AVAILABLE'
				and p.period_start<=:now and p.period_end>:now and p.period_end>:appointmentStart
				order by p.period_end, c.ordinal for update of c skip locked limit 1
				""").param("userId", userId).param("now", database(now))
				.param("appointmentStart", database(appointmentStart)).query(UUID.class).optional();
	}

	void insertRequested(UUID appointmentId, UUID userId, UUID slotId, Slot slot, UUID creditId,
			AppointmentModality modality, Instant now, Instant deadline, String idempotencyKey,
			UUID replacesAppointmentId, UUID originatingPlanActionId) {
		jdbc.sql("""
				insert into appointment (
				 id, user_account_id, specialist_account_id, availability_slot_id, service_credit_id,
				 status, modality, scheduled_start_at, scheduled_end_at, display_timezone,
				 requested_at, decision_deadline_at, idempotency_key, replaces_appointment_id,
				 originating_plan_action_id, created_at, updated_at
				) values (
				 :id, :userId, :specialistId, :slotId, :creditId,
				 'REQUESTED', :modality, :startAt, :endAt, :timezone,
				 :now, :deadline, :key, :replacesAppointmentId, :originatingPlanActionId, :now, :now
				)
				""").param("id", appointmentId).param("userId", userId)
				.param("specialistId", slot.specialistId()).param("slotId", slotId).param("creditId", creditId)
				.param("modality", modality.name()).param("startAt", database(slot.startAt()))
				.param("endAt", database(slot.endAt())).param("timezone", slot.timezone())
				.param("now", database(now)).param("deadline", database(deadline)).param("key", idempotencyKey)
				.param("replacesAppointmentId", replacesAppointmentId)
				.param("originatingPlanActionId", originatingPlanActionId).update();
	}

	boolean userCancellationRecorded(UUID userId, UUID appointmentId, String key, String reason) {
		return jdbc.sql("""
				select exists(
				  select 1 from appointment_status_history history
				  join appointment appointment on appointment.id=history.appointment_id
				  where history.appointment_id=:appointmentId and history.idempotency_key=:key
				    and history.changed_by=:userId and history.reason=:reason
				    and appointment.user_account_id=:userId
				)
				""").param("appointmentId", appointmentId).param("key", key).param("userId", userId)
				.param("reason", reason).query(Boolean.class).single();
	}

	Optional<CancellationHold> lockForUserCancellation(UUID userId, UUID appointmentId) {
		return jdbc.sql("""
				select a.id, a.service_credit_id, a.status, a.scheduled_start_at, a.version
				from appointment a join service_credit credit on credit.id=a.service_credit_id
				where a.id=:id and a.user_account_id=:userId
				for update of a, credit
				""").param("id", appointmentId).param("userId", userId)
				.query((row, ignored) -> new CancellationHold(row.getObject("id", UUID.class),
						row.getObject("service_credit_id", UUID.class), row.getString("status"),
						row.getTimestamp("scheduled_start_at").toInstant(), row.getLong("version")))
				.optional();
	}

	List<UUID> dueRequestIds(Instant now, UUID after, int limit) {
		return jdbc.sql("""
				select id from appointment
				where status='REQUESTED' and decision_deadline_at<=:now and id>:after
				order by id limit :limit
				""").param("now", database(now)).param("after", after).param("limit", limit)
				.query(UUID.class).list();
	}

	Optional<DecisionHold> lockForDecision(UUID appointmentId) {
		return jdbc.sql("""
				select a.id, a.user_account_id, a.specialist_account_id, a.service_credit_id,
				       a.status, a.decision_deadline_at, a.version,
				       c.state as credit_state, c.appointment_id as credit_appointment_id
				from appointment a join service_credit c on c.id=a.service_credit_id
				where a.id=:id for update of a, c
				""").param("id", appointmentId).query((row, ignored) -> new DecisionHold(
					row.getObject("id", UUID.class), row.getObject("user_account_id", UUID.class),
					row.getObject("specialist_account_id", UUID.class), row.getObject("service_credit_id", UUID.class),
					row.getString("status"), row.getTimestamp("decision_deadline_at").toInstant(), row.getLong("version"),
					row.getString("credit_state"), row.getObject("credit_appointment_id", UUID.class)))
				.optional();
	}

	Optional<DecisionCommand> findDecisionCommand(UUID appointmentId, String key, UUID specialistId) {
		return jdbc.sql("""
				select h.to_status, h.reason from appointment_status_history h
				join appointment a on a.id=h.appointment_id
				where h.appointment_id=:appointmentId and h.idempotency_key=:key
				  and h.changed_by=:specialistId and a.specialist_account_id=:specialistId
				""").param("appointmentId", appointmentId).param("key", key).param("specialistId", specialistId)
				.query((row, ignored) -> new DecisionCommand(row.getString("to_status"), row.getString("reason")))
				.optional();
	}

	List<AdminAppointmentResponse.Item> adminSearch(String status, AppointmentModality modality, Instant from,
			Instant to, UUID userAccountId, UUID specialistAccountId, Instant cursorStart, UUID cursorId,
			int fetchLimit) {
		var sql = new StringBuilder("""
				select a.id, a.availability_slot_id, a.user_account_id, a.specialist_account_id,
				       a.status, a.modality, a.scheduled_start_at, a.scheduled_end_at,
				       a.display_timezone, a.requested_at, a.decision_deadline_at, a.decided_at,
				       a.decision_reason, a.cancelled_at, a.cancellation_reason,
				       a.cancellation_credit_outcome, a.session_ended_at, a.session_settled_at,
				       a.session_outcome, a.session_outcome_reason, case when c.appointment_id=a.id or c.state='REVOKED' then c.state else 'AVAILABLE' end as settlement_state,
				       a.updated_at, a.version
				from appointment a
				join service_credit c on c.id=a.service_credit_id
				where a.scheduled_start_at>=:from and a.scheduled_start_at<:to
				""");
		if (status != null) sql.append(" and a.status=:status");
		if (modality != null) sql.append(" and a.modality=:modality");
		if (userAccountId != null) sql.append(" and a.user_account_id=:userAccountId");
		if (specialistAccountId != null) sql.append(" and a.specialist_account_id=:specialistAccountId");
		if (cursorStart != null) {
			sql.append(" and (a.scheduled_start_at<:cursorStart or (a.scheduled_start_at=:cursorStart and a.id<:cursorId))");
		}
		sql.append(" order by a.scheduled_start_at desc, a.id desc limit :fetchLimit");

		var statement = jdbc.sql(sql.toString()).param("from", Timestamp.from(from))
				.param("to", Timestamp.from(to)).param("fetchLimit", fetchLimit);
		if (status != null) statement.param("status", status);
		if (modality != null) statement.param("modality", modality.name());
		if (userAccountId != null) statement.param("userAccountId", userAccountId);
		if (specialistAccountId != null) statement.param("specialistAccountId", specialistAccountId);
		if (cursorStart != null) statement.param("cursorStart", Timestamp.from(cursorStart))
				.param("cursorId", cursorId);

		return statement.query((row, ignored) -> new AdminAppointmentResponse.Item(
				row.getObject("id", UUID.class), row.getObject("availability_slot_id", UUID.class),
				row.getObject("user_account_id", UUID.class), row.getObject("specialist_account_id", UUID.class),
				row.getString("status"), AppointmentModality.valueOf(row.getString("modality")),
				row.getTimestamp("scheduled_start_at").toInstant(), row.getTimestamp("scheduled_end_at").toInstant(),
				row.getString("display_timezone"), row.getTimestamp("requested_at").toInstant(),
				row.getTimestamp("decision_deadline_at").toInstant(), instant(row.getTimestamp("decided_at")),
				row.getString("decision_reason"), instant(row.getTimestamp("cancelled_at")),
				row.getString("cancellation_reason"), row.getString("cancellation_credit_outcome"),
				instant(row.getTimestamp("session_ended_at")), instant(row.getTimestamp("session_settled_at")),
				row.getString("session_outcome"), row.getString("session_outcome_reason"),
				row.getString("settlement_state"), row.getTimestamp("updated_at").toInstant(), row.getLong("version")))
				.list();
	}

	AdminAppointmentQueryService.ProductJourneyCounts productJourney(Instant start, Instant end) {
		return jdbc.sql("""
				select count(*) as requested,
				       count(*) filter (where exists (
				         select 1 from appointment_status_history history
				         where history.appointment_id = appointment.id
				           and history.to_status = 'CONFIRMED'
				           and history.changed_at >= appointment.requested_at
				           and history.changed_at < :to
				       )) as confirmed,
				       count(*) filter (where exists (
				         select 1 from appointment_status_history history
				         where history.appointment_id = appointment.id
				           and history.to_status = 'COMPLETED'
				           and history.changed_at >= appointment.requested_at
				           and history.changed_at < :to
				       )) as completed
				from appointment
				where requested_at >= :from and requested_at < :to
				""").param("from", database(start)).param("to", database(end))
				.query((result, row) -> new AdminAppointmentQueryService.ProductJourneyCounts(result.getLong("requested"),
						result.getLong("confirmed"), result.getLong("completed"))).single();
	}

	Optional<ConsultationBriefAppointmentContext> findBriefContext(UUID appointmentId, UUID actorId,
			boolean user, boolean specialist) {
		return jdbc.sql("""
				select a.id, a.user_account_id, a.specialist_account_id, a.status,
				       a.scheduled_start_at, a.scheduled_end_at, a.version
				from appointment a
				where a.id=:appointmentId
				  and ((:userRole and a.user_account_id=:actorId)
				       or (:specialistRole and a.specialist_account_id=:actorId and exists (
				           select 1 from specialist_profile p
				           where p.account_id=a.specialist_account_id and p.approval_status='APPROVED'
				       )))
				""")
				.param("appointmentId", appointmentId)
				.param("actorId", actorId)
				.param("userRole", user)
				.param("specialistRole", specialist)
				.query((rs, row) -> new ConsultationBriefAppointmentContext(
						rs.getObject("id", UUID.class), rs.getObject("user_account_id", UUID.class),
						rs.getObject("specialist_account_id", UUID.class), rs.getString("status"),
						rs.getTimestamp("scheduled_start_at").toInstant(),
						rs.getTimestamp("scheduled_end_at").toInstant(), rs.getLong("version")))
				.optional();
	}

	Optional<AppointmentNotificationEligibilityService.NotificationEligibility> findNotificationTarget(
			UUID appointmentId) {
		return jdbc.sql("""
				select id, user_account_id, version, status, scheduled_start_at, modality
				from appointment where id=:appointmentId
				""").param("appointmentId", appointmentId).query((result, ignored) ->
				new AppointmentNotificationEligibilityService.NotificationEligibility(
				result.getObject("id", UUID.class), result.getObject("user_account_id", UUID.class),
				result.getLong("version"), result.getString("status"),
				result.getTimestamp("scheduled_start_at").toInstant(),
				AppointmentModality.valueOf(result.getString("modality")), false)).optional();
	}

	Optional<String> findSpecialistApprovalStatus(UUID specialistId) {
		return jdbc.sql("select approval_status from specialist_profile where account_id=:specialistId")
				.param("specialistId", specialistId).query(String.class).optional();
	}

	List<SpecialistClientRelationshipProjection.Item> listSpecialistRelationships(UUID specialistId, Instant now,
			Instant recentSince, int limit) {
		return jdbc.sql("""
				select id, user_account_id, status, modality, scheduled_start_at,
				       scheduled_end_at, version
				from appointment
				where specialist_account_id=:specialistId
				  and status in ('CONFIRMED','IN_PROGRESS','SESSION_ENDED','COMPLETED')
				  and (scheduled_start_at>=:now or scheduled_end_at>=:recentSince)
				order by case when scheduled_start_at>=:now then 0 else 1 end,
				         case when scheduled_start_at>=:now then scheduled_start_at end asc,
				         scheduled_start_at desc, id
				limit :limit
				""").param("specialistId", specialistId).param("now", Timestamp.from(now))
				.param("recentSince", Timestamp.from(recentSince)).param("limit", limit)
				.query((rs, row) -> new SpecialistClientRelationshipProjection.Item(
						rs.getObject("id", UUID.class), rs.getObject("user_account_id", UUID.class),
						rs.getString("status"), AppointmentModality.valueOf(rs.getString("modality")),
						rs.getTimestamp("scheduled_start_at").toInstant(),
						rs.getTimestamp("scheduled_end_at").toInstant(), rs.getLong("version")))
				.list();
	}

	void insertContinuityAudit(UUID specialistId, String outcome, String reason, int count, Instant now) {
		jdbc.sql("""
				insert into specialist_client_continuity_audit (
				 id, specialist_account_id, action, outcome, reason_code, relationship_count, occurred_at
				) values (:id,:specialistId,'LIST',:outcome,:reason,:count,:now)
				""").param("id", UUID.randomUUID()).param("specialistId", specialistId)
				.param("outcome", outcome).param("reason", reason).param("count", count)
				.param("now", Timestamp.from(now)).update();
	}

	private AppointmentResponse withHistory(AppointmentResponse appointment) {
		return withHistory(List.of(appointment)).getFirst();
	}

	private List<AppointmentResponse> withHistory(List<AppointmentResponse> appointments) {
		if (appointments.isEmpty()) return appointments;
		var histories = new LinkedHashMap<UUID, List<AppointmentResponse.HistoryEntry>>();
		appointments.forEach(appointment -> histories.put(appointment.id(), new ArrayList<>()));
		jdbc.sql("""
				select id, appointment_id, from_status, to_status, changed_by, reason,
				       credit_outcome, changed_at
				from (
				  select history.*,
				         row_number() over (
				           partition by appointment_id order by changed_at desc, id desc
				         ) as history_rank
				  from appointment_status_history history
				  where appointment_id in (:appointmentIds)
				) bounded_history
				where history_rank <= 20
				order by changed_at, id
				""").param("appointmentIds", histories.keySet()).query((row, ignored) -> {
			var appointmentId = row.getObject("appointment_id", UUID.class);
			var entry = new AppointmentResponse.HistoryEntry(row.getObject("id", UUID.class),
					row.getString("from_status"), row.getString("to_status"),
					AppointmentRowMapper.actorType(row.getString("reason")), row.getObject("changed_by", UUID.class),
					row.getString("reason"), row.getString("credit_outcome"),
					row.getTimestamp("changed_at").toInstant());
			histories.get(appointmentId).add(entry);
			return appointmentId;
		}).list();
		return appointments.stream().map(appointment -> appointment.withHistory(histories.get(appointment.id()))).toList();
	}

	private OffsetDateTime database(Instant instant) {
		return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

	private Instant instant(Timestamp value) {
		return value == null ? null : value.toInstant();
	}

	record Slot(UUID specialistId, Instant startAt, Instant endAt, String timezone,
			AppointmentModality modality, String status) { }

	record Replacement(UUID appointmentId, UUID creditId, String status, Instant scheduledStartAt,
			long version, UUID originatingPlanActionId, Instant periodStart, Instant periodEnd) { }

	record OriginReference(UUID value) { }

	record CancellationHold(UUID appointmentId, UUID creditId, String status, Instant scheduledStartAt,
			long version) { }

	record DecisionHold(UUID id, UUID userId, UUID specialistId, UUID creditId, String status,
			Instant deadline, long version, String creditState, UUID creditAppointmentId) { }

	record DecisionCommand(String toStatus, String reason) { }
}
