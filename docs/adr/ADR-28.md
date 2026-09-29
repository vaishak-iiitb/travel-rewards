# ADR-28 Repo and build layout

**Decision:** Monorepo, Maven multi-module; shared libs only for cross-cutting infrastructure (events-contract, platform-commons).

**Chosen over:** Gradle, polyrepo.

**When the alternative wins:** Gradle wins for build speed and complex builds; polyrepo when teams are independent and release separately.
