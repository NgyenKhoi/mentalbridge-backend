package com.mentalbridge.consultation.dispute;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.consultation.ConsultationTestProperties;
import com.mentalbridge.consultation.TestcontainersConfiguration;
import com.mentalbridge.consultation.shared.ApiException;
import com.mentalbridge.consultation.specialist.SpecialistCredentialStorage;

@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class AppointmentDisputeFlowIntegrationTests extends ConsultationTestProperties {

	private static final ResolveAppointmentDisputeRequest RELEASE = new ResolveAppointmentDisputeRequest(
			ResolveAppointmentDisputeRequest.Outcome.RELEASE_USER_CREDIT,
			ResolveAppointmentDisputeRequest.ReasonCode.TECHNICAL_FAILURE_CONFIRMED);

	@Autowired MockMvc mvc;
	@Autowired JdbcClient jdbc;
	@Autowired ObjectMapper json;
	@Autowired AppointmentSettlementGate settlementGate;
	@Autowired AppointmentDisputeService disputeService;
	@Autowired DisputeEvidenceImageService evidenceImages;
	@MockitoBean SpecialistCredentialStorage storage;

	@Test
	void userReportsSpecialistConductWithAtMostThreePrivateEvidenceImages() throws Exception {
		var fixture = completedAppointment(Instant.now().minusSeconds(300));
		when(storage.upload(any(byte[].class), anyString(), anyString())).thenAnswer(invocation ->
				new SpecialistCredentialStorage.StoredFile(invocation.getArgument(1), "png", 9));
		when(storage.viewUrl(anyString(), eq("png"), eq("image/png"), any(Instant.class), eq(false)))
				.thenReturn("https://example.test/private-evidence");
		mvc.perform(post("/api/v1/appointments/{id}/dispute", fixture.appointmentId())
				.with(actor(fixture.userId(), "USER")).header("Idempotency-Key", "conduct-dispute-key-0001")
				.contentType(MediaType.APPLICATION_JSON).content("{\"reasonCode\":\"SPECIALIST_CONDUCT\"}"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.reasonCode").value("SPECIALIST_CONDUCT"))
				.andExpect(jsonPath("$.evidenceImages.length()").value(0));

		String firstId = null;
		for (int attempt = 0; attempt < 2; attempt++) {
			var result = mvc.perform(multipart("/api/v1/appointments/{id}/dispute/evidence-images",
					fixture.appointmentId()).file(png((byte) 1)).with(actor(fixture.userId(), "USER"))
					.header("Idempotency-Key", "conduct-evidence-key-001"))
					.andExpect(status().isCreated()).andExpect(jsonPath("$.mediaType").value("image/png"))
					.andExpect(jsonPath("$.url").value("https://example.test/private-evidence")).andReturn();
			var current = json.readTree(result.getResponse().getContentAsByteArray()).get("id").asText();
			if (firstId == null) firstId = current;
			assertThat(current).isEqualTo(firstId);
		}
		mvc.perform(multipart("/api/v1/appointments/{id}/dispute/evidence-images", fixture.appointmentId())
				.file(png((byte) 2)).with(actor(fixture.userId(), "USER"))
				.header("Idempotency-Key", "conduct-evidence-key-001"))
				.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
		for (var index = 2; index <= 3; index++) {
			mvc.perform(multipart("/api/v1/appointments/{id}/dispute/evidence-images", fixture.appointmentId())
					.file(png((byte) index)).with(actor(fixture.userId(), "USER"))
					.header("Idempotency-Key", "conduct-evidence-key-00" + index))
					.andExpect(status().isCreated());
		}
		mvc.perform(multipart("/api/v1/appointments/{id}/dispute/evidence-images", fixture.appointmentId())
				.file(png((byte) 4)).with(actor(fixture.userId(), "USER"))
				.header("Idempotency-Key", "conduct-evidence-key-004"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("APPOINTMENT_DISPUTE_EVIDENCE_LIMIT_REACHED"));

		mvc.perform(get("/api/v1/appointments/{id}/dispute", fixture.appointmentId())
				.with(actor(fixture.userId(), "USER")))
				.andExpect(status().isOk()).andExpect(jsonPath("$.evidenceImages.length()").value(3));
		mvc.perform(get("/api/v1/specialist/appointments/{id}/dispute", fixture.appointmentId())
				.with(actor(fixture.specialistId(), "SPECIALIST")))
				.andExpect(status().isOk()).andExpect(jsonPath("$.evidenceImages.length()").value(0));
		var queue = mvc.perform(get("/api/v1/admin/appointment-disputes").with(actor(UUID.randomUUID(), "ADMIN")))
				.andExpect(status().isOk()).andReturn();
		var listed = json.readTree(queue.getResponse().getContentAsByteArray()).get("items");
		var match = java.util.stream.StreamSupport.stream(listed.spliterator(), false)
				.filter(item -> item.get("appointmentId").asText().equals(fixture.appointmentId().toString()))
				.findFirst().orElseThrow();
		assertThat(match.get("evidenceImages")).hasSize(3);
		assertThat(match.get("evidenceImages").get(0).get("url").asText()).isEqualTo("https://example.test/private-evidence");
	}

	@Test
	void evidenceImagesRejectSpecialistConductFromSpecialistAndUnsupportedFiles() throws Exception {
		var fixture = completedAppointment(Instant.now().minusSeconds(300));
		mvc.perform(post("/api/v1/specialist/appointments/{id}/dispute", fixture.appointmentId())
				.with(actor(fixture.specialistId(), "SPECIALIST"))
				.header("Idempotency-Key", "specialist-conduct-key-01")
				.contentType(MediaType.APPLICATION_JSON).content("{\"reasonCode\":\"SPECIALIST_CONDUCT\"}"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("APPOINTMENT_DISPUTE_REASON_INVALID"));
		mvc.perform(post("/api/v1/specialist/appointments/{id}/dispute", fixture.appointmentId())
				.with(actor(fixture.specialistId(), "SPECIALIST"))
				.header("Idempotency-Key", "specialist-outcome-key-01")
				.contentType(MediaType.APPLICATION_JSON).content("{\"reasonCode\":\"OUTCOME_INCORRECT\"}"))
				.andExpect(status().isOk());
		mvc.perform(multipart("/api/v1/appointments/{id}/dispute/evidence-images", fixture.appointmentId())
				.file(png((byte) 1)).with(actor(fixture.userId(), "USER"))
				.header("Idempotency-Key", "foreign-dispute-evidence-1"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("APPOINTMENT_DISPUTE_EVIDENCE_NOT_ACCEPTED"));
		mvc.perform(multipart("/api/v1/appointments/{id}/dispute/evidence-images", fixture.appointmentId())
				.file(png((byte) 1)).with(actor(UUID.randomUUID(), "USER"))
				.header("Idempotency-Key", "stranger-dispute-evidence"))
				.andExpect(status().isNotFound());

		var own = completedAppointment(Instant.now().minusSeconds(300));
		mvc.perform(post("/api/v1/appointments/{id}/dispute", own.appointmentId())
				.with(actor(own.userId(), "USER")).header("Idempotency-Key", "own-conduct-dispute-key1")
				.contentType(MediaType.APPLICATION_JSON).content("{\"reasonCode\":\"SPECIALIST_CONDUCT\"}"))
				.andExpect(status().isOk());
		mvc.perform(multipart("/api/v1/appointments/{id}/dispute/evidence-images", own.appointmentId())
				.file(new MockMultipartFile("file", "x.gif", "image/gif", "GIF89a-not-allowed".getBytes()))
				.with(actor(own.userId(), "USER")).header("Idempotency-Key", "gif-evidence-key-000001"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("APPOINTMENT_DISPUTE_EVIDENCE_INVALID"));
		var oversized = new byte[(int) DisputeEvidenceImageService.MAX_BYTES + 1];
		System.arraycopy(png((byte) 0).getBytes(), 0, oversized, 0, 9);
		mvc.perform(multipart("/api/v1/appointments/{id}/dispute/evidence-images", own.appointmentId())
				.file(new MockMultipartFile("file", "big.png", "image/png", oversized))
				.with(actor(own.userId(), "USER")).header("Idempotency-Key", "big-evidence-key-000001"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("APPOINTMENT_DISPUTE_EVIDENCE_INVALID"));
		verify(storage, never()).upload(any(byte[].class), anyString(), anyString());
	}

	@Test
	void concurrentUploadsAfterTwoImagesPersistAtMostOneMoreAndDeleteTheLosingObject() throws Exception {
		var fixture = conductDispute("race-limit-dispute-key-01");
		var barrier = new AtomicReference<CyclicBarrier>();
		var uploaded = stubBarrierUpload(barrier);
		evidenceImages.upload(fixture.userId(), fixture.appointmentId(), "race-limit-existing-01", png((byte) 1));
		evidenceImages.upload(fixture.userId(), fixture.appointmentId(), "race-limit-existing-02", png((byte) 2));
		uploaded.clear();

		barrier.set(new CyclicBarrier(2));
		var start = new CountDownLatch(1);
		var first = concurrent(start, () -> evidenceImages.upload(fixture.userId(), fixture.appointmentId(),
				"race-limit-upload-key-01", png((byte) 3)));
		var second = concurrent(start, () -> evidenceImages.upload(fixture.userId(), fixture.appointmentId(),
				"race-limit-upload-key-02", png((byte) 4)));
		start.countDown();
		var results = List.of(first.join(), second.join());

		assertThat(results).filteredOn(AppointmentDisputeResponse.EvidenceImage.class::isInstance).hasSize(1);
		assertThat(results).filteredOn(ApiException.class::isInstance).singleElement()
				.extracting(value -> ((ApiException) value).code())
				.isEqualTo("APPOINTMENT_DISPUTE_EVIDENCE_LIMIT_REACHED");
		assertThat(evidenceCount(fixture.appointmentId())).isEqualTo(3);
		assertThat(uploaded).hasSize(2);
		var persisted = persistedKeys(fixture.appointmentId());
		var losing = uploaded.stream().filter(key -> !persisted.contains(key)).toList();
		assertThat(losing).hasSize(1);
		verify(storage).delete(losing.getFirst(), "image/png");
		verify(storage, times(1)).delete(anyString(), anyString());
	}

	@Test
	void concurrentSameKeyUploadsStoreOneRowReturnTheSameImageAndDeleteTheLosingObject() throws Exception {
		var fixture = conductDispute("race-replay-dispute-key-1");
		var barrier = new AtomicReference<CyclicBarrier>(new CyclicBarrier(2));
		var uploaded = stubBarrierUpload(barrier);

		var start = new CountDownLatch(1);
		var first = concurrent(start, () -> evidenceImages.upload(fixture.userId(), fixture.appointmentId(),
				"race-replay-upload-key-01", png((byte) 5)));
		var second = concurrent(start, () -> evidenceImages.upload(fixture.userId(), fixture.appointmentId(),
				"race-replay-upload-key-01", png((byte) 5)));
		start.countDown();
		var results = List.of(first.join(), second.join());

		assertThat(results).allMatch(AppointmentDisputeResponse.EvidenceImage.class::isInstance);
		assertThat(results.get(0)).isEqualTo(results.get(1));
		assertThat(evidenceCount(fixture.appointmentId())).isOne();
		assertThat(uploaded).hasSize(2);
		var persisted = persistedKeys(fixture.appointmentId());
		var losing = uploaded.stream().filter(key -> !persisted.contains(key)).toList();
		assertThat(losing).hasSize(1);
		verify(storage).delete(losing.getFirst(), "image/png");
		verify(storage, times(1)).delete(anyString(), anyString());
	}

	private Fixture conductDispute(String key) {
		var fixture = completedAppointment(Instant.now().minusSeconds(300));
		disputeService.open(fixture.userId(), "USER", fixture.appointmentId(), key,
				new OpenAppointmentDisputeRequest(OpenAppointmentDisputeRequest.ReasonCode.SPECIALIST_CONDUCT, null,
						null));
		return fixture;
	}

	private List<String> stubBarrierUpload(AtomicReference<CyclicBarrier> barrier) {
		var uploaded = new CopyOnWriteArrayList<String>();
		when(storage.upload(any(byte[].class), anyString(), anyString())).thenAnswer(invocation -> {
			var gate = barrier.get();
			if (gate != null) gate.await(10, TimeUnit.SECONDS);
			uploaded.add(invocation.getArgument(1));
			return new SpecialistCredentialStorage.StoredFile(invocation.getArgument(1), "png", 9);
		});
		return uploaded;
	}

	private long evidenceCount(UUID appointmentId) {
		return jdbc.sql("""
				select count(*) from appointment_dispute_evidence_image i
				join appointment_dispute d on d.id=i.dispute_id where d.appointment_id=:id
				""").param("id", appointmentId).query(Long.class).single();
	}

	private List<String> persistedKeys(UUID appointmentId) {
		return jdbc.sql("""
				select i.storage_key from appointment_dispute_evidence_image i
				join appointment_dispute d on d.id=i.dispute_id where d.appointment_id=:id
				""").param("id", appointmentId).query(String.class).list();
	}

	private MockMultipartFile png(byte marker) {
		return new MockMultipartFile("file", "evidence.png", "image/png",
				new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0d, 0x0a, 0x1a, 0x0a, marker});
	}

	@Test
	void participantReplayCreatesOneDisputeAndAdminReleaseCreatesOneExplicitAdjustment() throws Exception {
		var fixture = completedAppointment(Instant.now().minusSeconds(600));
		var body = """
				{"reasonCode":"OUTCOME_INCORRECT","evidenceType":"CONNECTION_INCIDENT",
				 "evidenceOccurredAt":"%s"}
				""".formatted(fixture.sessionStart().plusSeconds(900));
		String disputeId = null;
		for (int attempt = 0; attempt < 2; attempt++) {
			var result = mvc.perform(post("/api/v1/appointments/{id}/dispute", fixture.appointmentId())
					.with(actor(fixture.userId(), "USER")).header("Idempotency-Key", "open-dispute-command-0001")
					.contentType(MediaType.APPLICATION_JSON).content(body))
					.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("OPEN"))
					.andExpect(jsonPath("$.settlementGated").value(true))
					.andExpect(jsonPath("$.reasonCode").value("OUTCOME_INCORRECT")).andReturn();
			var current = json.readTree(result.getResponse().getContentAsByteArray()).get("id").asText();
			if (disputeId == null) disputeId = current;
			assertThat(current).isEqualTo(disputeId);
		}
		assertThat(settlementGate.earningEligible(fixture.appointmentId())).isFalse();
		mvc.perform(get("/api/v1/appointments/{id}/dispute", fixture.appointmentId())
				.with(actor(UUID.randomUUID(), "USER"))).andExpect(status().isNotFound());
		mvc.perform(get("/api/v1/admin/appointment-disputes").with(actor(UUID.randomUUID(), "ADMIN")))
				.andExpect(status().isOk()).andExpect(jsonPath("$.items[?(@.id == '%s')]", disputeId).exists());

		var admin = UUID.randomUUID();
		var resolve = "{\"outcome\":\"RELEASE_USER_CREDIT\",\"reasonCode\":\"TECHNICAL_FAILURE_CONFIRMED\"}";
		for (int attempt = 0; attempt < 2; attempt++) {
			mvc.perform(post("/api/v1/admin/appointment-disputes/{id}/resolve", disputeId)
					.with(actor(admin, "ADMIN")).header("If-Match", "\"0\"")
					.header("Idempotency-Key", "resolve-dispute-command-01")
					.contentType(MediaType.APPLICATION_JSON).content(resolve))
					.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RESOLVED"))
					.andExpect(jsonPath("$.settlementGated").value(true))
					.andExpect(jsonPath("$.creditAction").value("ADJUSTED_RELEASED"))
					.andExpect(jsonPath("$.priorSessionOutcome").value("COMPLETED"))
					.andExpect(jsonPath("$.resultingSessionOutcome").value("COMPLETED"));
		}
		assertThat(jdbc.sql("select state from service_credit where id=:id").param("id", fixture.creditId())
				.query(String.class).single()).isEqualTo("AVAILABLE");
		assertThat(settlementGate.earningEligible(fixture.appointmentId())).isFalse();
		assertThat(jdbc.sql("""
				select count(*) from service_credit_ledger
				where appointment_id=:id and event_type='ADJUSTED_RELEASED'
				""").param("id", fixture.appointmentId()).query(Long.class).single()).isOne();
	}

	@Test
	void creditReleasedAndHeldByAnotherBookingResolvesWithoutTouchingThatBooking() throws Exception {
		var fixture = completedAppointment(Instant.now().minusSeconds(300));
		endWithSpecialistNoShow(fixture);
		var laterAppointment = UUID.randomUUID();
		jdbc.sql("update service_credit set state='HELD', appointment_id=:later where id=:id")
				.param("later", laterAppointment).param("id", fixture.creditId()).update();
		var dispute = openDispute(fixture);

		var resolved = disputeService.resolve(UUID.randomUUID(), dispute.id(), 0, "moved-credit-resolve-01", RELEASE);

		assertThat(resolved.status()).isEqualTo("RESOLVED");
		assertThat(resolved.creditAction()).isEqualTo("ALREADY_AVAILABLE");
		assertThat(jdbc.sql("select state || ':' || appointment_id from service_credit where id=:id")
				.param("id", fixture.creditId()).query(String.class).single()).isEqualTo("HELD:" + laterAppointment);
		assertThat(operationalState(fixture).adjustmentCount()).isZero();
	}

	@ParameterizedTest
	@ValueSource(strings = { "REVOKED", "EXPIRED" })
	void creditTheUserCannotUseIsNotReportedAsAvailable(String state) {
		var fixture = completedAppointment(Instant.now().minusSeconds(300));
		endWithSpecialistNoShow(fixture);
		jdbc.sql("update service_credit set state=:state, appointment_id=null where id=:id")
				.param("state", state).param("id", fixture.creditId()).update();
		var dispute = openDispute(fixture);

		assertThatThrownBy(() -> disputeService.resolve(UUID.randomUUID(), dispute.id(), 0,
				"unusable-credit-resolve-1", RELEASE)).isInstanceOfSatisfying(ApiException.class,
						error -> assertThat(error.code()).isEqualTo("SERVICE_CREDIT_ADJUSTMENT_CONFLICT"));
		assertThat(operationalState(fixture).creditState()).isEqualTo(state);
	}

	@Test
	void resolvedQueueStartsWithTheLatestResolution() {
		var first = openDispute(completedAppointment(Instant.now().minusSeconds(300)));
		var second = openDispute(completedAppointment(Instant.now().minusSeconds(300)));
		disputeService.resolve(UUID.randomUUID(), first.id(), 0, "resolved-order-first-01", RELEASE);
		disputeService.resolve(UUID.randomUUID(), second.id(), 0, "resolved-order-second-1", RELEASE);

		assertThat(disputeService.adminList("RESOLVED").items()).extracting(AppointmentDisputeResponse::id)
				.startsWith(second.id(), first.id());
	}

	@Test
	void creditStillHeldByTheDisputedAppointmentIsNotReleased() {
		var fixture = completedAppointment(Instant.now().minusSeconds(300));
		endWithSpecialistNoShow(fixture);
		jdbc.sql("update service_credit set state='HELD' where id=:id").param("id", fixture.creditId()).update();
		var dispute = openDispute(fixture);

		assertThatThrownBy(() -> disputeService.resolve(UUID.randomUUID(), dispute.id(), 0,
				"held-credit-resolve-001", RELEASE)).isInstanceOfSatisfying(ApiException.class,
						error -> assertThat(error.code()).isEqualTo("SERVICE_CREDIT_ADJUSTMENT_CONFLICT"));
		assertThat(operationalState(fixture).creditState()).isEqualTo("HELD");
	}

	private AppointmentDisputeResponse openDispute(Fixture fixture) {
		return disputeService.open(fixture.userId(), "USER", fixture.appointmentId(),
				"open-dispute-" + UUID.randomUUID(), new OpenAppointmentDisputeRequest(
						OpenAppointmentDisputeRequest.ReasonCode.TECHNICAL_FAILURE, null, null));
	}

	private void endWithSpecialistNoShow(Fixture fixture) {
		jdbc.sql("""
				update appointment set status='SESSION_ENDED', session_outcome='SPECIALIST_NO_SHOW',
				 completion_fact_id=null where id=:id
				""").param("id", fixture.appointmentId()).update();
	}

	@Test
	void upheldDisputeReopensTheEarningGateWithoutRewritingSettlement() throws Exception {
		var fixture = completedAppointment(Instant.now().minusSeconds(300));
		var opened = mvc.perform(post("/api/v1/appointments/{id}/dispute", fixture.appointmentId())
				.with(actor(fixture.userId(), "USER")).header("Idempotency-Key", "uphold-open-key-00001")
				.contentType(MediaType.APPLICATION_JSON).content("{\"reasonCode\":\"OUTCOME_INCORRECT\"}"))
				.andExpect(status().isOk()).andReturn();
		var disputeId = json.readTree(opened.getResponse().getContentAsByteArray()).get("id").asText();
		mvc.perform(post("/api/v1/admin/appointment-disputes/{id}/resolve", disputeId)
				.with(actor(UUID.randomUUID(), "ADMIN")).header("If-Match", "\"0\"")
				.header("Idempotency-Key", "uphold-resolve-key-0001")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"outcome\":\"UPHOLD_RECORDED_OUTCOME\",\"reasonCode\":\"EVIDENCE_SUPPORTS_RECORDED_OUTCOME\"}"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.creditAction").value("NONE"));

		assertThat(settlementGate.earningEligible(fixture.appointmentId())).isTrue();
		assertThat(jdbc.sql("select state from service_credit where id=:id").param("id", fixture.creditId())
				.query(String.class).single()).isEqualTo("CONSUMED");
	}

	@Test
	void specialistCanOpenAssignedOutcomeButCannotReadAnotherAppointment() throws Exception {
		var fixture = completedAppointment(Instant.now().minusSeconds(300));
		mvc.perform(post("/api/v1/specialist/appointments/{id}/dispute", fixture.appointmentId())
				.with(actor(fixture.specialistId(), "SPECIALIST"))
				.header("Idempotency-Key", "specialist-dispute-key-01")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"reasonCode\":\"PARTICIPATION_EVIDENCE_INCORRECT\"}"))
				.andExpect(status().isOk()).andExpect(jsonPath("$.openedByRole").value("SPECIALIST"));
		mvc.perform(get("/api/v1/specialist/appointments/{id}/dispute", fixture.appointmentId())
				.with(actor(UUID.randomUUID(), "SPECIALIST"))).andExpect(status().isNotFound());
	}

	@Test
	void rejectsExpiredAndInconsistentResolutionCommands() throws Exception {
		var expired = completedAppointment(Instant.now().minusSeconds(25 * 3_600));
		mvc.perform(post("/api/v1/appointments/{id}/dispute", expired.appointmentId())
				.with(actor(expired.userId(), "USER")).header("Idempotency-Key", "expired-dispute-key-001")
				.contentType(MediaType.APPLICATION_JSON).content("{\"reasonCode\":\"OUTCOME_INCORRECT\"}"))
				.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("APPOINTMENT_DISPUTE_WINDOW_EXPIRED"));

		var fixture = completedAppointment(Instant.now().minusSeconds(300));
		var opened = mvc.perform(post("/api/v1/appointments/{id}/dispute", fixture.appointmentId())
				.with(actor(fixture.userId(), "USER")).header("Idempotency-Key", "valid-dispute-key-00001")
				.contentType(MediaType.APPLICATION_JSON).content("{\"reasonCode\":\"TECHNICAL_FAILURE\"}"))
				.andExpect(status().isOk()).andReturn();
		var disputeId = json.readTree(opened.getResponse().getContentAsByteArray()).get("id").asText();
		mvc.perform(post("/api/v1/admin/appointment-disputes/{id}/resolve", disputeId)
				.with(actor(UUID.randomUUID(), "ADMIN")).header("If-Match", "\"0\"")
				.header("Idempotency-Key", "invalid-resolution-key")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"outcome\":\"UPHOLD_RECORDED_OUTCOME\",\"reasonCode\":\"TECHNICAL_FAILURE_CONFIRMED\"}"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("APPOINTMENT_DISPUTE_RESOLUTION_INVALID"));

		var bounded = completedAppointment(Instant.now().minusSeconds(300));
		mvc.perform(post("/api/v1/appointments/{id}/dispute", bounded.appointmentId())
				.with(actor(bounded.userId(), "USER")).header("Idempotency-Key", "unbounded-evidence-key-01")
				.contentType(MediaType.APPLICATION_JSON).content("""
						{"reasonCode":"TECHNICAL_FAILURE","evidenceType":"ACCESS_LOG",
						 "evidenceOccurredAt":"%s"}
						""".formatted(bounded.sessionStart().plusSeconds(7_200))))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("APPOINTMENT_DISPUTE_EVIDENCE_INVALID"));
	}

	@Test
	void ineligibleOwnedAppointmentCreatesNoDisputeOrSettlementSideEffect() throws Exception {
		var fixture = confirmedAppointment();
		var before = operationalState(fixture);

		mvc.perform(post("/api/v1/appointments/{id}/dispute", fixture.appointmentId())
				.with(actor(fixture.userId(), "USER")).header("Idempotency-Key", "ineligible-dispute-key-01")
				.contentType(MediaType.APPLICATION_JSON).content("{\"reasonCode\":\"OUTCOME_INCORRECT\"}"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("APPOINTMENT_DISPUTE_NOT_ELIGIBLE"));

		assertThat(operationalState(fixture)).isEqualTo(before);
		assertThat(before.status()).isEqualTo("CONFIRMED");
		assertThat(before.sessionOutcome()).isNull();
		assertThat(before.sessionSettledAt()).isNull();
		assertThat(before.creditState()).isEqualTo("HELD");
		assertThat(before.disputeCount()).isZero();
		assertThat(before.adjustmentCount()).isZero();
		assertThat(settlementGate.earningEligible(fixture.appointmentId())).isFalse();
	}

	@Test
	void concurrentOpenAndCreditReleaseProduceOneDisputeAndOneAdjustment() {
		var fixture = completedAppointment(Instant.now().minusSeconds(300));
		var openStart = new CountDownLatch(1);
		var request = new OpenAppointmentDisputeRequest(
				OpenAppointmentDisputeRequest.ReasonCode.TECHNICAL_FAILURE, null, null);
		var first = concurrent(openStart, () -> disputeService.open(fixture.userId(), "USER",
				fixture.appointmentId(), "concurrent-open-command-01", request));
		var second = concurrent(openStart, () -> disputeService.open(fixture.userId(), "USER",
				fixture.appointmentId(), "concurrent-open-command-02", request));
		openStart.countDown();
		var openResults = List.of(first.join(), second.join());
		assertThat(openResults).filteredOn(AppointmentDisputeResponse.class::isInstance).hasSize(1);
		assertThat(openResults).filteredOn(ApiException.class::isInstance).singleElement()
				.extracting(value -> ((ApiException) value).code()).isEqualTo("APPOINTMENT_DISPUTE_ALREADY_EXISTS");
		var dispute = (AppointmentDisputeResponse) openResults.stream()
				.filter(AppointmentDisputeResponse.class::isInstance).findFirst().orElseThrow();

		var resolveStart = new CountDownLatch(1);
		var resolution = new ResolveAppointmentDisputeRequest(
				ResolveAppointmentDisputeRequest.Outcome.RELEASE_USER_CREDIT,
				ResolveAppointmentDisputeRequest.ReasonCode.TECHNICAL_FAILURE_CONFIRMED);
		var resolveFirst = concurrent(resolveStart, () -> disputeService.resolve(UUID.randomUUID(), dispute.id(), 0,
				"concurrent-resolve-key-01", resolution));
		var resolveSecond = concurrent(resolveStart, () -> disputeService.resolve(UUID.randomUUID(), dispute.id(), 0,
				"concurrent-resolve-key-02", resolution));
		resolveStart.countDown();
		var resolutionResults = List.of(resolveFirst.join(), resolveSecond.join());
		assertThat(resolutionResults).filteredOn(AppointmentDisputeResponse.class::isInstance).hasSize(1);
		assertThat(resolutionResults).filteredOn(ApiException.class::isInstance).singleElement()
				.extracting(value -> ((ApiException) value).code()).isEqualTo("APPOINTMENT_DISPUTE_ALREADY_RESOLVED");
		assertThat(jdbc.sql("""
				select count(*) from service_credit_ledger
				where appointment_id=:id and event_type='ADJUSTED_RELEASED'
				""").param("id", fixture.appointmentId()).query(Long.class).single()).isOne();
	}

	private CompletableFuture<Object> concurrent(CountDownLatch start, java.util.function.Supplier<Object> action) {
		return CompletableFuture.supplyAsync(() -> {
			try {
				start.await();
				return action.get();
			}
			catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
				return interrupted;
			}
			catch (RuntimeException failure) {
				return failure;
			}
		});
	}

	private Fixture completedAppointment(Instant settledAt) {
		var userId = UUID.randomUUID();
		var specialistId = UUID.randomUUID();
		var appointmentId = UUID.randomUUID();
		var slotId = UUID.randomUUID();
		var periodId = UUID.randomUUID();
		var creditId = UUID.randomUUID();
		var start = settledAt.minusSeconds(3_700);
		jdbc.sql("""
				insert into specialist_profile (
				 account_id, display_name, biography, years_experience, timezone, approval_status,
				 submitted_at, reviewed_at, reviewed_by
				) values (:id, 'Dispute specialist', 'Operational test profile', 5, 'Asia/Ho_Chi_Minh',
				 'APPROVED', now(), now(), :admin)
				""").param("id", specialistId).param("admin", UUID.randomUUID()).update();
		jdbc.sql("""
				insert into availability_slot (
				 id, specialist_account_id, start_at, end_at, timezone, modality, status,
				 idempotency_key, withdrawn_at, created_at, updated_at
				) values (:id, :specialistId, :startAt, :endAt, 'Asia/Ho_Chi_Minh', 'IN_APP_CHAT',
				 'WITHDRAWN', :key, now(), now(), now())
				""").param("id", slotId).param("specialistId", specialistId).param("startAt", Timestamp.from(start))
				.param("endAt", Timestamp.from(start.plusSeconds(3_600))).param("key", "dispute-slot-" + slotId).update();
		jdbc.sql("""
				insert into service_credit_period (
				 id, account_id, plan_version, package_code, source, source_reference,
				 period_start, period_end, allocated_count, credit_policy_version, created_at, updated_at
				) values (:id, :userId, 'dispute-test-v1', 'PLUS', 'PAID', :reference,
				 :periodStart, :periodEnd, 1, 'consultation-credit-v1', now(), now())
				""").param("id", periodId).param("userId", userId).param("reference", "dispute-" + appointmentId)
				.param("periodStart", Timestamp.from(start.minusSeconds(86_400)))
				.param("periodEnd", Timestamp.from(start.plusSeconds(172_800))).update();
		jdbc.sql("""
				insert into service_credit (id, period_id, ordinal, state, appointment_id, created_at, updated_at)
				values (:id, :periodId, 1, 'CONSUMED', :appointmentId, now(), now())
				""").param("id", creditId).param("periodId", periodId).param("appointmentId", appointmentId).update();
		jdbc.sql("""
				insert into appointment (
				 id, user_account_id, specialist_account_id, availability_slot_id, service_credit_id,
				 status, modality, scheduled_start_at, scheduled_end_at, display_timezone,
				 requested_at, decision_deadline_at, idempotency_key, decided_at, decision_reason,
				 session_outcome, session_outcome_reason, session_policy_version, session_ended_at,
				 session_settled_at, completion_fact_id, created_at, updated_at
				) values (
				 :id, :userId, :specialistId, :slotId, :creditId,
				 'COMPLETED', 'IN_APP_CHAT', :startAt, :endAt, 'Asia/Ho_Chi_Minh',
				 :requestedAt, :deadline, :key, :decidedAt, 'SPECIALIST_ACCEPTED',
				 'COMPLETED', 'EVIDENCE_REQUIREMENTS_MET', 'chat-session-completion-v1', :endedAt,
				 :settledAt, :completionFactId, now(), now()
				)
				""").param("id", appointmentId).param("userId", userId).param("specialistId", specialistId)
				.param("slotId", slotId).param("creditId", creditId).param("startAt", Timestamp.from(start))
				.param("endAt", Timestamp.from(start.plusSeconds(3_600)))
				.param("requestedAt", Timestamp.from(start.minusSeconds(7_200)))
				.param("deadline", Timestamp.from(start.minusSeconds(3_600)))
				.param("key", "dispute-appointment-" + appointmentId)
				.param("decidedAt", Timestamp.from(start.minusSeconds(4_000)))
				.param("endedAt", Timestamp.from(start.plusSeconds(3_600)))
				.param("settledAt", Timestamp.from(settledAt)).param("completionFactId", UUID.randomUUID()).update();
		jdbc.sql("""
				insert into service_credit_ledger (
				 id, credit_id, account_id, event_type, appointment_id, idempotency_key, occurred_at
				) values (:id, :creditId, :userId, 'CONSUMED', :appointmentId, :key, :occurredAt)
				""").param("id", UUID.randomUUID()).param("creditId", creditId).param("userId", userId)
				.param("appointmentId", appointmentId).param("key", "settled-credit-" + appointmentId)
				.param("occurredAt", Timestamp.from(settledAt)).update();
		return new Fixture(appointmentId, userId, specialistId, creditId, start);
	}

	private Fixture confirmedAppointment() {
		var fixture = completedAppointment(Instant.now().minusSeconds(300));
		jdbc.sql("""
				update appointment set status='CONFIRMED', session_outcome=null,
				 session_outcome_reason=null, session_policy_version=null, session_ended_at=null,
				 session_settled_at=null, completion_fact_id=null where id=:id
				""").param("id", fixture.appointmentId()).update();
		jdbc.sql("update service_credit set state='HELD' where id=:id")
				.param("id", fixture.creditId()).update();
		jdbc.sql("update service_credit_ledger set event_type='HELD' where appointment_id=:id")
				.param("id", fixture.appointmentId()).update();
		return fixture;
	}

	private OperationalState operationalState(Fixture fixture) {
		return jdbc.sql("""
				select a.status, a.session_outcome, a.session_settled_at, c.state as credit_state,
				 (select count(*) from appointment_dispute d where d.appointment_id=a.id) as dispute_count,
				 (select count(*) from service_credit_ledger l
				   where l.appointment_id=a.id and l.event_type='ADJUSTED_RELEASED') as adjustment_count
				from appointment a join service_credit c on c.id=a.service_credit_id
				where a.id=:id
				""").param("id", fixture.appointmentId()).query((row, ignored) -> new OperationalState(
				row.getString("status"), row.getString("session_outcome"),
				row.getTimestamp("session_settled_at") == null ? null : row.getTimestamp("session_settled_at").toInstant(),
				row.getString("credit_state"), row.getLong("dispute_count"), row.getLong("adjustment_count"))).single();
	}

	private org.springframework.test.web.servlet.request.RequestPostProcessor actor(UUID id, String role) {
		return jwt().jwt(token -> token.subject(id.toString()).claim("roles", List.of(role)))
				.authorities(new SimpleGrantedAuthority("ROLE_" + role));
	}

	private record Fixture(UUID appointmentId, UUID userId, UUID specialistId, UUID creditId, Instant sessionStart) { }
	private record OperationalState(String status, String sessionOutcome, Instant sessionSettledAt, String creditState,
			long disputeCount, long adjustmentCount) { }
}
