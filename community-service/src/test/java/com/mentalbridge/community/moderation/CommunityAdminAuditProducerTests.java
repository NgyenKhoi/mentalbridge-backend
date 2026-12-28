package com.mentalbridge.community.moderation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentalbridge.community.moderation.CommunityModerationModels.Action;
import com.mentalbridge.community.moderation.CommunityModerationModels.CaseState;
import com.mentalbridge.community.moderation.CommunityModerationModels.CreateModerationActionRequest;
import com.mentalbridge.community.moderation.CommunityModerationModels.Priority;
import com.mentalbridge.community.moderation.CommunityModerationModels.TargetType;
import com.mentalbridge.community.notification.CommunityInteractionEventPublisher;
import com.mentalbridge.community.notification.CommunityInteractionFact;
import com.mentalbridge.community.notification.CommunityInteractionFact.InteractionKind;
import com.mentalbridge.community.shared.CommunityApiException;

class CommunityAdminAuditProducerTests {

	private static final Instant NOW = Instant.parse("2026-10-06T14:00:00Z");

	private JdbcClient jdbc;
	private CommunityModerationService service;
	private ObjectMapper objectMapper;
	private CommunityInteractionEventPublisher interactionEvents;
	private List<CommunityModerationService.Reporter> reporters = List.of();

	@BeforeEach
	void setUp() {
		jdbc = mock(JdbcClient.class);
		objectMapper = new ObjectMapper().findAndRegisterModules();
		interactionEvents = mock(CommunityInteractionEventPublisher.class);
		service = new CommunityModerationService(jdbc, Clock.fixed(NOW, ZoneOffset.UTC), objectMapper,
				mock(com.mentalbridge.community.chat.CommunityChatVisibility.class), interactionEvents,
				mock(com.mentalbridge.community.feed.CommunityChatProfiles.class),
				mock(com.mentalbridge.community.feed.CommunityPostService.class));
	}

	@Test
	void postRemovalProducesCommunityPostRemovedFact() throws Exception {
		var actor = UUID.randomUUID();
		var caseId = UUID.randomUUID();
		var postId = UUID.randomUUID();
		var authorProfileId = UUID.randomUUID();
		var authorAccountSubject = UUID.randomUUID();
		var correlationId = UUID.randomUUID();
		var idempotencyKey = UUID.randomUUID().toString();

		var outboxStmt = setupMocksForAction(actor, caseId, postId, authorProfileId, authorAccountSubject,
				TargetType.POST, idempotencyKey, "ACTIVE");

		service.act(actor, caseId, idempotencyKey, new CreateModerationActionRequest(Action.REMOVE, "HARASSMENT"), correlationId);

		var payloadCaptor = ArgumentCaptor.forClass(String.class);
		var dedupKeyCaptor = ArgumentCaptor.forClass(String.class);
		verify(outboxStmt).param(eq("payload"), payloadCaptor.capture());
		verify(outboxStmt).param(eq("dedupKey"), dedupKeyCaptor.capture());

		var actionId = ArgumentCaptor.forClass(Object.class);
		verify(jdbc.sql("insert into community_moderation_action")).param(eq("id"), actionId.capture());
		assertThat(dedupKeyCaptor.getValue()).isEqualTo("audit:moderation:" + actionId.getValue());

		JsonNode json = objectMapper.readTree(payloadCaptor.getValue());
		assertThat(json.path("eventId").asText()).isNotBlank();
		assertThat(json.path("eventType").asText()).isEqualTo("community.post.removed");
		assertThat(json.path("occurredAt").asText()).isEqualTo(NOW.toString());
		assertThat(json.path("producer").asText()).isEqualTo("community-service");
		assertThat(json.path("schemaVersion").asText()).isEqualTo("1.0");
		assertThat(json.path("sourceService").asText()).isEqualTo("COMMUNITY");
		assertThat(json.path("domain").asText()).isEqualTo("COMMUNITY_MODERATION");
		assertThat(json.path("actorId").asText()).isEqualTo(actor.toString());
		assertThat(json.path("actorType").asText()).isEqualTo("ADMIN");
		assertThat(json.path("action").asText()).isEqualTo("COMMUNITY_POST_REMOVED");
		assertThat(json.path("result").asText()).isEqualTo("SUCCEEDED");
		assertThat(json.path("reasonCode").asText()).isEqualTo("HARASSMENT");
		assertThat(json.path("correlationId").asText()).isEqualTo(correlationId.toString());
		assertThat(json.path("targetAccountId").asText()).isEqualTo(authorAccountSubject.toString());
		assertThat(json.path("targetIdentifier").asText()).isEqualTo("account:" + authorAccountSubject);

		// Verify privacy minimization (no sensitive payload or internal prefixes)
		assertThat(json.has("postBody")).isFalse();
		assertThat(json.has("evidenceContent")).isFalse();
		assertThat(json.has("rawJournal")).isFalse();
		assertThat(json.has("displayName")).isFalse();
		assertThat(json.has("email")).isFalse();
		assertThat(json.path("targetIdentifier").asText()).doesNotStartWith("post:");
	}

