package com.mentalbridge.community.feed;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;

public final class CommunityResponses {

	private CommunityResponses() {
	}

	public record Feed(List<PostSummary> items, String nextCursor, boolean hasMore) {
	}

	public record PostSummary(UUID postId, CommunityPostEntity.Kind kind, Author author, String contentPreview, List<CommunityTopic> topics,
			List<Media> media, MediaAvailability mediaAvailability,
			@JsonInclude(JsonInclude.Include.NON_NULL) ResourceAttachment resourceAttachment,
			@JsonInclude(JsonInclude.Include.NON_NULL) CommunitySensitiveContentWarning sensitiveContentWarning,
			Counts counts, ViewerState viewerState, Instant publishedAt,
			Instant updatedAt) {
	}

	public record PostDetail(UUID postId, CommunityPostEntity.Kind kind, Author author, String content, List<CommunityTopic> topics,
			List<Media> media, MediaAvailability mediaAvailability,
			@JsonInclude(JsonInclude.Include.NON_NULL) ResourceAttachment resourceAttachment,
			@JsonInclude(JsonInclude.Include.NON_NULL) CommunitySensitiveContentWarning sensitiveContentWarning,
			Counts counts, ViewerState viewerState, Instant publishedAt,
			Instant updatedAt) {
	}

	public record Author(UUID communityProfileId, String displayName, AvatarPreset avatarPreset, AuthorState state,
			@JsonInclude(JsonInclude.Include.NON_NULL) AvatarImage avatarImage) {
		public Author(UUID communityProfileId, String displayName, AvatarPreset avatarPreset, AuthorState state) {
			this(communityProfileId, displayName, avatarPreset, state, null);
		}
	}

	public record AvatarImage(UUID mediaId, String url, Integer width, Integer height) {
	}

	public enum AuthorState { ACTIVE, DELETED, ANONYMOUS }

	public record Media(UUID mediaId, MediaType type, String url, Integer width, Integer height,
			Integer durationSeconds, String altText) {

		static Media from(CommunityMediaEntity item) {
			return new Media(item.id(), MediaType.valueOf(item.mediaType().name()), item.deliveryUrl(),
					item.width(), item.height(), item.durationSeconds(), item.altText());
		}
	}

	public enum MediaType { IMAGE, VIDEO }

	public enum MediaAvailability { NONE, READY, PARTIAL, UNAVAILABLE }

	public record ResourceAttachment(UUID resourceId) {
	}

	public record Counts(int comments, int reactions) {
	}

	public record ViewerState(CommunityPostReactionEntity.Reaction reaction, boolean bookmarked) {
	}

	public record Topic(CommunityTopic code, String label, String description) {
	}
}
