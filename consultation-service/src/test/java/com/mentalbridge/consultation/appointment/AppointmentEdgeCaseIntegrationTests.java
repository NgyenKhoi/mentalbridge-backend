package com.mentalbridge.consultation.appointment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.consultation.ConsultationTestProperties;
import com.mentalbridge.consultation.TestcontainersConfiguration;
import com.mentalbridge.consultation.shared.ApiException;

/** MB-1541: one test per Report5 Unit Test UTCID for appointments, decisions and chat settlement. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class AppointmentEdgeCaseIntegrationTests extends ConsultationTestProperties {

	@Autowired MockMvc mvc;
	@Autowired JdbcClient jdbc;
	@Autowired ObjectMapper json;
	@Autowired AppointmentDecisionService decisions;
	@Autowired ChatSessionSettlementService settlements;

	@Test
	void mb069Utcid03RequestWithoutAvailableCreditIsRejected() throws Exception {
		var userId = userWithoutAvailableCredit();
		mvc.perform(post("/api/v1/appointments").with(user(userId))
				.header("Idempotency-Key", "no-credit-request-0001").contentType(MediaType.APPLICATION_JSON)
				.content(body(chatSlot(UUID.randomUUID(), Instant.now().plusSeconds(86_400)))))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("APPOINTMENT_CREDIT_UNAVAILABLE"));
	}

	@Test
	void mb069Utcid04RequestForUnknownSlotIsNotFound() throws Exception {
		mvc.perform(post("/api/v1/appointments").with(user(paidUser()))
				.header("Idempotency-Key", "unknown-slot-request-01").contentType(MediaType.APPLICATION_JSON)
				.content(body(UUID.randomUUID())))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("APPOINTMENT_SLOT_NOT_FOUND"));
	}

	@Test
	void mb069Utcid05RequestWithoutAuthenticationIsUnauthorized() throws Exception {
		mvc.perform(post("/api/v1/appointments")
				.header("Idempotency-Key", "anonymous-request-0001").contentType(MediaType.APPLICATION_JSON)
				.content(body(UUID.randomUUID())))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
	}

	@Test
	void mb070Utcid03FailedCreditHoldLeavesNoAppointmentAndKeepsTheSlotBookable() throws Exception {
		var userId = userWithoutAvailableCredit();
		var slotId = chatSlot(UUID.randomUUID(), Instant.now().plusSeconds(86_400));
		mvc.perform(post("/api/v1/appointments").with(user(userId))
				.header("Idempotency-Key", "failed-hold-request-01").contentType(MediaType.APPLICATION_JSON)
				.content(body(slotId)))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("APPOINTMENT_CREDIT_UNAVAILABLE"));

		assertThat(jdbc.sql("select count(*) from appointment where availability_slot_id=:id").param("id", slotId)
				.query(Long.class).single()).isZero();
		mvc.perform(get("/api/v1/bookable-slots").with(user(userId)))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.items[?(@.id == '%s')]".formatted(slotId)).isNotEmpty());
	}

	@Test
	void mb071Utcid03SpecialistListIsBoundedWithoutCursor() throws Exception {
		var fixture = requestedAppointment();
		jdbc.sql("""
				insert into appointment (
				 id, user_account_id, specialist_account_id, availability_slot_id, service_credit_id,
				 status, modality, scheduled_start_at, scheduled_end_at, display_timezone,
				 requested_at, decision_deadline_at, idempotency_key, decided_at, decision_reason,
				 created_at, updated_at, version
				)
				select gen_random_uuid(), seed.user_account_id, seed.specialist_account_id,
				       seed.availability_slot_id, seed.service_credit_id, 'REJECTED', seed.modality,
				       seed.scheduled_start_at + series.number * interval '1 minute',
				       seed.scheduled_end_at + series.number * interval '1 minute',
				       seed.display_timezone, seed.requested_at, seed.decision_deadline_at,
				       'bounded-list-' || lpad(series.number::text, 3, '0'), now(),
				       'SPECIALIST_REJECTED', now(), now(), 1
				from appointment seed cross join generate_series(1, 100) series(number)
				where seed.id=:appointmentId
				""").param("appointmentId", fixture.appointmentId()).update();

		mvc.perform(get("/api/v1/specialist/appointments").with(specialist(fixture.specialistId()))
				.param("cursor", "ignored-cursor"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.count").value(100))
				.andExpect(jsonPath("$.items.length()").value(100))
				.andExpect(jsonPath("$.items[0].id").value(fixture.appointmentId().toString()))
				.andExpect(jsonPath("$.nextCursor").doesNotExist());
	}

	@Test
	void mb071Utcid05UserRoleCannotReadSpecialistAppointments() throws Exception {
		mvc.perform(get("/api/v1/specialist/appointments").with(user(UUID.randomUUID())))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.code").value("CONSULTATION_ROLE_REQUIRED"));
	}

	@Test
	void mb073Utcid03RejectingAnAlreadyDecidedRequestConflicts() throws Exception {
		var fixture = requestedAppointment();
		decisions.accept(fixture.specialistId(), fixture.appointmentId(), 0, "accept-before-reject-0001");

		mvc.perform(post("/api/v1/specialist/appointments/{id}/reject", fixture.appointmentId())
				.with(specialist(fixture.specialistId())).header("If-Match", "\"1\"")
				.header("Idempotency-Key", "reject-after-accept-0001"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("APPOINTMENT_NOT_DECISION_ELIGIBLE"));
		assertThat(appointmentStatus(fixture.appointmentId())).isEqualTo("CONFIRMED");
		assertThat(creditState(fixture.creditId())).isEqualTo("HELD");
	}

	@Test
	void mb073Utcid04OtherSpecialistCannotReject() throws Exception {
		var fixture = requestedAppointment();
		mvc.perform(post("/api/v1/specialist/appointments/{id}/reject", fixture.appointmentId())
				.with(specialist(UUID.randomUUID())).header("If-Match", "\"0\"")
				.header("Idempotency-Key", "foreign-reject-command-01"))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.code").value("APPOINTMENT_NOT_ASSIGNED"));
		assertThat(appointmentStatus(fixture.appointmentId())).isEqualTo("REQUESTED");
		assertThat(creditState(fixture.creditId())).isEqualTo("HELD");
	}

	@Test
	void mb073Utcid05RejectWithStaleVersionFailsPrecondition() throws Exception {
		var fixture = requestedAppointment();
		mvc.perform(post("/api/v1/specialist/appointments/{id}/reject", fixture.appointmentId())
				.with(specialist(fixture.specialistId())).header("If-Match", "\"3\"")
				.header("Idempotency-Key", "stale-reject-command-001"))
				.andExpect(status().isPreconditionFailed())
				.andExpect(jsonPath("$.code").value("APPOINTMENT_VERSION_MISMATCH"));
		assertThat(appointmentStatus(fixture.appointmentId())).isEqualTo("REQUESTED");
		assertThat(creditState(fixture.creditId())).isEqualTo("HELD");
	}

	@Test
	void mb074Utcid03ConfirmedAppointmentIsNotExpiredAtTheFormerDeadline() throws Exception {
		var fixture = requestedAppointment();
		decisions.accept(fixture.specialistId(), fixture.appointmentId(), 0, "accept-before-deadline-001");
		jdbc.sql("""
				update appointment set requested_at=now()-interval '25 hours', decision_deadline_at=now()-interval '1 hour'
				where id=:id
				""").param("id", fixture.appointmentId()).update();

		assertThat(decisions.dueRequestIds(new UUID(0, 0))).doesNotContain(fixture.appointmentId());
		assertThat(decisions.expire(fixture.appointmentId())).isFalse();
		assertThat(appointmentStatus(fixture.appointmentId())).isEqualTo("CONFIRMED");
		assertThat(creditState(fixture.creditId())).isEqualTo("HELD");
		assertThat(jdbc.sql("""
				select count(*) from service_credit_ledger where appointment_id=:id and event_type='RELEASED'
				""").param("id", fixture.appointmentId()).query(Long.class).single()).isZero();
	}

	@Test
	void mb076Utcid04StaleOrInactiveSourceCannotBeReplaced() throws Exception {
		var fixture = requestedAppointment();
		var replacementSlot = chatSlot(fixture.specialistId(), Instant.now().plusSeconds(90_000));
		mvc.perform(replace(fixture.userId(), replacementSlot, fixture.appointmentId(), "\"5\"", "stale-source-replace-01"))
				.andExpect(status().isPreconditionFailed())
				.andExpect(jsonPath("$.code").value("APPOINTMENT_VERSION_MISMATCH"));

		mvc.perform(post("/api/v1/appointments/{id}/cancel", fixture.appointmentId()).with(user(fixture.userId()))
				.header("If-Match", "\"0\"").header("Idempotency-Key", "cancel-before-replace-01"))
				.andExpect(status().isOk());
		mvc.perform(replace(fixture.userId(), replacementSlot, fixture.appointmentId(), "\"1\"", "inactive-source-replace"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("APPOINTMENT_REPLACEMENT_NOT_ACTIVE"));
		assertThat(jdbc.sql("select count(*) from appointment where availability_slot_id=:id")
				.param("id", replacementSlot).query(Long.class).single()).isZero();
	}

	@Test
	void mb076Utcid05UnknownOrForeignSourceIsNotFound() throws Exception {
		var foreign = requestedAppointment();
		var userId = paidUser();
		var replacementSlot = chatSlot(UUID.randomUUID(), Instant.now().plusSeconds(90_000));
		mvc.perform(replace(userId, replacementSlot, UUID.randomUUID(), "\"0\"", "unknown-source-replace-1"))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("APPOINTMENT_REPLACEMENT_NOT_FOUND"));
		mvc.perform(replace(userId, replacementSlot, foreign.appointmentId(), "\"0\"", "foreign-source-replace-1"))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("APPOINTMENT_REPLACEMENT_NOT_FOUND"));
		assertThat(appointmentStatus(foreign.appointmentId())).isEqualTo("REQUESTED");
	}

	@Test
	void mb077Utcid03NoUpcomingAppointmentsReturnsEmptyList() throws Exception {
		mvc.perform(get("/api/v1/appointments").with(user(paidUser())))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.count").value(0))
				.andExpect(jsonPath("$.items").isEmpty());
	}

	@Test
	void mb078Utcid04UnknownOrForeignAppointmentIsAbsentFromOwnerList() throws Exception {
		var own = requestedAppointment();
		var foreign = requestedAppointment();
		mvc.perform(get("/api/v1/appointments").with(user(own.userId())))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.count").value(1))
				.andExpect(jsonPath("$.items[0].id").value(own.appointmentId().toString()))
				.andExpect(jsonPath("$.items[?(@.id == '%s')]".formatted(foreign.appointmentId())).isEmpty());
	}

	@Test
	void mb079Utcid03EmptyAppointmentHistoryReturnsEmptyList() throws Exception {
		mvc.perform(get("/api/v1/appointments").with(user(UUID.randomUUID())))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.count").value(0))
				.andExpect(jsonPath("$.items").isEmpty())
				.andExpect(jsonPath("$.generatedAt").isNotEmpty());
	}

	@Test
	void mb082Utcid04ForeignActorEvidenceCannotStartOrEndAnotherSession() throws Exception {
		var fixture = requestedAppointment();
		decisions.accept(fixture.specialistId(), fixture.appointmentId(), 0, "accept-foreign-evidence-01");
		setSchedule(fixture.appointmentId(), Instant.now().minusSeconds(60));
		var body = """
				{"evidenceId":"%s","type":"ACCEPTED_MESSAGE","occurredAt":"%s","messageId":"%s"}
				""".formatted(UUID.randomUUID(), Instant.now(), UUID.randomUUID());

		for (var foreignActor : List.of(user(UUID.randomUUID()), specialist(UUID.randomUUID()),
				specialist(fixture.userId()))) {
			mvc.perform(post("/internal/v1/appointments/{id}/chat-evidence", fixture.appointmentId())
					.header("X-MentalBridge-Service-Token", EVIDENCE_SERVICE_TOKEN).with(foreignActor)
					.contentType(MediaType.APPLICATION_JSON).content(body))
					.andExpect(status().isNotFound())
					.andExpect(jsonPath("$.code").value("APPOINTMENT_CHAT_NOT_FOUND"));
		}
		assertThat(appointmentStatus(fixture.appointmentId())).isEqualTo("CONFIRMED");
		assertThat(jdbc.sql("select count(*) from appointment_chat_evidence where appointment_id=:id")
				.param("id", fixture.appointmentId()).query(Long.class).single()).isZero();
	}

	@Test
	void mb084Utcid05CompletionThatCannotConsumeTheHeldCreditConflictsAndRollsBack() throws Exception {
		var fixture = requestedAppointment();
		decisions.accept(fixture.specialistId(), fixture.appointmentId(), 0, "accept-unconsumable-credit-01");
		// Break the hold before the schedule is due so the background settlement cannot consume it first.
		jdbc.sql("update service_credit set state='AVAILABLE', appointment_id=null where id=:id")
				.param("id", fixture.creditId()).update();
		var start = Instant.now().minusSeconds(66 * 60);
		// Evidence lands before the schedule turns due, so a concurrent scheduler tick (PT15S, enabled in tests)
		// can only reach the same COMPLETED decision and hit the same consume conflict, rolled back.
		insertCompletionEvidence(fixture, start);
		setSchedule(fixture.appointmentId(), start);
		try {
			settlements.end(fixture.appointmentId());
			assertThatThrownBy(() -> settlements.settle(fixture.appointmentId()))
					.isInstanceOfSatisfying(ApiException.class, exception -> {
						assertThat(exception.status()).isEqualTo(HttpStatus.CONFLICT);
						assertThat(exception.code()).isEqualTo("SERVICE_CREDIT_TRANSITION_CONFLICT");
					});

			assertThat(appointmentStatus(fixture.appointmentId())).isEqualTo("SESSION_ENDED");
			assertThat(jdbc.sql("select completion_fact_id from appointment where id=:id")
					.param("id", fixture.appointmentId()).query(UUID.class).optional()).isEmpty();
			assertThat(creditState(fixture.creditId())).isEqualTo("AVAILABLE");
			assertThat(jdbc.sql("select count(*) from specialist_earning where appointment_id=:id")
					.param("id", fixture.appointmentId()).query(Long.class).single()).isZero();
		}
		finally {
			// Restore a consistent hold so later scheduler ticks in this shared context settle it cleanly.
			jdbc.sql("update service_credit set state='HELD', appointment_id=:appointmentId where id=:id")
					.param("appointmentId", fixture.appointmentId()).param("id", fixture.creditId()).update();
		}
	}

	@Test
	void mb088Utcid03AdminMonitoringWithNothingToFollowUpReturnsEmptyPage() throws Exception {
		var now = Instant.now();
		mvc.perform(get("/api/v1/admin/appointments").with(admin())
				.param("from", now.minusSeconds(86_400).toString()).param("to", now.plusSeconds(86_400).toString())
				.param("userAccountId", UUID.randomUUID().toString()))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.source").value("CONSULTATION"))
				.andExpect(jsonPath("$.count").value(0))
				.andExpect(jsonPath("$.items").isEmpty())
				.andExpect(jsonPath("$.nextCursor").doesNotExist());
	}

	private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder replace(UUID userId,
			UUID slotId, UUID sourceId, String ifMatch, String key) {
		return post("/api/v1/appointments").with(user(userId)).header("If-Match", ifMatch)
				.header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
				.content("{\"slotId\":\"%s\",\"modality\":\"IN_APP_CHAT\",\"replacesAppointmentId\":\"%s\"}"
						.formatted(slotId, sourceId));
	}

	private Fixture requestedAppointment() throws Exception {
		var userId = paidUser();
		var specialistId = UUID.randomUUID();
		var slotId = chatSlot(specialistId, Instant.now().plusSeconds(86_400));
		var result = mvc.perform(post("/api/v1/appointments").with(user(userId))
				.header("Idempotency-Key", "edge-request-" + UUID.randomUUID())
				.contentType(MediaType.APPLICATION_JSON).content(body(slotId)))
				.andExpect(status().isCreated()).andReturn();
		var created = json.readTree(result.getResponse().getContentAsByteArray());
		return new Fixture(UUID.fromString(created.get("id").asText()), userId, specialistId,
				UUID.fromString(created.get("heldCreditId").asText()));
	}

	private UUID paidUser() {
		var id = UUID.randomUUID();
		var now = Instant.now();
		jdbc.sql("""
				insert into current_service_entitlement (
				 account_id, package_code, source, source_reference, effective_from, effective_until, policy_version
				) values (:id, 'PLUS', 'PAID', :reference, :from, :until, 'service-entitlement-v1')
				""").param("id", id).param("reference", "paid-" + id)
				.param("from", Timestamp.from(now.minusSeconds(60)))
				.param("until", Timestamp.from(now.plusSeconds(2_592_000))).update();
		establishPaidEntitlement(jdbc, id);
		return id;
	}

	private UUID userWithoutAvailableCredit() throws Exception {
		var userId = paidUser();
		mvc.perform(get("/api/v1/service-credits").with(user(userId))).andExpect(status().isOk());
		jdbc.sql("""
				update service_credit set state='EXPIRED'
				where period_id in (select id from service_credit_period where account_id=:userId)
				""").param("userId", userId).update();
		mvc.perform(get("/api/v1/service-credits").with(user(userId))).andExpect(status().isOk())
				.andExpect(jsonPath("$.balance.available").value(0));
		return userId;
	}

	private UUID chatSlot(UUID specialistId, Instant start) {
		jdbc.sql("""
				insert into specialist_profile (
				 account_id, display_name, biography, years_experience, timezone, approval_status,
				 submitted_at, reviewed_at, reviewed_by
				) values (:id, 'Specialist', 'Appointment edge-case profile', 5, 'Asia/Ho_Chi_Minh',
				 'APPROVED', now(), now(), :admin) on conflict (account_id) do nothing
				""").param("id", specialistId).param("admin", UUID.randomUUID()).update();
		var slotId = UUID.randomUUID();
		jdbc.sql("""
				insert into availability_slot (
				 id, specialist_account_id, start_at, end_at, timezone, modality, idempotency_key, created_at, updated_at
				) values (:id, :specialistId, :startAt, :endAt, 'Asia/Ho_Chi_Minh', 'IN_APP_CHAT', :key, now(), now())
				""").param("id", slotId).param("specialistId", specialistId).param("startAt", Timestamp.from(start))
				.param("endAt", Timestamp.from(start.plusSeconds(3_600))).param("key", "slot-key-" + slotId).update();
		return slotId;
	}

	private void setSchedule(UUID appointmentId, Instant start) {
		var deadline = start.minusSeconds(60);
		jdbc.sql("""
				update appointment
				set requested_at=:requestedAt, decision_deadline_at=:deadline,
				    scheduled_start_at=:startAt, scheduled_end_at=:endAt
				where id=:id
				""").param("requestedAt", Timestamp.from(deadline.minusSeconds(60)))
				.param("deadline", Timestamp.from(deadline)).param("startAt", Timestamp.from(start))
				.param("endAt", Timestamp.from(start.plusSeconds(3_600))).param("id", appointmentId).update();
	}

	private void insertCompletionEvidence(Fixture fixture, Instant start) {
		evidence(fixture.appointmentId(), fixture.userId(), "USER", "CHECK_IN", null, null, start);
		evidence(fixture.appointmentId(), fixture.specialistId(), "SPECIALIST", "CHECK_IN", null, null, start);
		evidence(fixture.appointmentId(), fixture.userId(), "USER", "ACCEPTED_MESSAGE", null, UUID.randomUUID(),
				start.plusSeconds(30));
		evidence(fixture.appointmentId(), fixture.specialistId(), "SPECIALIST", "ACCEPTED_MESSAGE", null,
				UUID.randomUUID(), start.plusSeconds(45));
		for (int minute = 0; minute < 30; minute++) {
			var intervalStart = start.plusSeconds(minute * 60L);
			evidence(fixture.appointmentId(), fixture.userId(), "USER", "PRESENCE_INTERVAL", intervalStart, null,
					intervalStart.plusSeconds(60));
			evidence(fixture.appointmentId(), fixture.specialistId(), "SPECIALIST", "PRESENCE_INTERVAL", intervalStart,
					null, intervalStart.plusSeconds(60));
		}
	}

	private void evidence(UUID appointmentId, UUID actorId, String role, String type, Instant intervalStart,
			UUID messageId, Instant occurredAt) {
		jdbc.sql("""
				insert into appointment_chat_evidence (
				 id, appointment_id, evidence_id, participant_account_id, participant_role,
				 evidence_type, interval_started_at, message_id, occurred_at, received_at
				) values (:id, :appointmentId, :evidenceId, :actorId, :role,
				 :type, :intervalStart, :messageId, :occurredAt, now())
				""").param("id", UUID.randomUUID()).param("appointmentId", appointmentId)
				.param("evidenceId", UUID.randomUUID()).param("actorId", actorId).param("role", role)
				.param("type", type).param("intervalStart", intervalStart == null ? null : Timestamp.from(intervalStart))
				.param("messageId", messageId).param("occurredAt", Timestamp.from(occurredAt)).update();
	}

	private String appointmentStatus(UUID appointmentId) {
		return jdbc.sql("select status from appointment where id=:id").param("id", appointmentId)
				.query(String.class).single();
	}

	private String creditState(UUID creditId) {
		return jdbc.sql("select state from service_credit where id=:id").param("id", creditId)
				.query(String.class).single();
	}

	private String body(UUID slotId) {
		return "{\"slotId\":\"%s\",\"modality\":\"IN_APP_CHAT\"}".formatted(slotId);
	}

	private RequestPostProcessor user(UUID id) {
		return actor(id, "USER");
	}

	private RequestPostProcessor specialist(UUID id) {
		return actor(id, "SPECIALIST");
	}

	private RequestPostProcessor admin() {
		return actor(UUID.randomUUID(), "ADMIN");
	}

	private RequestPostProcessor actor(UUID id, String role) {
		return jwt().jwt(token -> token.subject(id.toString()).claim("roles", List.of(role)))
				.authorities(new SimpleGrantedAuthority("ROLE_" + role));
	}

	private record Fixture(UUID appointmentId, UUID userId, UUID specialistId, UUID creditId) {
	}
}