	@Test
	void postRemovalNotifiesTheAuthorWithoutActorEvenWithoutCorrelation() {
		var caseId = UUID.randomUUID();
		var postId = UUID.randomUUID();
		var authorAccountSubject = UUID.randomUUID();
		var idempotencyKey = UUID.randomUUID().toString();
		setupMocksForAction(UUID.randomUUID(), caseId, postId, UUID.randomUUID(), authorAccountSubject,
				TargetType.POST, idempotencyKey, "ACTIVE");

		service.act(UUID.randomUUID(), caseId, idempotencyKey, new CreateModerationActionRequest(Action.REMOVE, "HARASSMENT"));

		var fact = ArgumentCaptor.forClass(CommunityInteractionFact.class);
		verify(interactionEvents).publish(eq("MODERATION_REMOVED:" + postId + ":2"), fact.capture());
		assertThat(fact.getValue().interactionKind()).isEqualTo(InteractionKind.POST_REMOVED);
		assertThat(fact.getValue().actorCommunityProfileId()).isNull();
		assertThat(fact.getValue().targetOwnerRoutingReference()).isEqualTo(authorAccountSubject);
		assertThat(fact.getValue().targetId()).isEqualTo(postId);
		assertThat(fact.getValue().deepLink().postId()).isEqualTo(postId);
		assertThat(fact.getValue().occurredAt()).isEqualTo(NOW);
	}

	@Test
	void hidingOrRemovingAnAlreadyRemovedPostDoesNotNotifyTheAuthor() {
		var caseId = UUID.randomUUID();
		var hideKey = UUID.randomUUID().toString();
		setupMocksForAction(UUID.randomUUID(), caseId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
				TargetType.POST, hideKey, "ACTIVE");
		service.act(UUID.randomUUID(), caseId, hideKey, new CreateModerationActionRequest(Action.HIDE, "SPAM"));

		var removeKey = UUID.randomUUID().toString();
		setupMocksForAction(UUID.randomUUID(), caseId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
				TargetType.POST, removeKey, "MODERATION_REMOVED");
		service.act(UUID.randomUUID(), caseId, removeKey, new CreateModerationActionRequest(Action.REMOVE, "SPAM"));

		verify(interactionEvents, never()).publish(any(), any());
	}

	@Test
	void resolvingActionsNotifyEachReporterWithTheOutcomeOnly() {
		var postId = UUID.randomUUID();
		var first = new CommunityModerationService.Reporter(UUID.randomUUID(), UUID.randomUUID());
		var second = new CommunityModerationService.Reporter(UUID.randomUUID(), UUID.randomUUID());
		reporters = List.of(first, second);
		var key = UUID.randomUUID().toString();
		setupMocksForAction(UUID.randomUUID(), UUID.randomUUID(), postId, UUID.randomUUID(), UUID.randomUUID(),
				TargetType.POST, key, "ACTIVE");

		service.act(UUID.randomUUID(), UUID.randomUUID(), key, new CreateModerationActionRequest(Action.HIDE, "SPAM"));

		var fact = ArgumentCaptor.forClass(CommunityInteractionFact.class);
		verify(interactionEvents).publish(eq("REPORT_OUTCOME:" + first.reportId()), fact.capture());
		verify(interactionEvents).publish(eq("REPORT_OUTCOME:" + second.reportId()), fact.capture());
		assertThat(fact.getAllValues()).extracting(CommunityInteractionFact::targetOwnerRoutingReference)
				.containsExactly(first.subject(), second.subject());
		assertThat(fact.getAllValues()).allSatisfy(value -> {
			assertThat(value.interactionKind()).isEqualTo(InteractionKind.REPORT_ACTIONED);
			assertThat(value.actorCommunityProfileId()).isNull();
			assertThat(value.targetId()).isEqualTo(postId);
			assertThat(value.deepLink().postId()).isEqualTo(postId);
		});
	}

