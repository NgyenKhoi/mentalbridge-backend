package com.mentalbridge.community;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;

@Import(TestcontainersConfiguration.class)
@SpringBootTest
@AutoConfigureMockMvc
class CommunityModerationIntegrationTests extends CommunityTestProperties {

	private static final UUID AUTHOR = UUID.fromString("00000000-0000-0000-0000-000000000041");
	private static final UUID REPORTER = UUID.fromString("00000000-0000-0000-0000-000000000042");
	private static final UUID ADMIN = UUID.fromString("00000000-0000-0000-0000-000000000043");

	@Autowired MockMvc mvc;
	@Autowired ObjectMapper objectMapper;
	@Autowired JdbcClient jdbc;

	@BeforeEach
	void cleanBusinessData() {
		jdbc.sql("delete from community_interaction_outbox").update();
		jdbc.sql("delete from community_access_restriction").update();
		jdbc.sql("delete from community_moderation_action").update();
		jdbc.sql("delete from community_report").update();
		jdbc.sql("delete from community_moderation_case").update();
		jdbc.sql("delete from community_content_hide").update();
		jdbc.sql("delete from community_comment_revision").update();
		jdbc.sql("delete from community_comment").update();
		jdbc.sql("delete from community_block").update();
		jdbc.sql("delete from community_media").update();
		jdbc.sql("delete from community_post_topic").update();
		jdbc.sql("delete from community_post").update();
		jdbc.sql("delete from community_profile").update();
	}

	@AfterEach
	void cleanModerationDataAfterEach() {
		cleanBusinessData();
	}

	@Test
	void reportRetryCreatesOneHighPriorityCaseAndRejectsConflictingReuse() throws Exception {
		var postId = createPost();
		var report = Map.of("targetType", "POST", "targetId", postId, "reason",
				"SELF_HARM_OR_CRISIS_CONCERN", "details", "Nội dung cần được người kiểm duyệt xem xét.");
		for (var attempt = 0; attempt < 2; attempt++) {
			mvc.perform(post("/api/v1/community/reports").with(user(REPORTER))
					.header("Idempotency-Key", "moderation-report-retry-0001")
					.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(report)))
					.andExpect(status().isAccepted());
		}
		assertThat(jdbc.sql("select count(*) from community_report").query(Long.class).single()).isOne();
		assertThat(jdbc.sql("select priority from community_moderation_case").query(String.class).single()).isEqualTo("HIGH");

