package com.mentalbridge.consultation.availability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.consultation.ConsultationTestProperties;
import com.mentalbridge.consultation.TestcontainersConfiguration;

@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class AvailabilityRangeAndAdjacencyIntegrationTests extends ConsultationTestProperties {

	@Autowired MockMvc mvc;
	@Autowired JdbcClient jdbc;
	@Autowired ObjectMapper objectMapper;

	@Test
	void boundedRangeReturnsOnlyTheOwnersSlots() throws Exception {
		var specialistId = approvedSpecialist();
		var otherSpecialistId = approvedSpecialist();
		var start = futureHour(2);
		var ownId = slotId(publish(specialistId, start, "range-own-slot-0001"));
		publish(otherSpecialistId, start, "range-other-slot-001");

		mvc.perform(get("/api/v1/availability-slots").with(specialist(specialistId))
				.param("from", start.minus(Duration.ofDays(1)).toString())
				.param("to", start.minus(Duration.ofDays(1)).plus(Duration.ofDays(366)).toString()))
				.andExpect(status().isOk()).andExpect(jsonPath("$.count").value(1))
				.andExpect(jsonPath("$.items[0].id").value(ownId));
	}

	@Test
	void withdrawnSlotsAreListedByDefaultAndExcludedWhenIncludeWithdrawnIsFalse() throws Exception {
		var specialistId = approvedSpecialist();
		var start = futureHour(3);
		var active = slotId(publish(specialistId, start, "withdrawn-active-0001"));
		var withdrawn = publish(specialistId, start.plus(Duration.ofHours(2)), "withdrawn-tomb-00001");
		mvc.perform(delete("/api/v1/availability-slots/{id}", slotId(withdrawn)).with(specialist(specialistId))
				.header("If-Match", withdrawn.getResponse().getHeader("ETag")))
				.andExpect(status().isOk());

		mvc.perform(get("/api/v1/availability-slots").with(specialist(specialistId)))
				.andExpect(status().isOk()).andExpect(jsonPath("$.count").value(2));
		mvc.perform(get("/api/v1/availability-slots").with(specialist(specialistId)).param("includeWithdrawn", "false"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.count").value(1))
				.andExpect(jsonPath("$.items[0].id").value(active))
				.andExpect(jsonPath("$.items[0].status").value("ACTIVE"));
	}

	@Test
	void rangeWhoseEndIsNotAfterItsStartIsRejected() throws Exception {
		var from = futureHour(4);
		mvc.perform(get("/api/v1/availability-slots").with(specialist(approvedSpecialist()))
				.param("from", from.toString()).param("to", from.toString()))
				.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
				.andExpect(jsonPath("$.violations[0].code").value("INVALID_AVAILABILITY_RANGE"))
				.andExpect(jsonPath("$.violations[0].message")
						.value("Availability range must be positive and no longer than 366 days"));
	}

	@Test
	void rangeLongerThan366DaysIsRejected() throws Exception {
		var from = futureHour(4);
		mvc.perform(get("/api/v1/availability-slots").with(specialist(approvedSpecialist()))
				.param("from", from.toString()).param("to", from.plus(Duration.ofDays(366)).plusSeconds(1).toString()))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.violations[0].code").value("INVALID_AVAILABILITY_RANGE"));
	}

	@Test
	void userRoleCannotListSpecialistAvailability() throws Exception {
		mvc.perform(get("/api/v1/availability-slots").with(user(UUID.randomUUID())))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.code").value("CONSULTATION_ROLE_REQUIRED"))
				.andExpect(jsonPath("$.title").value("The required Consultation role is missing"));
	}

	@Test
	void slotWhoseStartIsNotBeforeItsEndIsRejectedWithoutSaving() throws Exception {
		var specialistId = approvedSpecialist();
		var start = futureHour(5);
		mvc.perform(post("/api/v1/availability-slots").with(specialist(specialistId))
				.header("Idempotency-Key", "reversed-interval-0001").contentType(MediaType.APPLICATION_JSON)
				.content(slotBody(start, start.minus(Duration.ofHours(1)))))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.violations[0].code").value("INVALID_SLOT_DURATION"));
		mvc.perform(post("/api/v1/availability-slots").with(specialist(specialistId))
				.header("Idempotency-Key", "empty-interval-00001").contentType(MediaType.APPLICATION_JSON)
				.content(slotBody(start, start)))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.violations[0].code").value("INVALID_SLOT_DURATION"));
		assertThat(slotCount(specialistId)).isZero();
	}

	@Test
	void slotStartingWhenTheExistingSlotEndsIsAccepted() throws Exception {
		var specialistId = approvedSpecialist();
		var start = futureHour(6);
		publish(specialistId, start, "adjacent-first-00001");
		publish(specialistId, start.plus(Duration.ofHours(1)), "adjacent-after-00001");
		assertThat(slotCount(specialistId)).isEqualTo(2);
	}

	@Test
	void slotEndingWhenTheExistingSlotStartsIsNotAnOverlap() throws Exception {
		var specialistId = approvedSpecialist();
		var start = futureHour(8);
		publish(specialistId, start, "adjacent-base-000001");
		publish(specialistId, start.minus(Duration.ofHours(1)), "adjacent-before-0001");
		assertThat(slotCount(specialistId)).isEqualTo(2);
	}

	private MvcResult publish(UUID specialistId, Instant start, String idempotencyKey) throws Exception {
		return mvc.perform(post("/api/v1/availability-slots").with(specialist(specialistId))
				.header("Idempotency-Key", idempotencyKey).contentType(MediaType.APPLICATION_JSON)
				.content(slotBody(start, start.plus(Duration.ofHours(1)))))
				.andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("ACTIVE")).andReturn();
	}

	private String slotId(MvcResult result) throws Exception {
		return objectMapper.readTree(result.getResponse().getContentAsByteArray()).get("id").asText();
	}

	private int slotCount(UUID specialistId) {
		return jdbc.sql("select count(*) from availability_slot where specialist_account_id=:id")
				.param("id", specialistId).query(Integer.class).single();
	}

	private Instant futureHour(int days) {
		return Instant.now().plus(Duration.ofDays(days)).truncatedTo(ChronoUnit.HOURS);
	}

	private UUID approvedSpecialist() {
		var id = jdbc.sql("""
				insert into specialist_profile (account_id, display_name, biography, years_experience, timezone)
				values (:id, 'Availability specialist', 'Synthetic integration profile', 3, 'Asia/Ho_Chi_Minh')
				returning account_id
				""").param("id", UUID.randomUUID()).query(UUID.class).single();
		jdbc.sql("""
				update specialist_profile set approval_status='APPROVED', submitted_at=now(),
				reviewed_at=now(), reviewed_by=:admin where account_id=:id
				""").param("admin", UUID.randomUUID()).param("id", id).update();
		return id;
	}

	private RequestPostProcessor specialist(UUID id) {
		return jwt().jwt(token -> token.subject(id.toString()))
				.authorities(new SimpleGrantedAuthority("ROLE_SPECIALIST"));
	}

	private RequestPostProcessor user(UUID id) {
		return jwt().jwt(token -> token.subject(id.toString()))
				.authorities(new SimpleGrantedAuthority("ROLE_USER"));
	}

	private String slotBody(Instant start, Instant end) {
		return """
				{"startAt":"%s","endAt":"%s","timezone":"Asia/Ho_Chi_Minh","modality":"IN_APP_CHAT"}
				""".formatted(start, end);
	}
}