	@Test
	void noActionTellsReportersTheContentStaysAndRestoreTellsNobody() {
		var reporter = new CommunityModerationService.Reporter(UUID.randomUUID(), UUID.randomUUID());
		reporters = List.of(reporter);
		var dismissKey = UUID.randomUUID().toString();
		setupMocksForAction(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
				UUID.randomUUID(), TargetType.POST, dismissKey, "ACTIVE");
		service.act(UUID.randomUUID(), UUID.randomUUID(), dismissKey,
				new CreateModerationActionRequest(Action.NO_ACTION, "NO_VIOLATION"));

		var fact = ArgumentCaptor.forClass(CommunityInteractionFact.class);
		verify(interactionEvents).publish(eq("REPORT_OUTCOME:" + reporter.reportId()), fact.capture());
		assertThat(fact.getValue().interactionKind()).isEqualTo(InteractionKind.REPORT_DISMISSED);

		var restoreKey = UUID.randomUUID().toString();
		setupMocksForAction(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
				UUID.randomUUID(), TargetType.POST, restoreKey, "MODERATION_HIDDEN");
		service.act(UUID.randomUUID(), UUID.randomUUID(), restoreKey,
				new CreateModerationActionRequest(Action.RESTORE, "CONTENT_APPEAL_ACCEPTED"));
		verify(interactionEvents).publish(any(), any());
	}

	@Test
	void restrictAccessProducesCommunityUserSuspendedFact() throws Exception {
		var actor = UUID.randomUUID();
		var caseId = UUID.randomUUID();
		var postId = UUID.randomUUID();
		var authorProfileId = UUID.randomUUID();
		var authorAccountSubject = UUID.randomUUID();
		var correlationId = UUID.randomUUID();
		var idempotencyKey = UUID.randomUUID().toString();

		var outboxStmt = setupMocksForAction(actor, caseId, postId, authorProfileId, authorAccountSubject,
				TargetType.POST, idempotencyKey, "ACTIVE");

		service.act(actor, caseId, idempotencyKey, new CreateModerationActionRequest(Action.RESTRICT_COMMUNITY_ACCESS, "POLICY_VIOLATION"), correlationId);

		var payloadCaptor = ArgumentCaptor.forClass(String.class);
		verify(outboxStmt).param(eq("payload"), payloadCaptor.capture());

		JsonNode json = objectMapper.readTree(payloadCaptor.getValue());
		assertThat(json.path("eventType").asText()).isEqualTo("community.user.suspended");
		assertThat(json.path("action").asText()).isEqualTo("COMMUNITY_USER_SUSPENDED");
		assertThat(json.path("targetAccountId").asText()).isEqualTo(authorAccountSubject.toString());
		assertThat(json.path("targetIdentifier").asText()).isEqualTo("account:" + authorAccountSubject);
		assertThat(json.path("correlationId").asText()).isEqualTo(correlationId.toString());
	}

	@Test
	void noActionProducesModerationCaseResolvedFact() throws Exception {
		var actor = UUID.randomUUID();
		var caseId = UUID.randomUUID();
		var postId = UUID.randomUUID();
		var authorProfileId = UUID.randomUUID();
		var authorAccountSubject = UUID.randomUUID();
		var correlationId = UUID.randomUUID();
		var idempotencyKey = UUID.randomUUID().toString();

		var outboxStmt = setupMocksForAction(actor, caseId, postId, authorProfileId, authorAccountSubject,
				TargetType.POST, idempotencyKey, "ACTIVE");

		service.act(actor, caseId, idempotencyKey, new CreateModerationActionRequest(Action.NO_ACTION, "REVIEW_COMPLETED"), correlationId);

		var payloadCaptor = ArgumentCaptor.forClass(String.class);
		verify(outboxStmt).param(eq("payload"), payloadCaptor.capture());

		JsonNode json = objectMapper.readTree(payloadCaptor.getValue());
		assertThat(json.path("eventType").asText()).isEqualTo("community.moderation.case-resolved");
		assertThat(json.path("action").asText()).isEqualTo("MODERATION_CASE_RESOLVED");
		assertThat(json.path("correlationId").asText()).isEqualTo(correlationId.toString());
		assertThat(json.path("targetAccountId").asText()).isEqualTo(authorAccountSubject.toString());
		assertThat(json.path("targetIdentifier").asText()).isEqualTo("account:" + authorAccountSubject);
	}

