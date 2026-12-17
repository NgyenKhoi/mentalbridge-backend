# Migration review notes

Service migrations belong with their owning store. See the [root runtime guide](../../README.md), [Consultation migration notes](../../consultation-service/README.md), [Content/Notification migrations](../../content-notification-service/README.md), and [Journal/AI migrations](../../journal-ai-service/README.md).

Before applying a migration to a shared pre-production database, verify its name and history, forward compatibility with both running application versions, and the behavior of a repeated invocation. Separate controlled demo seeds from production migrations.

Document how to observe success and how to recover from a partial rollout without deleting existing data. Never describe a destructive reset as a routine development step against the shared stores.
