package com.mentalbridge.community.contract;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import io.swagger.v3.parser.OpenAPIV3Parser;
import io.swagger.v3.parser.core.models.ParseOptions;
import org.junit.jupiter.api.Test;

class CommunityOpenApiContractTests {

	private static final Set<String> IMPLEMENTED = Set.of(
			"GET /api/v1/community/comments/{commentId}/reaction", "PUT /api/v1/community/comments/{commentId}/reaction", "DELETE /api/v1/community/comments/{commentId}/reaction",
			"POST /internal/v1/community/chat/notification-authorizations",
			"POST /internal/v1/community/chat/presence-projections",
			"POST /internal/v1/community/chat/session-authorizations", "POST /internal/v1/community/chat/realtime-authorizations",
			"POST /internal/v1/community/chat/message-projections", "POST /internal/v1/community/chat/replay-projections",
			"POST /api/v1/community/chat/reports",
			"POST /api/v1/community/chat/groups",
			"DELETE /api/v1/community/chat/groups/{conversationId}",
			"GET /api/v1/community/chat/groups/{conversationId}/members",
			"POST /api/v1/community/chat/groups/{conversationId}/invitations",
			"GET /api/v1/community/chat/invitations",
			"POST /api/v1/community/chat/invitations/{invitationId}/decision",
			"PUT /api/v1/community/chat/groups/{conversationId}/members/{communityProfileId}/role",
			"DELETE /api/v1/community/chat/groups/{conversationId}/members/{communityProfileId}",
			"POST /api/v1/community/chat/groups/{conversationId}/ownership",
			"GET /api/v1/community/chat/conversations/{conversationId}/messages",
			"POST /api/v1/community/chat/conversations/{conversationId}/messages",
			"DELETE /api/v1/community/chat/conversations/{conversationId}",
			"DELETE /api/v1/community/chat/conversations/{conversationId}/messages/{messageId}",
			"PUT /api/v1/community/chat/conversations/{conversationId}/read-cursor",
			"GET /api/v1/community/chat/privacy", "PUT /api/v1/community/chat/privacy",
			"POST /api/v1/community/chat/direct-conversations", "GET /api/v1/community/chat/requests",
			"POST /api/v1/community/chat/requests/{requestId}/decision",
			"GET /api/v1/community/chat/conversations", "GET /api/v1/community/chat/conversations/{conversationId}",
			"GET /api/v1/community/feed",
			"GET /api/v1/community/reels",
			"GET /api/v1/community/saved-posts",
			"POST /api/v1/community/posts",
			"GET /api/v1/community/posts/{postId}",
			"PATCH /api/v1/community/posts/{postId}",
			"DELETE /api/v1/community/posts/{postId}",
			"POST /api/v1/community/media/upload-intents",
			"POST /api/v1/community/media/{mediaId}/finalize",
			"DELETE /api/v1/community/media/{mediaId}",
			"GET /api/v1/community/posts/{postId}/comments",
			"POST /api/v1/community/posts/{postId}/comments",
			"PATCH /api/v1/community/comments/{commentId}",
			"DELETE /api/v1/community/comments/{commentId}",
			"GET /api/v1/community/posts/{postId}/reactions",
			"PUT /api/v1/community/posts/{postId}/reaction",
			"DELETE /api/v1/community/posts/{postId}/reaction",
			"PUT /api/v1/community/posts/{postId}/bookmark",
			"DELETE /api/v1/community/posts/{postId}/bookmark",
			"POST /api/v1/community/reports",
			"PUT /api/v1/community/hidden-content/{targetType}/{targetId}",
			"DELETE /api/v1/community/hidden-content/{targetType}/{targetId}",
			"PUT /api/v1/community/blocks/{communityProfileId}",
			"DELETE /api/v1/community/blocks/{communityProfileId}",
			"GET /api/v1/community/profile",
			"PUT /api/v1/community/profile",
			"PUT /api/v1/community/profile/avatar",
			"GET /api/v1/community/avatars",
			"GET /api/v1/community/topics",
			"GET /api/v1/community/admin/moderation-cases",
			"GET /api/v1/community/admin/moderation-cases/{caseId}",
			"POST /api/v1/community/admin/moderation-cases/{caseId}/actions",
			"GET /api/v1/community/admin/operations/summary",
			"GET /api/v1/community/circles",
			"POST /api/v1/community/circles",
			"GET /api/v1/community/circles/{circleId}",
			"DELETE /api/v1/community/circles/{circleId}",
			"POST /api/v1/community/circles/{circleId}/invitations",
			"POST /api/v1/community/circles/{circleId}/decision",
			"DELETE /api/v1/community/circles/{circleId}/members/{profileId}",
			"GET /api/v1/community/circles/{circleId}/posts",
			"POST /api/v1/community/circles/{circleId}/posts",
			"DELETE /api/v1/community/circles/{circleId}/posts/{entryId}",
			"GET /api/v1/community/circles/{circleId}/posts/{entryId}/comments",
			"POST /api/v1/community/circles/{circleId}/posts/{entryId}/comments",
			"DELETE /api/v1/community/circles/{circleId}/comments/{entryId}",
			"GET /api/v1/community/chat/friends",
			"PUT /api/v1/community/chat/friends/{profileId}",
			"POST /api/v1/community/chat/friendships/{friendshipId}/accept",
			"DELETE /api/v1/community/chat/friendships/{friendshipId}",
			"GET /api/v1/community/members",
			"GET /api/v1/community/members/{profileId}");