	@Test
	void hideActionProducesModerationActionAppliedFact() throws Exception {
		var actor = UUID.randomUUID();
		var caseId = UUID.randomUUID();
		var postId = UUID.randomUUID();
		var authorProfileId = UUID.randomUUID();
		var authorAccountSubject = UUID.randomUUID();
		var correlationId = UUID.randomUUID();
		var idempotencyKey = UUID.randomUUID().toString();

		var outboxStmt = setupMocksForAction(actor, caseId, postId, authorProfileId, authorAccountSubject,
				TargetType.POST, idempotencyKey, "ACTIVE");

		service.act(actor, caseId, idempotencyKey, new CreateModerationActionRequest(Action.HIDE, "SPAM"), correlationId);

		var payloadCaptor = ArgumentCaptor.forClass(String.class);
		verify(outboxStmt).param(eq("payload"), payloadCaptor.capture());

		JsonNode json = objectMapper.readTree(payloadCaptor.getValue());
		assertThat(json.path("eventType").asText()).isEqualTo("community.moderation.action-applied");
		assertThat(json.path("action").asText()).isEqualTo("MODERATION_ACTION_APPLIED");
		assertThat(json.path("reasonCode").asText()).isEqualTo("SPAM");
		assertThat(json.path("correlationId").asText()).isEqualTo(correlationId.toString());
		assertThat(json.path("targetAccountId").asText()).isEqualTo(authorAccountSubject.toString());
		assertThat(json.path("targetIdentifier").asText()).isEqualTo("account:" + authorAccountSubject);
	}

	@ParameterizedTest
	@CsvSource({ "POST,HIDE", "POST,REMOVE", "COMMENT,HIDE", "COMMENT,REMOVE" })
	void moderatingOwnerDeletedContentKeepsItDeletedAndIsStillAudited(TargetType type, Action action) {
		var caseId = UUID.randomUUID();
		var key = UUID.randomUUID().toString();
		var outboxStmt = setupMocksForAction(UUID.randomUUID(), caseId, UUID.randomUUID(), UUID.randomUUID(),
				UUID.randomUUID(), type, key, "OWNER_DELETED");

		service.act(UUID.randomUUID(), caseId, key, new CreateModerationActionRequest(action, "SPAM"),
				UUID.randomUUID());

		verify(jdbc, never()).sql(contains("set state = :state"));
		var actionInsert = jdbc.sql("insert into community_moderation_action");
		verify(actionInsert).param("prior", "OWNER_DELETED");
		verify(actionInsert).param("result", "OWNER_DELETED");
		verify(outboxStmt).update();
	}

	@ParameterizedTest
	@CsvSource({ "POST", "COMMENT" })
	void restoringOwnerDeletedContentIsRejectedAndKeepsItDeleted(TargetType type) {
		var caseId = UUID.randomUUID();
		var key = UUID.randomUUID().toString();
		var outboxStmt = setupMocksForAction(UUID.randomUUID(), caseId, UUID.randomUUID(), UUID.randomUUID(),
				UUID.randomUUID(), type, key, "OWNER_DELETED");

		assertThatThrownBy(() -> service.act(UUID.randomUUID(), caseId, key,
				new CreateModerationActionRequest(Action.RESTORE, "NO_VIOLATION"), UUID.randomUUID()))
				.isInstanceOf(CommunityApiException.class).hasMessage("Only moderated content can be restored");

		verify(jdbc, never()).sql(contains("set state = :state"));
		verify(outboxStmt, never()).update();
	}

