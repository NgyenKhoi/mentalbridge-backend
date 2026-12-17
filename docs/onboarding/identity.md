# Identity service: reading map

Start at the [Identity README](../../identity-service/README.md) for the current runtime, configuration, and test commands. Identity owns accounts, roles, sessions, verification, and credential lifecycle; other services consume its decisions rather than keeping a second account store.

When investigating an authentication issue, trace the public contract in [`contracts`](../../contracts/README.md), then the service endpoint, session handling, and the caller. Check the unauthorized and expired-session paths as well as success. Keep verification challenges, keys, and tokens out of issue text and logs.

For a change that affects another service, record the contract and rollout order before changing either side. The repository [architecture overview](../../README.md) explains the service boundary.