		mvc.perform(post("/api/v1/community/reports").with(user(REPORTER))
				.header("Idempotency-Key", "moderation-report-retry-0001")
				.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(Map.of(
						"targetType", "POST", "targetId", postId, "reason", "SPAM", "details", "Khác"))))
				.andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
	}

	@Test
	void hideAndBlockAreOwnerScopedAndFailClosed() throws Exception {
		var postId = createPost();
		var authorProfile = profileId(AUTHOR);
		mvc.perform(put("/api/v1/community/hidden-content/POST/{id}", postId).with(user(REPORTER)))
				.andExpect(status().isNoContent());
		mvc.perform(get("/api/v1/community/posts/{id}", postId).with(user(REPORTER)))
				.andExpect(status().isNotFound());
		mvc.perform(get("/api/v1/community/posts/{id}", postId).with(user(AUTHOR))).andExpect(status().isOk());
		mvc.perform(delete("/api/v1/community/hidden-content/POST/{id}", postId).with(user(REPORTER)))
				.andExpect(status().isNoContent());
		mvc.perform(put("/api/v1/community/blocks/{id}", authorProfile).with(user(REPORTER)))
				.andExpect(status().isNoContent());
		mvc.perform(get("/api/v1/community/posts/{id}", postId).with(user(REPORTER)))
				.andExpect(status().isNotFound());
		mvc.perform(delete("/api/v1/community/blocks/{id}", authorProfile).with(user(REPORTER)))
				.andExpect(status().isNoContent());
		mvc.perform(get("/api/v1/community/posts/{id}", postId).with(user(REPORTER))).andExpect(status().isOk());
	}

	@Test
	void adminModerationRecordsAuditAndRestrictsCommunityWithoutClinicalSideEffects() throws Exception {
		var postId = createPost();
		attachMedia(postId, "READY", "https://cdn.example.test/moderation-evidence.jpg", 0);
		attachMedia(postId, "PROCESSING", null, 1);
		report(postId, "SPAM", "moderation-report-action-0001");
		report(postId, "SELF_HARM_OR_CRISIS_CONCERN", "moderation-report-action-0002");
		var caseId = jdbc.sql("select id from community_moderation_case").query(UUID.class).single();
		assertThat(jdbc.sql("select count(*) from community_report").query(Long.class).single()).isOne();
		assertThat(jdbc.sql("select priority from community_moderation_case").query(String.class).single())
				.isEqualTo("NORMAL");
		mvc.perform(get("/api/v1/community/admin/moderation-cases").with(user(REPORTER)))
				.andExpect(status().isForbidden());
		mvc.perform(get("/api/v1/community/admin/moderation-cases").param("state", "OPEN").with(admin()))
				.andExpect(status().isOk()).andExpect(jsonPath("$[0].caseId").value(caseId.toString()))
				.andExpect(jsonPath("$[0].reportContexts[0]").value("Xem xét"))
				.andExpect(jsonPath("$[0].evidence.content").value("Một câu chuyện cần không gian an toàn."))
				.andExpect(jsonPath("$[0].evidence.media.length()").value(1))
				.andExpect(jsonPath("$[0].evidence.media[0].type").value("IMAGE"))
				.andExpect(jsonPath("$[0].evidence.media[0].url").value("https://cdn.example.test/moderation-evidence.jpg"));
		mvc.perform(post("/api/v1/community/admin/moderation-cases/{id}/actions", caseId).with(admin())
				.header("Idempotency-Key", "moderation-action-hide-0001")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"action\":\"HIDE\",\"reasonCode\":\"CONFIRMED_SPAM\"}"))
				.andExpect(status().isCreated()).andExpect(jsonPath("$.actions[0].priorState").value("ACTIVE"))
				.andExpect(jsonPath("$.actions[0].resultingState").value("MODERATION_HIDDEN"));
		mvc.perform(get("/api/v1/community/posts/{id}", postId).with(user(REPORTER))).andExpect(status().isNotFound());
		assertThat(jdbc.sql("select count(*) from community_moderation_action").query(Long.class).single()).isOne();

		mvc.perform(post("/api/v1/community/admin/moderation-cases/{id}/actions", caseId).with(admin())
				.header("Idempotency-Key", "moderation-action-restrict-0001")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"action\":\"RESTRICT_COMMUNITY_ACCESS\",\"reasonCode\":\"REPEATED_ABUSE\"}"))
				.andExpect(status().isCreated());
		mvc.perform(get("/api/v1/community/feed").with(user(AUTHOR))).andExpect(status().isForbidden())
				.andExpect(jsonPath("$.code").value("COMMUNITY_ACCESS_UNAVAILABLE"));
		act(caseId, "moderation-action-restore-0001", "RESTORE", "CONTENT_APPEAL_ACCEPTED");
		assertThat(jdbc.sql("select lifted_at is null from community_access_restriction where profile_id = :profile")
				.param("profile", profileId(AUTHOR)).query(Boolean.class).single()).isTrue();
		mvc.perform(get("/api/v1/community/feed").with(user(AUTHOR))).andExpect(status().isForbidden());
	}

	@Test
	void removingAReportedPostQueuesOneAuthorNoticeWithoutReporterOrModeratorIdentity() throws Exception {
		var postId = createPost();
		report(postId, "HARASSMENT", "moderation-report-remove-0001");
		var caseId = jdbc.sql("select id from community_moderation_case").query(UUID.class).single();

		act(caseId, "moderation-action-remove-0001", "REMOVE", "CONFIRMED_HARASSMENT");
		act(caseId, "moderation-action-remove-0001", "REMOVE", "CONFIRMED_HARASSMENT");
		act(caseId, "moderation-action-remove-0002", "REMOVE", "CONFIRMED_HARASSMENT");

		var payloads = jdbc.sql("select event_payload::text from community_interaction_outbox where deduplication_key like :key")
				.param("key", "MODERATION_REMOVED:" + postId + ":%").query(String.class).list();
		assertThat(payloads).hasSize(1);
		var payload = objectMapper.readTree(payloads.getFirst());
		assertThat(payload.path("interactionKind").asText()).isEqualTo("POST_REMOVED");
		assertThat(payload.path("targetOwnerRoutingReference").asText()).isEqualTo(AUTHOR.toString());
		assertThat(payload.path("targetId").asText()).isEqualTo(postId.toString());
		assertThat(payload.has("actorCommunityProfileId")).isFalse();
		assertThat(payloads.getFirst()).doesNotContain(REPORTER.toString(), ADMIN.toString(), "HARASSMENT");
	}

	@Test
	void reportNoticesReachTheReporterOnceWithoutReasonOrAuthorIdentity() throws Exception {
		var postId = createPost();
		report(postId, "SPAM", "moderation-report-notice-0001");
		var caseId = jdbc.sql("select id from community_moderation_case").query(UUID.class).single();

		act(caseId, "moderation-action-notice-0001", "NO_ACTION", "NO_VIOLATION");
		act(caseId, "moderation-action-notice-0002", "HIDE", "CONFIRMED_SPAM");

		var received = jdbc.sql("select event_payload::text from community_interaction_outbox where deduplication_key like 'REPORT_RECEIVED:%'")
				.query(String.class).list();
		var outcomes = jdbc.sql("select event_payload::text from community_interaction_outbox where deduplication_key like 'REPORT_OUTCOME:%'")
				.query(String.class).list();
		assertThat(received).hasSize(1);
		assertThat(outcomes).hasSize(1);
		var receivedPayload = objectMapper.readTree(received.getFirst());
		assertThat(receivedPayload.path("interactionKind").asText()).isEqualTo("REPORT_RECEIVED");
		assertThat(receivedPayload.path("targetOwnerRoutingReference").asText()).isEqualTo(REPORTER.toString());
		assertThat(receivedPayload.path("targetId").asText()).isEqualTo(postId.toString());
		assertThat(receivedPayload.has("actorCommunityProfileId")).isFalse();
		var outcome = objectMapper.readTree(outcomes.getFirst());
		assertThat(outcome.path("interactionKind").asText()).isEqualTo("REPORT_DISMISSED");
		assertThat(outcome.path("targetOwnerRoutingReference").asText()).isEqualTo(REPORTER.toString());
		for (var payload : List.of(received.getFirst(), outcomes.getFirst()))
			assertThat(payload).doesNotContain(AUTHOR.toString(), ADMIN.toString(), "SPAM", "Xem xét");
	}

	@Test
	void hidingAndRestoringACommentKeepsTheActiveCountAndRevisionAuditConsistent() throws Exception {
		var postId = createPost();
		var commentId = createComment(postId);
		reportTarget("COMMENT", commentId, "HARASSMENT", "moderation-comment-report-0001");
		var caseId = jdbc.sql("select id from community_moderation_case where target_type = 'COMMENT'")
				.query(UUID.class).single();
		var initialPostVersion = jdbc.sql("select version from community_post where id = :id").param("id", postId)
				.query(Long.class).single();

		act(caseId, "moderation-comment-hide-0001", "HIDE", "CONFIRMED_HARASSMENT");
		assertThat(jdbc.sql("select comment_count from community_post where id = :id").param("id", postId)
				.query(Integer.class).single()).isZero();
		assertThat(jdbc.sql("select version from community_post where id = :id").param("id", postId)
				.query(Long.class).single()).isEqualTo(initialPostVersion + 1);
		act(caseId, "moderation-comment-restore-0001", "RESTORE", "APPEAL_ACCEPTED");
		assertThat(jdbc.sql("select comment_count from community_post where id = :id").param("id", postId)
				.query(Integer.class).single()).isOne();
		assertThat(jdbc.sql("select version from community_post where id = :id").param("id", postId)
				.query(Long.class).single()).isEqualTo(initialPostVersion + 2);
		assertThat(jdbc.sql("select count(*) from community_comment_revision where comment_id = :id and change_type = 'MODERATED'")
				.param("id", commentId).query(Long.class).single()).isEqualTo(2);
		assertThat(jdbc.sql("select count(*) from community_moderation_action where case_id = :id")
				.param("id", caseId).query(Long.class).single()).isEqualTo(2);
	}

	@Test
	void moderationCannotRepublishAPostOrCommentItsOwnerDeleted() throws Exception {
		var postId = createPost();
		var commentId = createComment(postId);
		reportTarget("COMMENT", commentId, "SPAM", "moderation-deleted-report-01");
		report(postId, "SPAM", "moderation-deleted-report-02");
		mvc.perform(delete("/api/v1/community/comments/{id}", commentId).with(user(REPORTER))
				.header("If-Match", "\"0\"")).andExpect(status().isNoContent());
		var postVersion = jdbc.sql("select version from community_post where id = :id").param("id", postId)
				.query(Long.class).single();
		mvc.perform(delete("/api/v1/community/posts/{id}", postId).with(user(AUTHOR))
				.header("If-Match", "\"" + postVersion + "\"")).andExpect(status().isNoContent());

		for (var target : Map.of("COMMENT", "community_comment", "POST", "community_post").entrySet()) {
			var caseId = jdbc.sql("select id from community_moderation_case where target_type = :type")
					.param("type", target.getKey()).query(UUID.class).single();
			act(caseId, "moderation-deleted-hide-" + target.getKey(), "HIDE", "CONFIRMED_SPAM");
			mvc.perform(post("/api/v1/community/admin/moderation-cases/{id}/actions", caseId).with(admin())
					.header("Idempotency-Key", "moderation-deleted-restore-" + target.getKey())
					.contentType(MediaType.APPLICATION_JSON)
					.content("{\"action\":\"RESTORE\",\"reasonCode\":\"APPEAL_ACCEPTED\"}"))
					.andExpect(status().isBadRequest());
			assertThat(jdbc.sql("select state from " + target.getValue()).query(String.class).single())
					.isEqualTo("OWNER_DELETED");
			assertThat(jdbc.sql("select resulting_state from community_moderation_action where case_id = :id")
					.param("id", caseId).query(String.class).list()).containsExactly("OWNER_DELETED");
		}
		assertThat(jdbc.sql("select comment_count from community_post").query(Integer.class).single()).isZero();
	}

	@Test
	void repeatedDecisionsWithoutAVersionChangeEachQueueAnAuditEvent() throws Exception {
		var postId = createPost();
		report(postId, "SPAM", "moderation-audit-report-0001");
		var caseId = jdbc.sql("select id from community_moderation_case").query(UUID.class).single();

		act(caseId, "moderation-audit-action-0001", "NO_ACTION", "NO_VIOLATION");
		act(caseId, "moderation-audit-action-0001", "NO_ACTION", "NO_VIOLATION");
		act(caseId, "moderation-audit-action-0002", "NO_ACTION", "NO_VIOLATION");

		assertThat(jdbc.sql("select count(*) from community_interaction_outbox where deduplication_key like 'audit:moderation:%'")
				.query(Long.class).single()).isEqualTo(2);
	}

	@Test
	void moderatorSensitiveWarningActionsAreAuditedIdempotentAndDoNotChangeVisibilityState() throws Exception {
		var postId = createPost();
		report(postId, "SEXUAL_OR_VIOLENT_CONTENT", "moderation-warning-report-0001");
		var caseId = jdbc.sql("select id from community_moderation_case where target_type = 'POST'")
				.query(UUID.class).single();

		for (var attempt = 0; attempt < 2; attempt++) {
			mvc.perform(post("/api/v1/community/admin/moderation-cases/{id}/actions", caseId).with(admin())
					.header("Idempotency-Key", "moderation-warning-apply-0001")
					.contentType(MediaType.APPLICATION_JSON)
					.content("{\"action\":\"APPLY_SENSITIVE_WARNING\",\"reasonCode\":\"DISTRESSING_DETAIL\"}"))
					.andExpect(status().isCreated())
					.andExpect(jsonPath("$.actions[0].priorState").value("NONE"))
					.andExpect(jsonPath("$.actions[0].resultingState").value("SENSITIVE_CONTENT"))
					.andExpect(jsonPath("$.actions[0].targetVersion").value(1));
		}
		assertThat(jdbc.sql("select count(*) from community_moderation_action where case_id = :id")
				.param("id", caseId).query(Long.class).single()).isOne();
		assertThat(jdbc.sql("select state, sensitive_content_warning, version from community_post where id = :id")
				.param("id", postId).query().singleRow())
				.containsEntry("state", "ACTIVE")
				.containsEntry("sensitive_content_warning", "SENSITIVE_CONTENT")
				.containsEntry("version", 1L);
		mvc.perform(get("/api/v1/community/posts/{id}", postId).with(user(REPORTER)))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.sensitiveContentWarning").value("SENSITIVE_CONTENT"));

		mvc.perform(post("/api/v1/community/admin/moderation-cases/{id}/actions", caseId).with(admin())
				.header("Idempotency-Key", "moderation-warning-remove-0001")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"action\":\"REMOVE_SENSITIVE_WARNING\",\"reasonCode\":\"WARNING_NO_LONGER_NEEDED\"}"))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.actions[1].priorState").value("SENSITIVE_CONTENT"))
				.andExpect(jsonPath("$.actions[1].resultingState").value("NONE"))
				.andExpect(jsonPath("$.actions[1].targetVersion").value(2));
		assertThat(jdbc.sql("select sensitive_content_warning from community_post where id = :id")
				.param("id", postId).query(String.class).optional()).isEmpty();
	}

	@Test
	void sensitiveWarningActionRejectsCommentTargets() throws Exception {
		var postId = createPost();
		var commentId = createComment(postId);
		reportTarget("COMMENT", commentId, "SEXUAL_OR_VIOLENT_CONTENT", "moderation-comment-warning-report-0001");
		var caseId = jdbc.sql("select id from community_moderation_case where target_type = 'COMMENT'")
				.query(UUID.class).single();

		mvc.perform(post("/api/v1/community/admin/moderation-cases/{id}/actions", caseId).with(admin())
				.header("Idempotency-Key", "moderation-comment-warning-0001")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"action\":\"APPLY_SENSITIVE_WARNING\",\"reasonCode\":\"POSTS_ONLY\"}"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
		assertThat(jdbc.sql("select count(*) from community_moderation_action where case_id = :id")
				.param("id", caseId).query(Long.class).single()).isZero();
	}

	@Test
	void operationsSummaryRequiresAdminAndReturnsAuthoritativeAggregateFacts() throws Exception {
		mvc.perform(get("/api/v1/community/admin/operations/summary"))
				.andExpect(status().isUnauthorized());

		mvc.perform(get("/api/v1/community/admin/operations/summary").with(user(REPORTER)))
				.andExpect(status().isForbidden());

		var postId = createPost();
		report(postId, "HARASSMENT", "summary-report-001");

		mvc.perform(get("/api/v1/community/admin/operations/summary").with(admin()))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.source").value("COMMUNITY"))
				.andExpect(jsonPath("$.asOf").exists())
				.andExpect(jsonPath("$.openModerationCases").value(1))
				.andExpect(jsonPath("$.totalModerationCases").value(1))
				.andExpect(jsonPath("$.content").doesNotExist())
				.andExpect(jsonPath("$.authorSubject").doesNotExist())
				.andExpect(jsonPath("$.details").doesNotExist());
	}

	private void attachMedia(UUID postId, String state, String url, int position) {
		jdbc.sql("""
				insert into community_media
				(id, owner_profile_id, post_id, media_type, state, delivery_url, width, height,
				 duration_seconds, alt_text, position, created_at, updated_at, version)
				values (:id, :ownerId, :postId, 'IMAGE', :state, :url, 1200, 800, null, null, :position, now(), now(), 0)
				""").param("id", UUID.randomUUID()).param("ownerId", profileId(AUTHOR)).param("postId", postId)
				.param("state", state).param("url", url, java.sql.Types.VARCHAR).param("position", position).update();
	}

	private UUID createPost() throws Exception {
		var response = mvc.perform(post("/api/v1/community/posts").with(user(AUTHOR))
				.header("Idempotency-Key", "moderation-post-create-0001")
				.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(Map.of(
						"content", "Một câu chuyện cần không gian an toàn.", "topics", List.of("MY_STORY"),
						"mediaIds", List.of())))).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
		return UUID.fromString(objectMapper.readTree(response).path("postId").asText());
	}

	private void report(UUID targetId, String reason, String key) throws Exception {
		reportTarget("POST", targetId, reason, key);
	}

	private void reportTarget(String targetType, UUID targetId, String reason, String key) throws Exception {
		mvc.perform(post("/api/v1/community/reports").with(user(REPORTER)).header("Idempotency-Key", key)
				.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(Map.of(
						"targetType", targetType, "targetId", targetId, "reason", reason, "details", "Xem xét"))))
				.andExpect(status().isAccepted());
	}

	private UUID createComment(UUID postId) throws Exception {
		var body = objectMapper.createObjectNode().put("content", "Mình đang lắng nghe bạn.").putNull("parentCommentId");
		var response = mvc.perform(post("/api/v1/community/posts/{postId}/comments", postId).with(user(REPORTER))
				.header("Idempotency-Key", "moderation-comment-create-0001")
				.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)))
				.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
		return UUID.fromString(objectMapper.readTree(response).path("commentId").asText());
	}

	private void act(UUID caseId, String key, String action, String reasonCode) throws Exception {
		mvc.perform(post("/api/v1/community/admin/moderation-cases/{id}/actions", caseId).with(admin())
				.header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
				.content(objectMapper.writeValueAsString(Map.of("action", action, "reasonCode", reasonCode))))
				.andExpect(status().isCreated());
	}

	private UUID profileId(UUID subject) {
		return jdbc.sql("select id from community_profile where account_subject = :subject")
				.param("subject", subject).query(UUID.class).single();
	}

	private org.springframework.test.web.servlet.request.RequestPostProcessor user(UUID subject) {
		return jwt().jwt(token -> token.subject(subject.toString())).authorities(new SimpleGrantedAuthority("ROLE_USER"));
	}

	private org.springframework.test.web.servlet.request.RequestPostProcessor admin() {
		return jwt().jwt(token -> token.subject(ADMIN.toString())).authorities(new SimpleGrantedAuthority("ROLE_ADMIN"));
	}
}