	@Test
	void repeatedDecisionsOnAnUnchangedTargetEachKeepTheirOwnAuditKey() {
		var caseId = UUID.randomUUID();
		var postId = UUID.randomUUID();
		var auditKeys = new ArrayList<String>();
		for (var attempt = 0; attempt < 2; attempt++) {
			var key = UUID.randomUUID().toString();
			var outboxStmt = setupMocksForAction(UUID.randomUUID(), caseId, postId, UUID.randomUUID(),
					UUID.randomUUID(), TargetType.POST, key, "ACTIVE");
			service.act(UUID.randomUUID(), caseId, key,
					new CreateModerationActionRequest(Action.NO_ACTION, "NO_VIOLATION"), UUID.randomUUID());
			var dedupKey = ArgumentCaptor.forClass(String.class);
			verify(outboxStmt).param(eq("dedupKey"), dedupKey.capture());
			auditKeys.add(dedupKey.getValue());
		}
		assertThat(auditKeys).doesNotHaveDuplicates();
	}

	@Test
	void idempotentReplayDoesNotProduceDuplicateAuditEvent() {
		var actor = UUID.randomUUID();
		var caseId = UUID.randomUUID();
		var idempotencyKey = UUID.randomUUID().toString();

		var replayStmt = mock(JdbcClient.StatementSpec.class);
		var replayQuery = mock(JdbcClient.MappedQuerySpec.class);
		when(jdbc.sql(contains("select request_fingerprint, case_id from community_moderation_action")))
				.thenReturn(replayStmt);
		when(replayStmt.param(any(String.class), any())).thenReturn(replayStmt);
		when(replayStmt.query(any(RowMapper.class))).thenReturn(replayQuery);

		String fingerprint = service.fingerprint(caseId.toString(), "REMOVE", "HARASSMENT");
		when(replayQuery.optional()).thenReturn(Optional.of(new CommunityModerationService.Replay(fingerprint, caseId)));

		var detailStmt = mock(JdbcClient.StatementSpec.class);
		var detailQuery = mock(JdbcClient.MappedQuerySpec.class);
		when(jdbc.sql(contains("select * from community_moderation_case where id = :id")))
				.thenReturn(detailStmt);
		when(detailStmt.param(any(String.class), any())).thenReturn(detailStmt);
		when(detailStmt.query(any(RowMapper.class))).thenReturn(detailQuery);
		when(detailQuery.optional()).thenReturn(Optional.of(new CommunityModerationService.CaseRow(
				caseId, TargetType.POST, UUID.randomUUID(), CaseState.RESOLVED, Priority.NORMAL, "evidence", "ACTIVE", 1L, NOW, NOW, 1L)));

		var reportStmt = mock(JdbcClient.StatementSpec.class);
		var reportQuery = mock(JdbcClient.MappedQuerySpec.class);
		when(jdbc.sql(contains("select distinct reason from community_report")))
				.thenReturn(reportStmt);
		when(reportStmt.param(any(String.class), any())).thenReturn(reportStmt);
		when(reportStmt.query(String.class)).thenReturn(reportQuery);
		when(reportQuery.list()).thenReturn(List.of());

		var contextStmt = mock(JdbcClient.StatementSpec.class);
		var contextQuery = mock(JdbcClient.MappedQuerySpec.class);
		when(jdbc.sql(contains("select details from community_report")))
				.thenReturn(contextStmt);
		when(contextStmt.param(any(String.class), any())).thenReturn(contextStmt);
		when(contextStmt.query(String.class)).thenReturn(contextQuery);
		when(contextQuery.list()).thenReturn(List.of());

		var actionStmt = mock(JdbcClient.StatementSpec.class);
		var actionQuery = mock(JdbcClient.MappedQuerySpec.class);
		when(jdbc.sql(contains("select * from community_moderation_action where case_id = :id")))
				.thenReturn(actionStmt);
		when(actionStmt.param(any(String.class), any())).thenReturn(actionStmt);
		when(actionStmt.query(any(RowMapper.class))).thenReturn(actionQuery);
		when(actionQuery.list()).thenReturn(List.of());

		service.act(actor, caseId, idempotencyKey, new CreateModerationActionRequest(Action.REMOVE, "HARASSMENT"), UUID.randomUUID());

		verify(jdbc, never()).sql(contains("insert into community_interaction_outbox"));
	}