	private static final Set<String> ALL_OPERATIONS = Set.of(
			"GET /api/v1/community/comments/{commentId}/reaction", "PUT /api/v1/community/comments/{commentId}/reaction", "DELETE /api/v1/community/comments/{commentId}/reaction",
			"POST /internal/v1/community/chat/notification-authorizations",
			"POST /internal/v1/community/chat/presence-projections",
			"POST /internal/v1/community/chat/session-authorizations", "POST /internal/v1/community/chat/realtime-authorizations",
			"POST /internal/v1/community/chat/message-projections", "POST /internal/v1/community/chat/replay-projections",
			"POST /api/v1/community/chat/reports",
			"POST /api/v1/community/chat/groups",
			"DELETE /api/v1/community/chat/groups/{conversationId}",
			"GET /api/v1/community/chat/groups/{conversationId}/members",
			"POST /api/v1/community/chat/groups/{conversationId}/invitations",
			"GET /api/v1/community/chat/invitations",
			"POST /api/v1/community/chat/invitations/{invitationId}/decision",
			"PUT /api/v1/community/chat/groups/{conversationId}/members/{communityProfileId}/role",
			"DELETE /api/v1/community/chat/groups/{conversationId}/members/{communityProfileId}",
			"POST /api/v1/community/chat/groups/{conversationId}/ownership",
			"GET /api/v1/community/chat/conversations/{conversationId}/messages",
			"POST /api/v1/community/chat/conversations/{conversationId}/messages",
			"DELETE /api/v1/community/chat/conversations/{conversationId}",
			"DELETE /api/v1/community/chat/conversations/{conversationId}/messages/{messageId}",
			"PUT /api/v1/community/chat/conversations/{conversationId}/read-cursor",
			"GET /api/v1/community/chat/privacy", "PUT /api/v1/community/chat/privacy",
			"POST /api/v1/community/chat/direct-conversations", "GET /api/v1/community/chat/requests",
			"POST /api/v1/community/chat/requests/{requestId}/decision",
			"GET /api/v1/community/chat/conversations", "GET /api/v1/community/chat/conversations/{conversationId}",
			"GET /api/v1/community/feed",
			"GET /api/v1/community/reels",
			"GET /api/v1/community/saved-posts",
			"POST /api/v1/community/posts",
			"GET /api/v1/community/posts/{postId}",
			"PATCH /api/v1/community/posts/{postId}",
			"DELETE /api/v1/community/posts/{postId}",
			"POST /api/v1/community/media/upload-intents",
			"POST /api/v1/community/media/{mediaId}/finalize",
			"DELETE /api/v1/community/media/{mediaId}",
			"GET /api/v1/community/posts/{postId}/comments",
			"POST /api/v1/community/posts/{postId}/comments",
			"PATCH /api/v1/community/comments/{commentId}",
			"DELETE /api/v1/community/comments/{commentId}",
			"GET /api/v1/community/posts/{postId}/reactions",
			"PUT /api/v1/community/posts/{postId}/reaction",
			"DELETE /api/v1/community/posts/{postId}/reaction",
			"PUT /api/v1/community/posts/{postId}/bookmark",
			"DELETE /api/v1/community/posts/{postId}/bookmark",
			"POST /api/v1/community/reports",
			"PUT /api/v1/community/hidden-content/{targetType}/{targetId}",
			"DELETE /api/v1/community/hidden-content/{targetType}/{targetId}",
			"PUT /api/v1/community/blocks/{communityProfileId}",
			"DELETE /api/v1/community/blocks/{communityProfileId}",
			"GET /api/v1/community/profile",
			"PUT /api/v1/community/profile",
			"PUT /api/v1/community/profile/avatar",
			"GET /api/v1/community/avatars",
			"GET /api/v1/community/topics",
			"GET /api/v1/community/admin/moderation-cases",
			"GET /api/v1/community/admin/moderation-cases/{caseId}",
			"POST /api/v1/community/admin/moderation-cases/{caseId}/actions",
			"GET /api/v1/community/admin/operations/summary",
			"GET /api/v1/community/circles",
			"POST /api/v1/community/circles",
			"GET /api/v1/community/circles/{circleId}",
			"DELETE /api/v1/community/circles/{circleId}",
			"POST /api/v1/community/circles/{circleId}/invitations",
			"POST /api/v1/community/circles/{circleId}/decision",
			"DELETE /api/v1/community/circles/{circleId}/members/{profileId}",
			"GET /api/v1/community/circles/{circleId}/posts",
			"POST /api/v1/community/circles/{circleId}/posts",
			"DELETE /api/v1/community/circles/{circleId}/posts/{entryId}",
			"GET /api/v1/community/circles/{circleId}/posts/{entryId}/comments",
			"POST /api/v1/community/circles/{circleId}/posts/{entryId}/comments",
			"DELETE /api/v1/community/circles/{circleId}/comments/{entryId}",
			"GET /api/v1/community/chat/friends",
			"PUT /api/v1/community/chat/friends/{profileId}",
			"POST /api/v1/community/chat/friendships/{friendshipId}/accept",
			"DELETE /api/v1/community/chat/friendships/{friendshipId}",
			"GET /api/v1/community/members",
			"GET /api/v1/community/members/{profileId}");

