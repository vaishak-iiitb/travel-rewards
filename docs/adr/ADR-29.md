# ADR-29 Schema migration

**Decision:** Flyway versioned SQL, immutable after merge, roll forward only.

**Chosen over:** Liquibase, manual scripts, Hibernate ddl-auto.

**When the alternative wins:** Liquibase wins when you need DB-agnostic changelogs or built-in rollbacks.
