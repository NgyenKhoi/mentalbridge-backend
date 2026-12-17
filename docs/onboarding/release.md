# Cross-service release notes

Use the [root Compose and deployment guide](../../README.md) for the current pre-production environment and the [contract lifecycle](../../contracts/README.md) for API changes. Service-specific migrations and configuration stay in their owning README.

Before a release, list the affected services, contracts, migrations, configuration keys, client consumers, and rollback limits. Apply compatible database changes before code that requires them. Verify an older running consumer can tolerate the new provider response during rollout.

After deployment, check service health and a representative user path, then record the actual version and check results. Do not equate a green build with an end-to-end release check.
