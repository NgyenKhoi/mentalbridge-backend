package com.mentalbridge.community.notification;

import java.time.Instant;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;

public record CommunityInteractionFact(UUID eventId, String schemaVersion,
		@JsonInclude(JsonInclude.Include.NON_NULL) UUID actorCommunityProfileId,
		UUID targetOwnerRoutingReference, TargetType targetType, UUID targetId, InteractionKind interactionKind,
		Instant occurredAt, DeepLink deepLink) {

	public static CommunityInteractionFact create(UUID actorCommunityProfileId, UUID targetOwnerRoutingReference,
			TargetType targetType, UUID targetId, InteractionKind interactionKind, UUID postId, Instant occurredAt) {
		return new CommunityInteractionFact(UUID.randomUUID(), "1.0", actorCommunityProfileId,
				targetOwnerRoutingReference, targetType, targetId, interactionKind, occurredAt,
				new DeepLink(DeepLinkKind.COMMUNITY_POST, postId));
	}

	public static CommunityInteractionFact postRemoved(UUID authorRoutingReference, UUID postId, Instant occurredAt) {
		return create(null, authorRoutingReference, TargetType.POST, postId, InteractionKind.POST_REMOVED, postId,
				occurredAt);
	}

	public static CommunityInteractionFact reportNotice(UUID reporterRoutingReference, TargetType targetType,
			UUID targetId, InteractionKind kind, UUID postId, Instant occurredAt) {
		return create(null, reporterRoutingReference, targetType, targetId, kind, postId, occurredAt);
	}

	public enum TargetType { POST, COMMENT }

	public enum InteractionKind { COMMENT, REPLY, SUPPORT, RELATE, THANK_YOU, LIKE, EMPATHY, CHEER, GROWTH, POST_REMOVED,
		REPORT_RECEIVED, REPORT_ACTIONED, REPORT_DISMISSED }

	public enum DeepLinkKind { COMMUNITY_POST }

	public record DeepLink(DeepLinkKind kind, UUID postId) {
	}
}
