# Realtime service: reading map

Start with the [Realtime README](../../realtime-service/README.md) for message APIs, socket delivery, presence, receipts, data stores, and failure behavior. Read the contract and data section before changing an event or client consumer.

When a live update is missing, distinguish persisted message state from transient socket delivery. Check authentication, room membership, event shape, reconnect behavior, and the REST read path. A socket event should not be treated as the sole durable record.

Appointment and community flows may also involve [Consultation](../../consultation-service/README.md) or [Community](../../community-service/README.md); identify the authoritative writer before debugging the relay.
