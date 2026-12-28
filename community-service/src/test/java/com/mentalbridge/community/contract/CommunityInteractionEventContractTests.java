package com.mentalbridge.community.contract;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.mentalbridge.community.notification.CommunityInteractionFact;
import com.mentalbridge.community.notification.CommunityInteractionFact.InteractionKind;
import com.mentalbridge.community.notification.CommunityInteractionFact.TargetType;
import com.networknt.schema.InputFormat;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.dialect.Dialects;
import org.junit.jupiter.api.Test;

class CommunityInteractionEventContractTests {

	private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();

	@Test
	void interactionSchemaFreezesTheMinimizedVersionOneBoundary() throws Exception {
		var path = Path.of("..", "contracts", "events", "community",
				"community-interaction-v1.schema.json").toAbsolutePath();
		var schema = objectMapper.readTree(path.toFile());
		var properties = schema.path("properties");

		assertThat(schema.path("$schema").asText()).isEqualTo("https://json-schema.org/draft/2020-12/schema");
		assertThat(schema.path("additionalProperties").asBoolean()).isFalse();
		assertThat(schema.path("required")).hasSize(8);
		assertThat(schema.path("else").path("required")).extracting(node -> node.asText())
				.containsExactly("actorCommunityProfileId");
		assertThat(schema.path("if").path("properties").path("interactionKind").path("enum")).extracting(node -> node.asText())
				.containsExactly("POST_REMOVED", "REPORT_RECEIVED", "REPORT_ACTIONED", "REPORT_DISMISSED");
		assertThat(schema.path("then").path("if").path("properties").path("interactionKind").path("const").asText())
				.isEqualTo("POST_REMOVED");
		assertThat(properties.propertyStream().map(java.util.Map.Entry::getKey).toList()).containsExactlyInAnyOrder(
				"eventId", "schemaVersion", "actorCommunityProfileId", "targetOwnerRoutingReference",
				"targetType", "targetId", "interactionKind", "occurredAt", "deepLink");
		assertThat(properties.path("schemaVersion").path("const").asText()).isEqualTo("1.0");
		assertThat(properties.path("targetType").path("enum")).extracting(node -> node.asText())
				.containsExactlyInAnyOrder("POST", "COMMENT");
		assertThat(properties.path("interactionKind").path("enum")).extracting(node -> node.asText())
				.containsExactlyInAnyOrder("COMMENT", "REPLY", "SUPPORT", "RELATE", "THANK_YOU", "LIKE", "EMPATHY", "CHEER", "GROWTH",
						"POST_REMOVED", "REPORT_RECEIVED", "REPORT_ACTIONED", "REPORT_DISMISSED");
		assertThat(properties.path("deepLink").path("additionalProperties").asBoolean()).isFalse();
		assertThat(properties.path("deepLink").path("properties").propertyStream()
				.map(java.util.Map.Entry::getKey).collect(java.util.stream.Collectors.toSet()))
				.isEqualTo(Set.of("kind", "postId"));
		assertThat(schema.toString()).doesNotContain("content", "media", "email", "displayName", "assessment",
				"journal", "supportPlan", "aiAnalysis");
	}

	@Test
	void runtimeFactSerializesWithExactlyTheFrozenContractFields() {
		var actorProfileId = UUID.fromString("00000000-0000-0000-0000-000000000101");
		var ownerRoutingReference = UUID.fromString("00000000-0000-0000-0000-000000000102");
		var postId = UUID.fromString("00000000-0000-0000-0000-000000000103");
		var fact = CommunityInteractionFact.create(actorProfileId, ownerRoutingReference, TargetType.POST, postId,
				InteractionKind.SUPPORT, postId, Instant.parse("2026-10-03T10:15:30Z"));

		var payload = objectMapper.valueToTree(fact);

		assertThat(payload.propertyStream().map(java.util.Map.Entry::getKey).toList()).containsExactlyInAnyOrder(
				"eventId", "schemaVersion", "actorCommunityProfileId", "targetOwnerRoutingReference",
				"targetType", "targetId", "interactionKind", "occurredAt", "deepLink");
		assertThat(payload.path("schemaVersion").asText()).isEqualTo("1.0");
		assertThat(payload.path("deepLink").propertyStream().map(java.util.Map.Entry::getKey).toList())
				.containsExactlyInAnyOrder("kind", "postId");
		assertThat(payload.toString()).doesNotContain("content", "media", "email", "displayName", "assessment",
				"journal", "supportPlan", "aiAnalysis");
	}

	@Test
	void commentReactionFactMatchesTheCommentReactionSchema() throws Exception {
		var fact = CommunityInteractionFact.create(UUID.fromString("00000000-0000-0000-0000-000000000101"),
				UUID.fromString("00000000-0000-0000-0000-000000000102"), TargetType.COMMENT,
				UUID.fromString("00000000-0000-0000-0000-000000000105"), InteractionKind.LIKE,
				UUID.fromString("00000000-0000-0000-0000-000000000103"), Instant.parse("2026-12-28T10:15:30Z"));
		var schema = Files.readString(Path.of("..", "contracts", "events", "community",
				"community-comment-reaction-v1.schema.json"));

		// Spring Boot's injected mapper writes Instant as ISO-8601 text.
		JsonNode wire = objectMapper.copy().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).valueToTree(fact);
		var errors = SchemaRegistry.withDialect(Dialects.getDraft202012()).getSchema(schema, InputFormat.JSON)
				.validate(wire,
						context -> context.executionConfig(configuration -> configuration.formatAssertionsEnabled(true)));

		assertThat(errors).isEmpty();
	}

	@Test
	void postRemovedFactOmitsTheMemberActor() {
		var ownerRoutingReference = UUID.fromString("00000000-0000-0000-0000-000000000102");
		var postId = UUID.fromString("00000000-0000-0000-0000-000000000103");
		var payload = objectMapper.valueToTree(CommunityInteractionFact.postRemoved(ownerRoutingReference, postId,
				Instant.parse("2026-12-19T10:15:30Z")));

		assertThat(payload.propertyStream().map(java.util.Map.Entry::getKey).toList()).containsExactlyInAnyOrder(
				"eventId", "schemaVersion", "targetOwnerRoutingReference", "targetType", "targetId",
				"interactionKind", "occurredAt", "deepLink");
		assertThat(payload.path("interactionKind").asText()).isEqualTo("POST_REMOVED");
		assertThat(payload.path("targetType").asText()).isEqualTo("POST");
		assertThat(payload.path("targetId").asText()).isEqualTo(postId.toString());
	}

	@Test
	void reportNoticeAddressesTheReporterWithoutActorAndDeepLinksTheCommentPost() {
		var reporter = UUID.fromString("00000000-0000-0000-0000-000000000104");
		var commentId = UUID.fromString("00000000-0000-0000-0000-000000000105");
		var postId = UUID.fromString("00000000-0000-0000-0000-000000000103");
		var payload = objectMapper.valueToTree(CommunityInteractionFact.reportNotice(reporter, TargetType.COMMENT,
				commentId, InteractionKind.REPORT_RECEIVED, postId, Instant.parse("2026-12-20T10:15:30Z")));

		assertThat(payload.has("actorCommunityProfileId")).isFalse();
		assertThat(payload.path("targetOwnerRoutingReference").asText()).isEqualTo(reporter.toString());
		assertThat(payload.path("targetType").asText()).isEqualTo("COMMENT");
		assertThat(payload.path("targetId").asText()).isEqualTo(commentId.toString());
		assertThat(payload.path("deepLink").path("postId").asText()).isEqualTo(postId.toString());
	}
}
