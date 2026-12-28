package dev.sandbox.order;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

@AnalyzeClasses(
    packages = "dev.sandbox.order",
    importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {
  @ArchTest
  static final ArchRule domainIsPure =
      noClasses()
          .that()
          .resideInAPackage("..domain..")
          .should()
          .dependOnClassesThat()
          .resideOutsideOfPackages("..domain..", "java..");

  @ArchTest
  static final ArchRule useCasesArePure =
      noClasses()
          .that()
          .resideInAPackage("..application..")
          .should()
          .dependOnClassesThat()
          .resideOutsideOfPackages("..application..", "..domain..", "java..");

  @ArchTest
  static final ArchRule webUsesPorts =
      noClasses()
          .that()
          .resideInAPackage("..adapter.web..")
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage(
              "..adapter.persistence..",
              "..adapter.security..",
              "..adapter.payment..",
              "..application.port.out..",
              "dev.sandbox.order.application");

  @ArchTest
  static final ArchRule persistenceDoesNotKnowHttp =
      noClasses()
          .that()
          .resideInAnyPackage(
              "..adapter.persistence..", "..adapter.payment..", "..adapter.security..")
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage("..adapter.web..", "org.springframework.web..", "jakarta.servlet..");
}
