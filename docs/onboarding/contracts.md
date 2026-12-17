# Contract change checklist

The [`contracts` README](../../contracts/README.md) is the source for OpenAPI lifecycle and paired changes. Begin with the owning service's versioned contract and compare every request field, response field, status, and role with the consumer.

Before delivery, answer: which service owns the data; which clients consume this shape; is the change additive or breaking; what happens with an older client; and which contract and integration checks demonstrate compatibility? Record the rollout order when BE and FE cannot deploy together.

Keep generated client copies derived from the contract workflow. A documentation example is explanatory and never replaces the versioned schema.
