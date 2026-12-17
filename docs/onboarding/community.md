# Community service: reading map

The [Community README](../../community-service/README.md) is the entry point for feed, display identity, interaction, moderation, friendships, and private groups. Read its privacy and display-identity sections before following a feature into the implementation.

For a report or block issue, identify the actor, target, visibility rule, and moderation outcome. For private-group or direct-chat work, check membership and message authority separately. Avoid inferring a person's account from an anonymous public projection.

Cross-service message and notification behavior also involves [Realtime](../../realtime-service/README.md) and [Content/Notification](../../content-notification-service/README.md); verify the relevant contract boundary first.
