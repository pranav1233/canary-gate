package dev.canarygate.controller;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

/**
 * Structural rules from the design: no in-memory timers in production code (Cloud Tasks is the only
 * clock) and a domain core with no framework or cloud dependencies.
 */
@AnalyzeClasses(
    packages = "dev.canarygate.controller",
    importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

  private static final String SIM = "dev.canarygate.controller.adapters.sim..";

  @ArchTest
  static final ArchRule noTimersOutsideTheSimulator =
      noClasses()
          .that()
          .resideOutsideOfPackage(SIM)
          .should()
          .dependOnClassesThat()
          .haveFullyQualifiedName("java.util.concurrent.ScheduledExecutorService")
          .orShould()
          .dependOnClassesThat()
          .haveFullyQualifiedName("java.util.concurrent.ScheduledThreadPoolExecutor")
          .orShould()
          .dependOnClassesThat()
          .haveFullyQualifiedName("java.util.Timer")
          .orShould()
          .dependOnClassesThat()
          .haveFullyQualifiedName("java.util.TimerTask")
          .orShould()
          .dependOnClassesThat()
          .haveFullyQualifiedName("org.springframework.scheduling.annotation.Scheduled")
          .orShould()
          .dependOnClassesThat()
          .haveFullyQualifiedName("org.springframework.scheduling.annotation.EnableScheduling")
          .because("Cloud Tasks is the only clock; a restart must lose nothing");

  @ArchTest
  static final ArchRule noSleepOutsideTheSimulator =
      noClasses()
          .that()
          .resideOutsideOfPackage(SIM)
          .should()
          .callMethod(Thread.class, "sleep", long.class)
          .because("waiting is done by scheduling a task, never by blocking a thread");

  @ArchTest
  static final ArchRule domainAndDecisionAreFreeOfFrameworks =
      noClasses()
          .that()
          .resideInAnyPackage(
              "dev.canarygate.controller.domain..", "dev.canarygate.controller.decision..")
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage(
              "org.springframework..",
              "com.google..",
              "io.grpc..",
              "dev.canarygate.controller.adapters..",
              "dev.canarygate.controller.service..",
              "dev.canarygate.controller.api..");

  @ArchTest
  static final ArchRule portsDoNotDependOnAdapters =
      noClasses()
          .that()
          .resideInAPackage("dev.canarygate.controller.ports..")
          .should()
          .dependOnClassesThat()
          .resideInAPackage("dev.canarygate.controller.adapters..");

  @ArchTest
  static final ArchRule serviceDependsOnPortsNotOnCloudLibraries =
      noClasses()
          .that()
          .resideInAPackage("dev.canarygate.controller.service..")
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage("com.google..", "io.grpc..", "dev.canarygate.controller.adapters..");
}
