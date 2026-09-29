# ADR-01 Service topology

**Decision:** Two real services (rewards, booking) + fake payment gateway + spend simulator tool.

**Chosen over:** Modular monolith; 6-10 microservices.

**When the alternative wins:** Monolith wins in production at this scale: real ACID across rewards and booking, far less ops. We split at the coin/inventory seam to face real distributed-consistency problems.
