package com.mentalbridge.community.chat;

import static org.assertj.core.api.Assertions.assertThat;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.parser.OpenAPIV3Parser;
import io.swagger.v3.parser.core.models.ParseOptions;
import org.junit.jupiter.api.Test;

class CommunityChatContractTests {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    @Test
    void activeProviderSubsetMatchesTheAcceptedContractWithoutClaimingDownstreamRoutes() throws Exception {
        var active = Path.of("..", "contracts", "openapi", "community-chat-v1.json");
        var baseline = Path.of("..", "contracts", "proposals", "community-chat-v1.openapi.json");
        var options = new ParseOptions(); options.setResolve(true); options.setResolveFully(true);
        var parsed = new OpenAPIV3Parser().readLocation(active.toAbsolutePath().toUri().toString(), null, options);
        assertThat(parsed.getMessages()).isEmpty();
        var source = mapper.readTree(Files.readString(baseline));
        var delivered = mapper.readTree(Files.readString(active));
        var additive = Set.of("Message", "Peer", "NotificationAuthorization");
        source.path("components").fields().forEachRemaining(section -> section.getValue().fields().forEachRemaining(component -> {
            if (!section.getKey().equals("schemas") || !additive.contains(component.getKey()))
                assertThat(delivered.path("components").path(section.getKey()).path(component.getKey())).isEqualTo(component.getValue());
        }));
        var basePeer = source.at("/components/schemas/Peer/oneOf/0/properties");
        var peer = delivered.at("/components/schemas/Peer/oneOf/0/properties");
        basePeer.fieldNames().forEachRemaining(name -> assertThat(peer.path(name)).isEqualTo(basePeer.path(name)));
        assertThat(peer.has("avatarPreset") && peer.has("avatarImage")).isTrue();
        assertThat(delivered.at("/components/schemas/Peer/oneOf/0/required"))
                .isEqualTo(source.at("/components/schemas/Peer/oneOf/0/required"));
        assertThat(delivered.at("/components/schemas/NotificationAuthorization/properties/kind/enum").toString())
                .isEqualTo("[\"MESSAGE_RECEIVED\",\"DIRECT_REQUESTED\",\"GROUP_INVITED\",\"GROUP_INVITATION_ACCEPTED\"]");
        assertThat(parsed.getOpenAPI().getPaths().keySet()).containsExactlyInAnyOrder(
                "/internal/v1/community/chat/session-authorizations", "/internal/v1/community/chat/realtime-authorizations",
                "/internal/v1/community/chat/message-projections", "/internal/v1/community/chat/replay-projections",
                "/internal/v1/community/chat/notification-authorizations",
                "/internal/v1/community/chat/presence-projections",
                "/api/v1/community/chat/reports",
                "/api/v1/community/chat/privacy", "/api/v1/community/chat/direct-conversations",
                "/api/v1/community/chat/requests", "/api/v1/community/chat/requests/{requestId}/decision",
                "/api/v1/community/chat/conversations", "/api/v1/community/chat/conversations/{conversationId}",
                "/api/v1/community/chat/conversations/{conversationId}/messages",
                "/api/v1/community/chat/conversations/{conversationId}/messages/{messageId}",
                "/api/v1/community/chat/conversations/{conversationId}/read-cursor",
                "/api/v1/community/chat/groups", "/api/v1/community/chat/groups/{conversationId}",
                "/api/v1/community/chat/groups/{conversationId}/members", "/api/v1/community/chat/groups/{conversationId}/invitations",
                "/api/v1/community/chat/invitations", "/api/v1/community/chat/invitations/{invitationId}/decision",
                "/api/v1/community/chat/groups/{conversationId}/members/{communityProfileId}/role",
                "/api/v1/community/chat/groups/{conversationId}/members/{communityProfileId}", "/api/v1/community/chat/groups/{conversationId}/ownership");
        parsed.getOpenAPI().getPaths().forEach((path, item) -> {
            assertThat(item.getExtensions().get("x-mentalbridge-status")).isEqualTo("implemented");
            item.readOperationsMap().forEach((method, operation) -> {
                if (path.startsWith("/internal/")) {
                    assertThat(operation.getSecurity()).noneSatisfy(auth -> assertThat(auth).containsKey("BearerAuth"));
                    assertThat(operation.getSecurity()).isNotEmpty();
                    assertThat(operation.getResponses().keySet()).contains("200", "401", "403", "404", "503");
                    return;
                }
                assertThat(operation.getSecurity()).anySatisfy(auth -> assertThat(auth).containsKey("BearerAuth"));
                if (!source.path("paths").has(path)) return;
                if (!source.path("paths").path(path).has(method.name().toLowerCase())) return;
                var expected = source.path("paths").path(path).path(method.name().toLowerCase()).deepCopy();
                var parameters = mapper.createArrayNode();
                for (var parameter : expected.path("parameters")) {
                    parameters.add(parameter.has("$ref") ? source.path("components").path("parameters")
                            .path(parameter.path("$ref").asText().substring("#/components/parameters/".length())) : parameter);
                }
                ((com.fasterxml.jackson.databind.node.ObjectNode) expected).set("parameters", parameters);
                assertThat(delivered.path("paths").path(path).path(method.name().toLowerCase())).isEqualTo(expected);
            });
        });
    }
    @Test
    void serializedDirectResultsContainOnlyTheExactActiveOrPendingVariant() {
        var id = java.util.UUID.randomUUID();
        var active = mapper.valueToTree(ChatModels.DirectResult.active(id));
        var pending = mapper.valueToTree(ChatModels.DirectResult.pending(id));
        assertThat(active.size()).isEqualTo(2);
        assertThat(active.has("conversationId")).isTrue();
        assertThat(active.has("requestId")).isFalse();
        assertThat(pending.size()).isEqualTo(2);
        assertThat(pending.has("requestId")).isTrue();
        assertThat(pending.has("conversationId")).isFalse();
    }
    @Test
    void promotedFactsPreserveTheAcceptedClosedContract() throws Exception {
        var baseline = mapper.readTree(Files.readString(Path.of("..", "contracts", "proposals", "community-chat-fact-v1.schema.json")));
        var active = mapper.readTree(Files.readString(Path.of("..", "contracts", "events", "community", "community-chat-fact-v1.schema.json")));
        assertThat(active.path("oneOf").size()).isEqualTo(baseline.path("oneOf").size() + 4);
        for (var variant : baseline.path("oneOf"))
            assertThat(java.util.stream.StreamSupport.stream(active.path("oneOf").spliterator(), false)
                    .anyMatch(variant::equals)).isTrue();
        assertThat(active.path("oneOf").findValuesAsText("const")).contains("MESSAGE_RETRACTED", "CONVERSATION_CLEARED", "GROUP_INVITATION_ACCEPTED");
        var examples = mapper.readTree(Files.readString(Path.of("..", "contracts", "proposals", "community-chat-v1.examples.json")));
        for (var fact : examples.path("facts")) {
            assertThat(ChatWireContracts.validFact(fact.toString())).isTrue();
            var forged = fact.deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode) forged.path("payload")).put("content", "private synthetic text");
            assertThat(ChatWireContracts.validFact(forged.toString())).isFalse();
        }
    }
}
