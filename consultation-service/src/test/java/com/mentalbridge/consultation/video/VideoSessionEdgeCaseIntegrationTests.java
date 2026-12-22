package com.mentalbridge.consultation.video;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.consultation.ConsultationTestProperties;
import com.mentalbridge.consultation.TestcontainersConfiguration;
import com.mentalbridge.consultation.appointment.AppointmentDecisionService;

/** MB-1541: Report5 Unit Test UTCIDs for the video session read and completion confirmation. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = {
		"mentalbridge.consultation.availability.video-enabled=true",
		"mentalbridge.consultation.video.enabled=true",
		"mentalbridge.consultation.video.url=wss://synthetic-project.livekit.cloud",
		"mentalbridge.consultation.video.api-key=synthetic-test-key",
		"mentalbridge.consultation.video.api-secret=synthetic-test-secret"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class VideoSessionEdgeCaseIntegrationTests extends ConsultationTestProperties {

	@Autowired MockMvc mvc;
	@Autowired JdbcClient jdbc;
	@Autowired ObjectMapper json;
	@Autowired AppointmentDecisionService decisions;
	@MockitoBean VideoProvider provider;
	// Same overrides as VideoAccessIntegrationTests so both classes share one cached context.
	@MockitoBean org.springframework.scheduling.TaskScheduler taskScheduler;

	@Test
	void mb080Utcid02AssignedSpecialistReadsTheSameSessionUncachedAndForeignActorsDoNot() throws Exception {
		var fixture = confirmedVideoAppointment();
		for (var participant : java.util.List.of(VideoAccessIntegrationTests.actor(fixture.user(), "USER"),
				VideoAccessIntegrationTests.actor(fixture.specialist(), "SPECIALIST"))) {
			mvc.perform(get("/api/v1/appointments/{id}/video-session", fixture.id()).with(participant))
					.andExpect(status().isOk())
					.andExpect(header().string("Cache-Control", "no-store"))
					.andExpect(jsonPath("$.appointmentId").value(fixture.id().toString()))
					.andExpect(jsonPath("$.phase").value("TOO_EARLY"));
		}
		mvc.perform(get("/api/v1/appointments/{id}/video-session", fixture.id())
				.with(VideoAccessIntegrationTests.actor(UUID.randomUUID(), "SPECIALIST")))
				.andExpect(status().isNotFound());
		verifyNoInteractions(provider);
	}

	@Test
	void mb083Utcid03CompletionCannotBeVerifiedForASessionThatNeverStarted() throws Exception {
		var fixture = confirmedVideoAppointment();
		mvc.perform(post("/api/v1/specialist/appointments/{id}/video-completion", fixture.id())
				.with(VideoAccessIntegrationTests.actor(fixture.specialist(), "SPECIALIST"))
				.header("If-Match", "\"1\"").header("Idempotency-Key", "never-started-" + UUID.randomUUID())
				.contentType(MediaType.APPLICATION_JSON).content("{\"confirmation\":\"CONSULTATION_FINISHED\"}"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("VIDEO_COMPLETION_CONFLICT"));
		assertThat(jdbc.sql("select status from appointment where id=:id").param("id", fixture.id())
				.query(String.class).single()).isEqualTo("CONFIRMED");
		assertThat(jdbc.sql("select state from service_credit where id=:id").param("id", fixture.credit())
				.query(String.class).single()).isEqualTo("HELD");
		assertThat(jdbc.sql("select count(*) from appointment_video_confirmation where appointment_id=:id")
				.param("id", fixture.id()).query(Long.class).single()).isZero();
	}

	private Fixture confirmedVideoAppointment() throws Exception {
		var user = UUID.randomUUID();
		var specialist = UUID.randomUUID();
		var slot = UUID.randomUUID();
		var start = Instant.now().plusSeconds(86_400);
		jdbc.sql("""
				insert into current_service_entitlement(account_id,package_code,source,source_reference,effective_from,
				 effective_until,policy_version)
				values(:id,'PLUS','PAID',:ref,now()-interval '1 minute',now()+interval '30 days','service-entitlement-v1')
				""").param("id", user).param("ref", "video-edge-" + user).update();
		establishPaidEntitlement(jdbc, user);
		jdbc.sql("""
				insert into specialist_profile(account_id,display_name,biography,years_experience,timezone,approval_status,
				 submitted_at,reviewed_at,reviewed_by)
				values(:id,'Synthetic Specialist','Video edge fixture',5,'UTC','APPROVED',now(),now(),:admin)
				""").param("id", specialist).param("admin", UUID.randomUUID()).update();
		jdbc.sql("""
				insert into availability_slot(id,specialist_account_id,start_at,end_at,timezone,modality,idempotency_key,
				 created_at,updated_at)
				values(:id,:specialist,:start,:end,'UTC','IN_APP_VIDEO',:key,now(),now())
				""").param("id", slot).param("specialist", specialist).param("start", Timestamp.from(start))
				.param("end", Timestamp.from(start.plusSeconds(3600))).param("key", "video-edge-slot-" + slot).update();
		var result = mvc.perform(post("/api/v1/appointments").with(VideoAccessIntegrationTests.actor(user, "USER"))
				.header("Idempotency-Key", "video-edge-" + UUID.randomUUID()).contentType(MediaType.APPLICATION_JSON)
				.content("{\"slotId\":\"%s\",\"modality\":\"IN_APP_VIDEO\"}".formatted(slot)))
				.andExpect(status().isCreated()).andReturn();
		var body = json.readTree(result.getResponse().getContentAsByteArray());
		var id = UUID.fromString(body.get("id").asText());
		decisions.accept(specialist, id, 0, "accept-video-edge-" + UUID.randomUUID());
		return new Fixture(id, user, specialist, UUID.fromString(body.get("heldCreditId").asText()));
	}

	private record Fixture(UUID id, UUID user, UUID specialist, UUID credit) { }
}
