package com.travelrewards.commons;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noFields;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import com.travelrewards.commons.id.Ids;
import com.travelrewards.commons.time.TimeConfig;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * S25: platform-commons is shared by every service, so its rules are stricter: it never names a
 * service package, money math has no framework or SQL in it, and the only wall-clock reads are the
 * Clock bean ({@link TimeConfig}) and the {@code Ids.newId()} convenience overload.
 */
class ArchitectureTest {

    static final JavaClasses CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.travelrewards.commons");

    @Test
    void wallClockOnlyInTheClockBean() {
        noClasses().that().doNotBelongToAnyOf(TimeConfig.class, Ids.class)
                .should().callMethod(Instant.class, "now")
                .orShould().callMethod(LocalDate.class, "now")
                .orShould().callMethod(LocalDateTime.class, "now")
                .orShould().callMethod(OffsetDateTime.class, "now")
                .orShould().callMethod(System.class, "currentTimeMillis")
                .orShould().callMethod(Clock.class, "systemUTC")
                .orShould().callMethod(Clock.class, "systemDefaultZone")
                .check(CLASSES);
    }

    @Test
    void commonsNeverDependsOnAService() {
        noClasses().should().dependOnClassesThat()
                .resideInAnyPackage("com.travelrewards.rewards..", "com.travelrewards.booking..",
                        "com.travelrewards.payment..", "com.travelrewards.spend..", "com.travelrewards.events..")
                .check(CLASSES);
    }

    @Test
    void moneyIsPlainJava() {
        noClasses().that().resideInAPackage("com.travelrewards.commons.money..")
                .should().dependOnClassesThat().resideInAnyPackage("org.springframework..", "java.sql..", "javax.sql..")
                .check(CLASSES);
    }

    @Test
    void constructorInjectionOnlyAndNoJpa() {
        noFields().should().beAnnotatedWith(Autowired.class).check(CLASSES);
        noClasses().should().dependOnClassesThat().resideInAPackage("jakarta.persistence..").check(CLASSES);
    }

    @Test
    void noPackageCycles() {
        ArchRule rule = slices().matching("com.travelrewards.commons.(*)..").should().beFreeOfCycles();
        rule.check(CLASSES);
    }
}
