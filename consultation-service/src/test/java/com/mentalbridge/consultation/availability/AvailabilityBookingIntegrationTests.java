package com.mentalbridge.consultation.availability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.mentalbridge.consultation.ConsultationTestProperties;
import com.mentalbridge.consultation.TestcontainersConfiguration;
import com.mentalbridge.consultation.appointment.AppointmentDecisionService;
import com.mentalbridge.consultation.appointment.AppointmentModality;
import com.mentalbridge.consultation.appointment.AppointmentService;

@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class AvailabilityBookingIntegrationTests extends ConsultationTestProperties {

	@Autowired MockMvc mvc;
	@Autowired JdbcClient jdbc;
	@Autowired AvailabilityService availability;
	@Autowired AppointmentService appointments;
	@Autowired AppointmentDecisionService decisions;
	@Autowired PlatformTransactionManager transactions;

	@ParameterizedTest
	@ValueSource(strings = {"REQUESTED", "CONFIRMED", "IN_PROGRESS", "SESSION_ENDED", "COMPLETED"})
	void blockingAppointmentPreventsWithdrawalAndListExposesBookedAndFreeSlots(String appointmentStatus) throws Exception {
		var specialistId = approvedSpecialist();
		var start = Instant.now().plusSeconds(172_800);
		var booked = publish(specialistId, start);
		var free = publish(specialistId, start.plusSeconds(7_200));
		var appointment = appointments.request(paidUser(), UUID.randomUUID().toString(), booked.id(),
				AppointmentModality.IN_APP_CHAT, null, null);
		if (!appointmentStatus.equals("REQUESTED")) {
			decisions.accept(specialistId, appointment.id(), appointment.version(), UUID.randomUUID().toString());
		}
		jdbc.sql("""
				update appointment set status=:status,
				 session_policy_version=case when :status in ('SESSION_ENDED','COMPLETED') then 'chat-session-completion-v1' end,
				 session_ended_at=case when :status in ('SESSION_ENDED','COMPLETED') then scheduled_end_at end,
				 session_settled_at=case when :status='COMPLETED' then scheduled_end_at end,
				 session_outcome=case when :status='COMPLETED' then 'COMPLETED' end,
				 session_outcome_reason=case when :status='COMPLETED' then 'EVIDENCE_REQUIREMENTS_MET' end,
				 completion_fact_id=case when :status='COMPLETED' then gen_random_uuid() end
				where id=:id
				""").param("status", appointmentStatus).param("id", appointment.id()).update();

		mvc.perform(get("/api/v1/availability-slots").with(specialist(specialistId)))
				.andExpect(status().isOk()).andExpect(jsonPath("$.count").value(2))
				.andExpect(jsonPath("$.items[0].id").value(booked.id().toString()))
				.andExpect(jsonPath("$.items[0].booked").value(true))
				.andExpect(jsonPath("$.items[1].id").value(free.id().toString()))
				.andExpect(jsonPath("$.items[1].booked").value(false));
		mvc.perform(delete("/api/v1/availability-slots/{id}", booked.id()).with(specialist(specialistId))
				.header("If-Match", "\"99\""))
				.andExpect(status().isPreconditionFailed())
				.andExpect(jsonPath("$.code").value("AVAILABILITY_SLOT_VERSION_MISMATCH"));
		mvc.perform(delete("/api/v1/availability-slots/{id}", booked.id()).with(specialist(specialistId))
				.header("If-Match", "\"0\""))
				.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("AVAILABILITY_SLOT_BOOKED"));
		assertThat(slotStatus(booked.id())).isEqualTo("ACTIVE");
		assertThat(jdbc.sql("select version from availability_slot where id=:id").param("id", booked.id())
				.query(Long.class).single()).isZero();
		assertThat(jdbc.sql("select withdrawn_at is null from availability_slot where id=:id").param("id", booked.id())
				.query(Boolean.class).single()).isTrue();
		assertThat(jdbc.sql("select status from appointment where id=:id").param("id", appointment.id())
				.query(String.class).single()).isEqualTo(appointmentStatus);

		jdbc.sql("update availability_slot set start_at=now()-interval '2 hours', end_at=now()-interval '1 hour' where id=:id")
				.param("id", booked.id()).update();
		mvc.perform(delete("/api/v1/availability-slots/{id}", booked.id()).with(specialist(specialistId))
				.header("If-Match", "\"0\""))
				.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("AVAILABILITY_SLOT_STALE"));
	}

	@ParameterizedTest
	@ValueSource(strings = {"CANCELLED", "REJECTED"})
	void withdrawalSucceedsAfterAppointmentCancellationOrDecline(String terminalStatus) throws Exception {
		var specialistId = approvedSpecialist();
		var slot = publish(specialistId, Instant.now().plusSeconds(172_800));
		var userId = paidUser();
		var appointment = appointments.request(userId, UUID.randomUUID().toString(), slot.id(),
				AppointmentModality.IN_APP_CHAT, null, null);
		if (terminalStatus.equals("CANCELLED")) {
			appointments.cancel(userId, appointment.id(), appointment.version(), UUID.randomUUID().toString());
		}
		else {
			decisions.reject(specialistId, appointment.id(), appointment.version(), UUID.randomUUID().toString());
		}
		mvc.perform(get("/api/v1/availability-slots").with(specialist(specialistId)))
				.andExpect(status().isOk()).andExpect(jsonPath("$.items[0].booked").value(false));
		mvc.perform(delete("/api/v1/availability-slots/{id}", slot.id()).with(specialist(specialistId))
				.header("If-Match", "\"0\""))
				.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("WITHDRAWN"))
				.andExpect(jsonPath("$.booked").value(false)).andExpect(jsonPath("$.version").value(1));
		assertThat(slotStatus(slot.id())).isEqualTo("WITHDRAWN");
		assertThat(jdbc.sql("select status from appointment where id=:id").param("id", appointment.id())
				.query(String.class).single()).isEqualTo(terminalStatus);
		assertThat(jdbc.sql("select state from service_credit where id=:id").param("id", appointment.heldCreditId())
				.query(String.class).single()).isEqualTo("AVAILABLE");
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void concurrentBookingAndWithdrawalSerializeOnTheSameSlotRow(boolean bookingFirst) throws Exception {
		var specialistId = approvedSpecialist();
		var slot = publish(specialistId, Instant.now().plusSeconds(172_800));
		var userId = paidUser();
		var firstApplied = new CountDownLatch(1);
		var commitFirst = new CountDownLatch(1);
		var firstBackend = new AtomicInteger();
		try (var executor = Executors.newFixedThreadPool(2)) {
			try {
				var first = executor.submit(() -> new TransactionTemplate(transactions).execute(transaction -> {
					firstBackend.set(jdbc.sql("select pg_backend_pid()").query(Integer.class).single());
					if (bookingFirst) {
						appointments.request(userId, UUID.randomUUID().toString(), slot.id(),
								AppointmentModality.IN_APP_CHAT, null, null);
					}
					else {
						availability.withdraw(specialistId, slot.id(), slot.version());
					}
					firstApplied.countDown();
					try {
						assertThat(commitFirst.await(15, TimeUnit.SECONDS)).isTrue();
					}
					catch (InterruptedException exception) {
						Thread.currentThread().interrupt();
						throw new IllegalStateException(exception);
					}
					return true;
				}));
				assertThat(firstApplied.await(15, TimeUnit.SECONDS)).isTrue();
				var second = executor.submit(() -> bookingFirst
						? mvc.perform(delete("/api/v1/availability-slots/{id}", slot.id())
								.with(specialist(specialistId)).header("If-Match", "\"0\""))
						: mvc.perform(post("/api/v1/appointments").with(user(userId))
								.header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
								.content("{\"slotId\":\"%s\",\"modality\":\"IN_APP_CHAT\"}".formatted(slot.id()))));
				var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
				boolean waiting;
				do {
					waiting = jdbc.sql("select exists(select 1 from pg_stat_activity where :blocker = any(pg_blocking_pids(pid)))")
							.param("blocker", firstBackend.get()).query(Boolean.class).single();
					if (!waiting) Thread.sleep(10);
				} while (!waiting && System.nanoTime() < deadline);
				assertThat(waiting).as("second transaction waits for the first transaction's slot lock").isTrue();
				assertThat(second.isDone()).isFalse();
				commitFirst.countDown();
				assertThat(first.get(10, TimeUnit.SECONDS)).isTrue();
				second.get(10, TimeUnit.SECONDS).andExpect(status().isConflict())
						.andExpect(jsonPath("$.code").value(bookingFirst ? "AVAILABILITY_SLOT_BOOKED" : "APPOINTMENT_SLOT_STALE"));
			}
			finally {
				commitFirst.countDown();
			}
		}
		assertThat(slotStatus(slot.id())).isEqualTo(bookingFirst ? "ACTIVE" : "WITHDRAWN");
		assertThat(jdbc.sql("select count(*) from appointment where availability_slot_id=:id")
				.param("id", slot.id()).query(Integer.class).single()).isEqualTo(bookingFirst ? 1 : 0);
	}

	private UUID approvedSpecialist() {
		var id = UUID.randomUUID();
		jdbc.sql("""
				insert into specialist_profile (account_id, display_name, biography, years_experience, timezone,
				 approval_status, submitted_at, reviewed_at, reviewed_by)
				values (:id, 'Availability specialist', 'Synthetic booking fixture', 3, 'Asia/Ho_Chi_Minh',
				 'APPROVED', now(), now(), :admin)
				""").param("id", id).param("admin", UUID.randomUUID()).update();
		return id;
	}

	private AvailabilityService.SlotView publish(UUID specialistId, Instant start) {
		return availability.publish(specialistId, UUID.randomUUID().toString(), new AvailabilityService.PublishCommand(
				start.toString(), start.plusSeconds(3_600).toString(), "Asia/Ho_Chi_Minh", AvailabilityModality.IN_APP_CHAT));
	}

	private UUID paidUser() {
		var id = UUID.randomUUID();
		var now = Instant.now();
		jdbc.sql("""
				insert into current_service_entitlement
				(account_id, package_code, source, source_reference, effective_from, effective_until, policy_version)
				values (:id, 'PLUS', 'PAID', :reference, :from, :until, 'service-entitlement-v1')
				""").param("id", id).param("reference", "paid-" + id).param("from", Timestamp.from(now.minusSeconds(60)))
				.param("until", Timestamp.from(now.plusSeconds(2_592_000))).update();
		establishPaidEntitlement(jdbc, id);
		return id;
	}

	private String slotStatus(UUID slotId) {
		return jdbc.sql("select status from availability_slot where id=:id").param("id", slotId).query(String.class).single();
	}

	private RequestPostProcessor specialist(UUID id) {
		return jwt().jwt(token -> token.subject(id.toString())).authorities(new SimpleGrantedAuthority("ROLE_SPECIALIST"));
	}

	private RequestPostProcessor user(UUID id) {
		return jwt().jwt(token -> token.subject(id.toString())).authorities(new SimpleGrantedAuthority("ROLE_USER"));
	}
}
