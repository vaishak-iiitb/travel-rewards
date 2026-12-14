package com.travelrewards.payment;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noFields;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import com.travelrewards.commons.id.Ids;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import org.springframework.beans.factory.annotation.Autowired;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * S25: the codebase rules from CLAUDE.md / STATE.md as executable checks (ArchUnit core, run from plain Jupiter tests), so they hold without a
 * reviewer remembering them. Same rule set in each service module (see docs/notes/security-and-rate-limiting.md).
 */
class ArchitectureTest {

    static final JavaClasses CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.travelrewards.payment");

    /** Time comes from the injected Clock, so tests can control it (expiry, caps, leases). */
    static final ArchRule noWallClockReads = noClasses()
            .should().callMethod(Instant.class, "now")
            .orShould().callMethod(LocalDate.class, "now")
            .orShould().callMethod(LocalDateTime.class, "now")
            .orShould().callMethod(OffsetDateTime.class, "now")
            .orShould().callMethod(System.class, "currentTimeMillis")
            .orShould().callMethod(Clock.class, "systemUTC")
            .orShould().callMethod(Clock.class, "systemDefaultZone")
            .orShould().callMethod(Ids.class, "newId")
            .because("time must come from the injected java.time.Clock");

    static final ArchRule constructorInjectionOnly = noFields()
            .should().beAnnotatedWith(Autowired.class)
            .because("dependencies are constructor-injected and final");

    static final ArchRule noJpa = noClasses()
            .should().dependOnClassesThat().resideInAPackage("jakarta.persistence..")
            .because("persistence is JdbcClient + Flyway, no JPA");

    /** State machines are pure decision functions: no framework, no SQL. */
    static final ArchRule transitionsArePure = noClasses()
            .that().haveSimpleNameEndingWith("Transitions")
            .should().dependOnClassesThat().resideInAnyPackage("org.springframework..", "java.sql..", "javax.sql..")
            .allowEmptyShould(true);

    static final ArchRule noOtherServiceCode = noClasses()
            .should().dependOnClassesThat().resideInAnyPackage("com.travelrewards.rewards..", "com.travelrewards.booking..", "com.travelrewards.spend..")
            .because("services talk over HTTP and Kafka, never through each other's classes");

    static final ArchRule controllersDoNotQueryTheDatabase = noClasses()
            .that().haveSimpleNameEndingWith("Controller")
            .should().dependOnClassesThat().areAssignableTo(JdbcClient.class)
            .because("controllers delegate to services/repositories");

    static final ArchRule noPackageCycles = slices().matching("com.travelrewards.payment.(*)..").should().beFreeOfCycles();

    @Test
    void noWallClockReads() {
        noWallClockReads.check(CLASSES);
    }

    @Test
    void constructorInjectionOnly() {
        constructorInjectionOnly.check(CLASSES);
    }

    @Test
    void noJpa() {
        noJpa.check(CLASSES);
    }

    @Test
    void transitionsArePure() {
        transitionsArePure.check(CLASSES);
    }

    @Test
    void noOtherServiceCode() {
        noOtherServiceCode.check(CLASSES);
    }

    @Test
    void controllersDoNotQueryTheDatabase() {
        controllersDoNotQueryTheDatabase.check(CLASSES);
    }

    @Test
    void noPackageCycles() {
        noPackageCycles.check(CLASSES);
    }
}
