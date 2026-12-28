plugins {
  java
  idea
  jacoco
  checkstyle
  id("org.springframework.boot") version "4.0.11"
  id("com.diffplug.spotless") version "8.12.0"
}

group = "dev.sandbox"
version = "1.0.0"

java {
  toolchain.languageVersion.set(JavaLanguageVersion.of(25))
}

// 검증용 복사본의 실행 구성이 실제 프로젝트 모듈을 덮어쓰지 않도록 한다.
idea.module {
  excludeDirs.add(file(".local"))
  excludeDirs.add(file("target"))
}

repositories { mavenCentral() }

dependencies {
  implementation(platform(org.springframework.boot.gradle.plugin.SpringBootPlugin.BOM_COORDINATES))
  implementation("org.springframework.boot:spring-boot-starter-webmvc")
  implementation("org.springframework.boot:spring-boot-starter-security")
  implementation("org.springframework.boot:spring-boot-starter-validation")
  implementation("org.springframework.boot:spring-boot-starter-data-jpa")
  implementation("org.springframework.boot:spring-boot-starter-data-redis")
  implementation("org.springframework.boot:spring-boot-starter-security-oauth2-resource-server")
  implementation("org.springframework.boot:spring-boot-starter-actuator")
  implementation("org.springframework.boot:spring-boot-starter-flyway")
  implementation("org.flywaydb:flyway-database-postgresql")
  runtimeOnly("org.postgresql:postgresql")
  implementation("org.bouncycastle:bcprov-jdk18on:1.87")
  implementation("io.opentelemetry:opentelemetry-sdk-trace")
  implementation("io.opentelemetry:opentelemetry-sdk-metrics")
  implementation("io.opentelemetry:opentelemetry-exporter-otlp")
  implementation("net.ttddyy:datasource-proxy:1.11.2")
  implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:3.0.3")
  testImplementation("org.springframework.boot:spring-boot-starter-test")
  testImplementation("com.tngtech.archunit:archunit-junit5:1.5.1")
  testImplementation("io.opentelemetry.proto:opentelemetry-proto:1.7.0-alpha")
  testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile>().configureEach {
  options.release.set(25)
  options.encoding = "UTF-8"
}

springBoot { mainClass.set("dev.sandbox.order.OrderApplication") }
tasks.bootJar { archiveFileName.set("orders.jar") }

val integrationTest = tasks.register<Test>("integrationTest") {
  description = "Runs PostgreSQL, Redis, HTTP and OTLP integration tests."
  group = "verification"
  testClassesDirs = sourceSets.test.get().output.classesDirs
  classpath = sourceSets.test.get().runtimeClasspath
  include("**/*IT.class")
  outputs.upToDateWhen { false }
  shouldRunAfter(tasks.test)
}

tasks.test { exclude("**/*IT.class") }
tasks.withType<Test>().configureEach {
  useJUnitPlatform()
  maxHeapSize = "768m"
  testLogging { events("failed", "skipped") }
}

jacoco { toolVersion = "0.8.16" }
tasks.jacocoTestReport {
  dependsOn(tasks.test, integrationTest)
  executionData(integrationTest.get())
  reports {
    xml.required.set(true)
    csv.required.set(true)
    html.required.set(true)
  }
}

tasks.jacocoTestCoverageVerification {
  dependsOn(tasks.test, integrationTest)
  executionData(integrationTest.get())
  violationRules {
    rule {
      limit { counter = "LINE"; minimum = "0.94".toBigDecimal() }
      limit { counter = "BRANCH"; minimum = "0.81".toBigDecimal() }
    }
  }
}

val verifyTestCounts = tasks.register("verifyTestCounts") {
  group = "verification"
  dependsOn(tasks.test, integrationTest)
  val reports = layout.buildDirectory.dir("test-results")
  doLast {
    for ((suite, minimum) in mapOf("test" to 35, "integrationTest" to 39)) {
      val files = reports.get().dir(suite).asFile.listFiles().orEmpty().filter { it.extension == "xml" }
      val count = files.sumOf { file ->
        val header = file.useLines { lines -> lines.first { it.startsWith("<testsuite ") } }
        fun value(key: String) = Regex("$key=\"([0-9]+)\"").find(header)!!.groupValues[1].toInt()
        value("tests") - value("skipped") - value("failures") - value("errors")
      }
      check(count >= minimum) { "$suite passed $count tests, expected at least $minimum" }
      println("Verified $suite: $count tests passed")
    }
  }
}

tasks.check {
  dependsOn(verifyTestCounts, tasks.jacocoTestReport, tasks.jacocoTestCoverageVerification)
}

checkstyle {
  toolVersion = "10.26.1"
  configFile = file("config/checkstyle.xml")
  maxWarnings = 0
}

spotless {
  java {
    target("src/main/java/**/*.java", "src/test/java/**/*.java")
    googleJavaFormat("1.31.0")
    removeUnusedImports()
  }
}