	@Test
	void frozenV1ContractIsValidAndMarksDeliveredOperationsImplemented() {
		var options = new ParseOptions();
		options.setResolve(true);
		options.setResolveFully(true);
		var result = new OpenAPIV3Parser().readLocation(contract().toUri().toString(), null, options);

		assertThat(result.getMessages()).isEmpty();
		assertThat(result.getOpenAPI()).isNotNull();
		var operations = new HashSet<String>();
		result.getOpenAPI().getPaths().forEach((path, item) -> item.readOperationsMap().forEach((method, operation) -> {
			var key = method.name() + " " + path;
			operations.add(key);
			var operationStatus = operation.getExtensions() == null ? null
					: operation.getExtensions().get("x-mentalbridge-status");
			var pathStatus = item.getExtensions() == null ? null : item.getExtensions().get("x-mentalbridge-status");
			assertThat(operationStatus == null ? pathStatus : operationStatus)
					.isEqualTo(IMPLEMENTED.contains(key) ? "implemented" : "planned");
			assertThat(operation.getSecurity()).anySatisfy(requirement -> assertThat(requirement).containsKey(
                    path.endsWith("notification-authorizations") ? "NotificationServiceAuth"
                            : path.startsWith("/internal/") ? (path.endsWith("message-projections") ? "RealtimeMessageReadDelegation" : "RealtimeDelegation") : "BearerAuth"));
		}));

		assertThat(operations).isEqualTo(ALL_OPERATIONS);
	}