	@Test
	void invalidReasonCodeThrowsAndDoesNotEmit() {
		var actor = UUID.randomUUID();
		var caseId = UUID.randomUUID();

		assertThatThrownBy(() -> service.act(actor, caseId, UUID.randomUUID().toString(),
				new CreateModerationActionRequest(Action.REMOVE, "invalid reason with spaces!"), UUID.randomUUID()))
				.isInstanceOf(CommunityApiException.class);

		verify(jdbc, never()).sql(contains("insert into community_interaction_outbox"));
	}

	@SuppressWarnings("unchecked")
	private JdbcClient.StatementSpec setupMocksForAction(
			UUID actor, UUID caseId, UUID postId, UUID authorProfileId, UUID authorAccountSubject,
			TargetType targetType, String idempotencyKey, String state) {

		// 1. Replay lookup -> empty
		var replayStmt = mock(JdbcClient.StatementSpec.class);
		var replayQuery = mock(JdbcClient.MappedQuerySpec.class);
		when(jdbc.sql(contains("select request_fingerprint, case_id from community_moderation_action")))
				.thenReturn(replayStmt);
		when(replayStmt.param(any(String.class), any())).thenReturn(replayStmt);
		when(replayStmt.query(any(RowMapper.class))).thenReturn(replayQuery);
		when(replayQuery.optional()).thenReturn(Optional.empty());

		// 2. Case target lookup -> returns Target(type, targetId, authorProfileId)
		var targetStmt = mock(JdbcClient.StatementSpec.class);
		var targetQuery = mock(JdbcClient.MappedQuerySpec.class);
		when(jdbc.sql(contains("from community_moderation_case where id = :id for update")))
				.thenReturn(targetStmt);
		when(targetStmt.param(any(String.class), any())).thenReturn(targetStmt);
		when(targetStmt.query(any(RowMapper.class))).thenReturn(targetQuery);
		when(targetQuery.optional()).thenReturn(Optional.of(new CommunityModerationService.Target(targetType, postId, authorProfileId)));

		// 3. Snapshot / currentTarget lookup
		var postStmt = mock(JdbcClient.StatementSpec.class);
		var postQuery = mock(JdbcClient.MappedQuerySpec.class);
		when(jdbc.sql(contains("from community_post where id = :id"))).thenReturn(postStmt);
		when(postStmt.param(any(String.class), any())).thenReturn(postStmt);
		when(postStmt.query(any(RowMapper.class))).thenReturn(postQuery);
		when(postQuery.optional()).thenReturn(Optional.of(new CommunityModerationService.Snapshot("Sample content", state, 1L, authorProfileId, null)));

		var commentStmt = mock(JdbcClient.StatementSpec.class);
		var commentQuery = mock(JdbcClient.MappedQuerySpec.class);
		when(jdbc.sql(contains("from community_comment where id = :id"))).thenReturn(commentStmt);
		when(commentStmt.param(any(String.class), any())).thenReturn(commentStmt);
		when(commentStmt.query(any(RowMapper.class))).thenReturn(commentQuery);
		when(commentQuery.optional()).thenReturn(Optional.of(new CommunityModerationService.Snapshot("Sample content", state, 1L, authorProfileId, null)));
		var commentPostQuery = mock(JdbcClient.MappedQuerySpec.class);
		when(commentStmt.query(UUID.class)).thenReturn(commentPostQuery);
		when(commentPostQuery.single()).thenReturn(UUID.randomUUID());

		// 4. Mutation updates/inserts
		var updateStmt = mock(JdbcClient.StatementSpec.class);
		when(updateStmt.param(any(String.class), any())).thenReturn(updateStmt);
		when(updateStmt.update()).thenReturn(1);
		when(jdbc.sql(contains("update community_post"))).thenReturn(updateStmt);
		when(jdbc.sql(contains("update community_comment"))).thenReturn(updateStmt);
		when(jdbc.sql(contains("insert into community_comment_revision"))).thenReturn(updateStmt);
		var actionInsertStmt = mock(JdbcClient.StatementSpec.class);
		when(actionInsertStmt.param(any(String.class), any())).thenReturn(actionInsertStmt);
		when(jdbc.sql(contains("insert into community_moderation_action"))).thenReturn(actionInsertStmt);
		when(jdbc.sql(contains("update community_moderation_case set state = 'RESOLVED'"))).thenReturn(updateStmt);

		var accessRestrictionStmt = mock(JdbcClient.StatementSpec.class);
		when(jdbc.sql(contains("insert into community_access_restriction"))).thenReturn(accessRestrictionStmt);
		when(accessRestrictionStmt.param(any(String.class), any())).thenReturn(accessRestrictionStmt);
		when(accessRestrictionStmt.update()).thenReturn(1);

		// 5. Account subject lookup from community_profile
		var profileStmt = mock(JdbcClient.StatementSpec.class);
		var profileQuery = mock(JdbcClient.MappedQuerySpec.class);
		when(jdbc.sql(contains("select account_subject from community_profile where id = :profileId")))
				.thenReturn(profileStmt);
		when(profileStmt.param(any(String.class), any())).thenReturn(profileStmt);
		when(profileStmt.query(UUID.class)).thenReturn(profileQuery);
		when(profileQuery.optional()).thenReturn(Optional.ofNullable(authorAccountSubject));

		var reportersStmt = mock(JdbcClient.StatementSpec.class);
		var reportersQuery = mock(JdbcClient.MappedQuerySpec.class);
		when(jdbc.sql(contains("select report.id, profile.account_subject from community_report"))).thenReturn(reportersStmt);
		when(reportersStmt.param(any(String.class), any())).thenReturn(reportersStmt);
		when(reportersStmt.query(any(RowMapper.class))).thenReturn(reportersQuery);
		when(reportersQuery.list()).thenReturn(reporters);

		// 6. Outbox insert
		var outboxStmt = mock(JdbcClient.StatementSpec.class);
		when(jdbc.sql(contains("insert into community_interaction_outbox"))).thenReturn(outboxStmt);
		when(outboxStmt.param(any(String.class), any())).thenReturn(outboxStmt);
		when(outboxStmt.update()).thenReturn(1);

		// 7. Final get(caseId) queries
		var getCaseStmt = mock(JdbcClient.StatementSpec.class);
		var getCaseQuery = mock(JdbcClient.MappedQuerySpec.class);
		when(jdbc.sql(contains("select * from community_moderation_case where id = :id"))).thenReturn(getCaseStmt);
		when(getCaseStmt.param(any(String.class), any())).thenReturn(getCaseStmt);
		when(getCaseStmt.query(any(RowMapper.class))).thenReturn(getCaseQuery);
		when(getCaseQuery.optional()).thenReturn(Optional.of(new CommunityModerationService.CaseRow(
				caseId, targetType, postId, CaseState.RESOLVED, Priority.NORMAL, "evidence", state, 1L, NOW, NOW, 1L)));

		var reportStmt = mock(JdbcClient.StatementSpec.class);
		var reportQuery = mock(JdbcClient.MappedQuerySpec.class);
		when(jdbc.sql(contains("select distinct reason from community_report"))).thenReturn(reportStmt);
		when(reportStmt.param(any(String.class), any())).thenReturn(reportStmt);
		when(reportStmt.query(String.class)).thenReturn(reportQuery);
		when(reportQuery.list()).thenReturn(List.of());

		var detailsStmt = mock(JdbcClient.StatementSpec.class);
		var detailsQuery = mock(JdbcClient.MappedQuerySpec.class);
		when(jdbc.sql(contains("select details from community_report"))).thenReturn(detailsStmt);
		when(detailsStmt.param(any(String.class), any())).thenReturn(detailsStmt);
		when(detailsStmt.query(String.class)).thenReturn(detailsQuery);
		when(detailsQuery.list()).thenReturn(List.of());

		var actionStmt = mock(JdbcClient.StatementSpec.class);
		var actionQuery = mock(JdbcClient.MappedQuerySpec.class);
		when(jdbc.sql(contains("select * from community_moderation_action where case_id = :id"))).thenReturn(actionStmt);
		when(actionStmt.param(any(String.class), any())).thenReturn(actionStmt);
		when(actionStmt.query(any(RowMapper.class))).thenReturn(actionQuery);
		when(actionQuery.list()).thenReturn(List.of());

		return outboxStmt;
	}
}
