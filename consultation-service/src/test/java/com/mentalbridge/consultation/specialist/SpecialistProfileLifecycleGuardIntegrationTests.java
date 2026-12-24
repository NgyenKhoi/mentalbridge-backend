package com.mentalbridge.consultation.specialist;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import com.mentalbridge.consultation.ConsultationTestProperties;
import com.mentalbridge.consultation.TestcontainersConfiguration;

@Import({ TestcontainersConfiguration.class, SpecialistProfileFlowIntegrationTests.AuditClockConfiguration.class })
@SpringBootTest
@AutoConfigureMockMvc
class SpecialistProfileLifecycleGuardIntegrationTests extends ConsultationTestProperties {

	@Autowired MockMvc mvc;
	@Autowired JdbcClient jdbc;
	@Autowired SpecialistProfileFlowIntegrationTests.AuditClock clock;

	@BeforeEach
	void orderProfileCommandsWithDistinctAuditInstants() {
		clock.reset(Instant.now());
	}

	@Test
	void ownProfileReadWithoutBearerTokenIsUnauthenticated() throws Exception {
		mvc.perform(get("/api/v1/specialist-profile"))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.code").value("UNAUTHENTICATED"))
				.andExpect(jsonPath("$.title").value("Authentication is required"));
	}

	@Test
	void firstDraftCreationWithIfMatchIsRejectedWithoutCreatingAProfile() throws Exception {
		var specialistId = UUID.randomUUID();
		mvc.perform(put("/api/v1/specialist-profile").with(specialist(specialistId)).header("If-Match", "\"0\"")
				.contentType(MediaType.APPLICATION_JSON).content(profileBody("New", 5)))
				.andExpect(status().isPreconditionFailed())
				.andExpect(jsonPath("$.code").value("SPECIALIST_PROFILE_VERSION_MISMATCH"))
				.andExpect(jsonPath("$.title").value("A new specialist profile must not include If-Match"));
		mvc.perform(get("/api/v1/specialist-profile").with(specialist(specialistId)))
				.andExpect(status().isNotFound());
	}

	@Test
	void draftWithYearsOfExperienceAboveEightyIsRejected() throws Exception {
		var specialistId = UUID.randomUUID();
		mvc.perform(put("/api/v1/specialist-profile").with(specialist(specialistId))
				.contentType(MediaType.APPLICATION_JSON).content(profileBody("Too senior", 81)))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
				.andExpect(jsonPath("$.title").value("Request validation failed"));
		mvc.perform(get("/api/v1/specialist-profile").with(specialist(specialistId)))
				.andExpect(status().isNotFound());
	}

	@Test
	void userRoleCannotCreateSpecialistProfile() throws Exception {
		mvc.perform(put("/api/v1/specialist-profile").with(user(UUID.randomUUID()))
				.contentType(MediaType.APPLICATION_JSON).content(profileBody("Not a specialist", 5)))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.code").value("CONSULTATION_ROLE_REQUIRED"))
				.andExpect(jsonPath("$.title").value("The required Consultation role is missing"));
	}

	@Test
	void draftUpdateWithStaleIfMatchIsRejectedAndKeepsTheSavedDraft() throws Exception {
		var specialistId = UUID.randomUUID();
		var etag = create(specialistId);
		mvc.perform(put("/api/v1/specialist-profile").with(specialist(specialistId)).header("If-Match", etag)
				.contentType(MediaType.APPLICATION_JSON).content(profileBody("Second", 5)))
				.andExpect(status().isOk());

		mvc.perform(put("/api/v1/specialist-profile").with(specialist(specialistId)).header("If-Match", etag)
				.contentType(MediaType.APPLICATION_JSON).content(profileBody("Stale", 5)))
				.andExpect(status().isPreconditionFailed())
				.andExpect(jsonPath("$.code").value("SPECIALIST_PROFILE_VERSION_MISMATCH"))
				.andExpect(jsonPath("$.title").value("Specialist profile changed since it was read"));
		mvc.perform(get("/api/v1/specialist-profile").with(specialist(specialistId)))
				.andExpect(status().isOk()).andExpect(jsonPath("$.displayName").value("Second"));
	}