	@Test
	void publicFeedContractContainsOnlyCommunityOwnedRankingInputsAndIdentity() {
		var api = new OpenAPIV3Parser().read(contract().toString());
		var author = api.getComponents().getSchemas().get("CommunityAuthor");
		var post = api.getComponents().getSchemas().get("CommunityPostSummary");
		var createPost = api.getComponents().getSchemas().get("CreatePostRequest");
		var feedParameters = api.getPaths().get("/api/v1/community/feed").getGet().getParameters();

		assertThat(author.getProperties()).containsOnlyKeys("communityProfileId", "displayName", "avatarPreset", "state",
				"avatarImage");
		assertThat(post.getProperties()).containsOnlyKeys("postId", "kind", "author", "contentPreview", "topics", "media",
				"mediaAvailability", "resourceAttachment", "sensitiveContentWarning", "counts", "viewerState",
				"publishedAt", "updatedAt");
		assertThat(createPost.getProperties()).containsOnlyKeys("kind", "content", "topics", "mediaIds", "authorMode",
				"resourceId", "sensitiveContentWarning");
		var attachment = api.getComponents().getSchemas().get("CommunityResourceAttachment");
		assertThat(attachment.getProperties()).containsOnlyKeys("resourceId");
		assertThat(feedParameters).extracting(parameter -> parameter.getName())
				.containsExactly("topic", "cursor", "limit");
		var topicFilter = feedParameters.getFirst();
		assertThat(topicFilter.getExplode()).isTrue();
		assertThat(topicFilter.getSchema().getMaxItems()).isEqualTo(3);
		assertThat(topicFilter.getSchema().getUniqueItems()).isTrue();
	}

	@Test
	void sensitiveContentWarningContractIsBoundedAndVersioned() {
		var api = new OpenAPIV3Parser().read(contract().toString());
		assertThat(api.getInfo().getVersion()).isEqualTo("1.19.0");
		assertThat(api.getComponents().getSchemas().get("CommunitySensitiveContentWarning").getEnum())
				.containsExactly("SENSITIVE_CONTENT");
		assertThat(api.getComponents().getSchemas().get("ModerationAction").getEnum())
				.contains("APPLY_SENSITIVE_WARNING", "REMOVE_SENSITIVE_WARNING");
	}

	@Test
	void savedPostContractIsOwnerScopedAndCursorBounded() {
		var api = new OpenAPIV3Parser().read(contract().toString());
		var operation = api.getPaths().get("/api/v1/community/saved-posts").getGet();

		assertThat(operation.getParameters()).extracting(parameter -> parameter.getName())
				.containsExactly("cursor", "limit");
		assertThat(operation.getDescription()).isNull();
		assertThat(operation.getResponses().get("200").getDescription()).contains("authenticated USER")
				.contains("newest-saved first");
	}

	@Test
	void profileContractExposesOnlyCommunityOwnedDisplayIdentity() {
		var api = new OpenAPIV3Parser().read(contract().toString());
		var request = api.getComponents().getSchemas().get("PutCommunityProfileRequest");
		var response = api.getComponents().getSchemas().get("CommunityProfile");

		assertThat(request.getProperties()).containsOnlyKeys("displayName", "avatarPreset");
		assertThat(response.getProperties()).containsOnlyKeys("communityProfileId", "displayName", "avatarPreset",
				"status", "version", "createdAt", "updatedAt", "avatarImage");
		assertThat(api.getComponents().getSchemas().get("PutCommunityAvatarRequest").getProperties())
				.containsOnlyKeys("mediaId");
		assertThat(api.getComponents().getSchemas().get("CommunityAvatarImage").getProperties())
				.containsOnlyKeys("mediaId", "url", "width", "height");
	}

	@Test
	void mediaIntentCarriesOnlyShortLivedSignedUploadFields() {
		var api = new OpenAPIV3Parser().read(contract().toString());
		var intent = api.getComponents().getSchemas().get("MediaUploadIntent");
		var request = api.getComponents().getSchemas().get("CreateMediaUploadIntentRequest");

		assertThat(intent.getProperties()).containsOnlyKeys("mediaId", "state", "uploadUrl", "expiresAt",
				"uploadFields", "version");
		assertThat(request.getProperties()).containsOnlyKeys("fileName", "mediaType", "mimeType", "sizeBytes");
	}

	private Path contract() {
		return Path.of("..", "contracts", "openapi", "community-service-v1.yaml").toAbsolutePath();
	}
}
