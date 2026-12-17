# Backend verification map

Each service README provides its own run and test commands: [Identity](../../identity-service/README.md), [Care](../../care-service/README.md), [Consultation](../../consultation-service/README.md), [Community](../../community-service/README.md), [Journal/AI](../../journal-ai-service/README.md), [Content/Notification](../../content-notification-service/README.md), and [Realtime](../../realtime-service/README.md).

Select the narrow service check for the changed behavior, then check the contract and cross-service path if a boundary moved. Include denied access, missing dependency, duplicate request, and stale state where relevant; a happy-path response does not establish these boundaries.

Record the exact command and result. If a dependency is unavailable, state which check was skipped instead of presenting it as passed.