	@Test
	void approvedProfileCannotBeEditedInTheDraftFlow() throws Exception {
		var specialistId = UUID.randomUUID();
		var approvedEtag = approve(specialistId, UUID.randomUUID());
		mvc.perform(put("/api/v1/specialist-profile").with(specialist(specialistId)).header("If-Match", approvedEtag)
				.contentType(MediaType.APPLICATION_JSON).content(profileBody("Direct edit", 5)))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("SPECIALIST_PROFILE_NOT_EDITABLE"))
				.andExpect(jsonPath("$.title")
						.value("Only a pending or rejected specialist profile can be edited in this flow"));
		mvc.perform(get("/api/v1/specialist-profile").with(specialist(specialistId)))
				.andExpect(status().isOk()).andExpect(jsonPath("$.approvalStatus").value("APPROVED"))
				.andExpect(jsonPath("$.displayName").value("Lifecycle specialist"));
	}

	@Test
	void duplicateSubmitReplaysWithoutASecondReviewEntry() throws Exception {
		var specialistId = UUID.randomUUID();
		var submittedEtag = createAndSubmit(specialistId);

		mvc.perform(post("/api/v1/specialist-profile/submit").with(specialist(specialistId))
				.header("If-Match", submittedEtag))
				.andExpect(status().isOk()).andExpect(header().string("ETag", submittedEtag))
				.andExpect(jsonPath("$.approvalStatus").value("PENDING"))
				.andExpect(jsonPath("$.submittedAt").isNotEmpty());
		assertThat(statusHistory(specialistId)).containsExactly("PENDING");
	}

	@Test
	void submitWithStaleIfMatchIsRejected() throws Exception {
		var specialistId = UUID.randomUUID();
		var etag = create(specialistId);
		mvc.perform(put("/api/v1/specialist-profile").with(specialist(specialistId)).header("If-Match", etag)
				.contentType(MediaType.APPLICATION_JSON).content(profileBody("Edited", 5)))
				.andExpect(status().isOk());

		mvc.perform(post("/api/v1/specialist-profile/submit").with(specialist(specialistId)).header("If-Match", etag))
				.andExpect(status().isPreconditionFailed())
				.andExpect(jsonPath("$.code").value("SPECIALIST_PROFILE_VERSION_MISMATCH"))
				.andExpect(jsonPath("$.title").value("Specialist profile changed since it was read"));
		mvc.perform(get("/api/v1/specialist-profile").with(specialist(specialistId)))
				.andExpect(status().isOk()).andExpect(jsonPath("$.submittedAt").isEmpty());
	}

	@Test
	void approvedProfileCannotBeSubmittedAgain() throws Exception {
		var specialistId = UUID.randomUUID();
		var approvedEtag = approve(specialistId, UUID.randomUUID());
		mvc.perform(post("/api/v1/specialist-profile/submit").with(specialist(specialistId))
				.header("If-Match", approvedEtag))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("SPECIALIST_PROFILE_NOT_SUBMITTABLE"))
				.andExpect(jsonPath("$.title").value("Only a pending specialist profile can be submitted"));
		assertThat(statusHistory(specialistId)).containsExactly("PENDING", "APPROVED");
	}

	@Test
	void repeatedResubmitWithoutEditCreatesNoSecondReviewAndDoesNotApprove() throws Exception {
		var specialistId = UUID.randomUUID();
		var rejectedEtag = reject(specialistId, UUID.randomUUID());
		var resubmitted = mvc.perform(post("/api/v1/specialist-profile/resubmit").with(specialist(specialistId))
				.header("If-Match", rejectedEtag))
				.andExpect(status().isOk()).andExpect(jsonPath("$.approvalStatus").value("PENDING"))
				.andReturn().getResponse().getHeader("ETag");

		mvc.perform(post("/api/v1/specialist-profile/resubmit").with(specialist(specialistId))
				.header("If-Match", resubmitted))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("SPECIALIST_PROFILE_NOT_RESUBMITTABLE"));
		mvc.perform(get("/api/v1/specialist-profile").with(specialist(specialistId)))
				.andExpect(status().isOk()).andExpect(jsonPath("$.approvalStatus").value("PENDING"))
				.andExpect(header().string("ETag", resubmitted));
		assertThat(statusHistory(specialistId)).containsExactly("PENDING", "REJECTED", "PENDING");
	}

	@Test
	void resubmitWithoutIfMatchIsRejectedWithoutTransition() throws Exception {
		var specialistId = UUID.randomUUID();
		reject(specialistId, UUID.randomUUID());
		mvc.perform(post("/api/v1/specialist-profile/resubmit").with(specialist(specialistId)))
				.andExpect(status().isPreconditionRequired())
				.andExpect(jsonPath("$.code").value("PROFILE_VERSION_REQUIRED"));
		mvc.perform(get("/api/v1/specialist-profile").with(specialist(specialistId)))
				.andExpect(status().isOk()).andExpect(jsonPath("$.approvalStatus").value("REJECTED"));
		assertThat(statusHistory(specialistId)).containsExactly("PENDING", "REJECTED");
	}

	@Test
	void resubmitWithStaleIfMatchIsRejectedAndReviewStateIsUnchanged() throws Exception {
		var specialistId = UUID.randomUUID();
		var rejectedEtag = reject(specialistId, UUID.randomUUID());
		mvc.perform(put("/api/v1/specialist-profile").with(specialist(specialistId)).header("If-Match", rejectedEtag)
				.contentType(MediaType.APPLICATION_JSON).content(profileBody("Remediated", 5)))
				.andExpect(status().isOk());

		mvc.perform(post("/api/v1/specialist-profile/resubmit").with(specialist(specialistId))
				.header("If-Match", rejectedEtag))
				.andExpect(status().isPreconditionFailed())
				.andExpect(jsonPath("$.code").value("SPECIALIST_PROFILE_VERSION_MISMATCH"));
		mvc.perform(get("/api/v1/specialist-profile").with(specialist(specialistId)))
				.andExpect(status().isOk()).andExpect(jsonPath("$.approvalStatus").value("REJECTED"));
		assertThat(statusHistory(specialistId)).containsExactly("PENDING", "REJECTED");
	}

	@Test
	void adminDetailOfUnknownProfileIsNotFound() throws Exception {
		mvc.perform(get("/api/v1/admin/specialist-profiles/{id}", UUID.randomUUID()).with(admin(UUID.randomUUID())))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("SPECIALIST_PROFILE_NOT_FOUND"));
	}

	@Test
	void adminCannotApproveAProfileThatWasNeverSubmittedForReview() throws Exception {
		var specialistId = UUID.randomUUID();
		var draftEtag = create(specialistId);
		mvc.perform(post("/api/v1/admin/specialist-profiles/{id}/approve", specialistId)
				.with(admin(UUID.randomUUID())).header("If-Match", draftEtag))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("SPECIALIST_PROFILE_NOT_APPROVABLE"));
		mvc.perform(get("/api/v1/specialist-profile").with(specialist(specialistId)))
				.andExpect(status().isOk()).andExpect(jsonPath("$.approvalStatus").value("PENDING"));
		assertThat(statusHistory(specialistId)).isEmpty();
	}

	@Test
	void rejectWithoutReasonCodeIsRejected() throws Exception {
		var specialistId = UUID.randomUUID();
		var submittedEtag = createAndSubmit(specialistId);
		mvc.perform(post("/api/v1/admin/specialist-profiles/{id}/reject", specialistId)
				.with(admin(UUID.randomUUID())).header("If-Match", submittedEtag)
				.contentType(MediaType.APPLICATION_JSON).content("{}"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
		assertThat(statusHistory(specialistId)).containsExactly("PENDING");
	}

	@Test
	void rejectOfAnAlreadyApprovedProfileIsAStaleTransition() throws Exception {
		var specialistId = UUID.randomUUID();
		var approvedEtag = approve(specialistId, UUID.randomUUID());
		mvc.perform(post("/api/v1/admin/specialist-profiles/{id}/reject", specialistId)
				.with(admin(UUID.randomUUID())).header("If-Match", approvedEtag)
				.contentType(MediaType.APPLICATION_JSON).content("{\"reasonCode\":\"PROFILE_INFORMATION_INCOMPLETE\"}"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("SPECIALIST_PROFILE_NOT_REJECTABLE"));
		assertThat(statusHistory(specialistId)).containsExactly("PENDING", "APPROVED");
	}

	@Test
	void nonAdminActorsCannotSuspendASpecialist() throws Exception {
		var specialistId = UUID.randomUUID();
		var approvedEtag = approve(specialistId, UUID.randomUUID());
		var body = "{\"reasonCode\":\"QUALITY_REVIEW_REQUIRED\"}";
		mvc.perform(post("/api/v1/admin/specialist-profiles/{id}/suspend", specialistId)
				.with(specialist(specialistId)).header("If-Match", approvedEtag)
				.contentType(MediaType.APPLICATION_JSON).content(body))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.code").value("CONSULTATION_ROLE_REQUIRED"));
		mvc.perform(post("/api/v1/admin/specialist-profiles/{id}/suspend", specialistId)
				.header("If-Match", approvedEtag).contentType(MediaType.APPLICATION_JSON).content(body))
				.andExpect(status().isUnauthorized());
		mvc.perform(get("/api/v1/specialist-profile").with(specialist(specialistId)))
				.andExpect(status().isOk()).andExpect(jsonPath("$.approvalStatus").value("APPROVED"));
	}

	@Test
	void restoreOfANonSuspendedProfileIsRejected() throws Exception {
		var specialistId = UUID.randomUUID();
		var submittedEtag = createAndSubmit(specialistId);
		mvc.perform(post("/api/v1/admin/specialist-profiles/{id}/restore", specialistId)
				.with(admin(UUID.randomUUID())).header("If-Match", submittedEtag))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("SPECIALIST_PROFILE_NOT_RESTORABLE"));
		assertThat(statusHistory(specialistId)).containsExactly("PENDING");
	}

	@Test
	void nonAdminActorsCannotRestoreASpecialist() throws Exception {
		var specialistId = UUID.randomUUID();
		var adminId = UUID.randomUUID();
		var approvedEtag = approve(specialistId, adminId);
		var suspendedEtag = mvc.perform(post("/api/v1/admin/specialist-profiles/{id}/suspend", specialistId)
				.with(admin(adminId)).header("If-Match", approvedEtag)
				.contentType(MediaType.APPLICATION_JSON).content("{\"reasonCode\":\"QUALITY_REVIEW_REQUIRED\"}"))
				.andExpect(status().isOk()).andReturn().getResponse().getHeader("ETag");

		mvc.perform(post("/api/v1/admin/specialist-profiles/{id}/restore", specialistId)
				.with(specialist(specialistId)).header("If-Match", suspendedEtag))
				.andExpect(status().isForbidden())
				.andExpect(jsonPath("$.code").value("CONSULTATION_ROLE_REQUIRED"));
		mvc.perform(post("/api/v1/admin/specialist-profiles/{id}/restore", specialistId)
				.with(user(UUID.randomUUID())).header("If-Match", suspendedEtag))
				.andExpect(status().isForbidden());
		mvc.perform(get("/api/v1/specialist-profile").with(specialist(specialistId)))
				.andExpect(status().isOk()).andExpect(jsonPath("$.approvalStatus").value("SUSPENDED"));
	}

	private String create(UUID specialistId) throws Exception {
		return mvc.perform(put("/api/v1/specialist-profile").with(specialist(specialistId))
				.contentType(MediaType.APPLICATION_JSON).content(profileBody("Lifecycle specialist", 5)))
				.andExpect(status().isCreated()).andReturn().getResponse().getHeader("ETag");
	}

	private String createAndSubmit(UUID specialistId) throws Exception {
		return mvc.perform(post("/api/v1/specialist-profile/submit").with(specialist(specialistId))
				.header("If-Match", create(specialistId)))
				.andExpect(status().isOk()).andReturn().getResponse().getHeader("ETag");
	}

	private String approve(UUID specialistId, UUID adminId) throws Exception {
		return mvc.perform(post("/api/v1/admin/specialist-profiles/{id}/approve", specialistId)
				.with(admin(adminId)).header("If-Match", createAndSubmit(specialistId)))
				.andExpect(status().isOk()).andReturn().getResponse().getHeader("ETag");
	}

	private String reject(UUID specialistId, UUID adminId) throws Exception {
		return mvc.perform(post("/api/v1/admin/specialist-profiles/{id}/reject", specialistId)
				.with(admin(adminId)).header("If-Match", createAndSubmit(specialistId))
				.contentType(MediaType.APPLICATION_JSON).content("{\"reasonCode\":\"PROFILE_INFORMATION_INCOMPLETE\"}"))
				.andExpect(status().isOk()).andReturn().getResponse().getHeader("ETag");
	}

	private java.util.List<String> statusHistory(UUID specialistId) {
		return jdbc.sql("""
				select approval_status from specialist_profile_status_history
				where specialist_account_id=:id order by occurred_at, id
				""").param("id", specialistId).query(String.class).list();
	}

	private RequestPostProcessor specialist(UUID id) {
		return jwt().jwt(token -> token.subject(id.toString()))
				.authorities(new SimpleGrantedAuthority("ROLE_SPECIALIST"));
	}

	private RequestPostProcessor admin(UUID id) {
		return jwt().jwt(token -> token.subject(id.toString()))
				.authorities(new SimpleGrantedAuthority("ROLE_ADMIN"));
	}

	private RequestPostProcessor user(UUID id) {
		return jwt().jwt(token -> token.subject(id.toString()))
				.authorities(new SimpleGrantedAuthority("ROLE_USER"));
	}

	private String profileBody(String displayName, int yearsOfExperience) {
		return """
				{"displayName":"%s","bio":"Non-clinical support profile",\
				"supportAreas":["DEPRESSIVE_SYMPTOMS","ANXIETY_SYMPTOMS"],\
				"languages":["vi","en"],"yearsOfExperience":%d,"timezone":"Asia/Ho_Chi_Minh"}
				""".formatted(displayName, yearsOfExperience);
	}
}
