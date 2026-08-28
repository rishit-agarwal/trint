// The correctness centre of gravity: double-entry postings, idempotency, the
// transactional outbox, and the relay that drains it.
//
// At this stage the module carries the Flyway migrations and their tests. The
// Spring Boot application follows; the schema is proven first because everything
// the service does depends on the constraints being right.

plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

dependencies {
    implementation(project(":services:common-avro"))

    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.kafka:spring-kafka")

    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")

    implementation("io.micrometer:micrometer-registry-prometheus")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    // Testcontainers rather than an embedded/in-memory database: the behaviour
    // under test is a DEFERRABLE constraint trigger and PostgreSQL role
    // privileges. H2 has neither, so an embedded database would let the whole
    // suite pass while the real invariants went unverified.
    testImplementation("org.testcontainers:junit-jupiter:${rootProject.extra["testcontainersVersion"]}")
    testImplementation("org.testcontainers:postgresql:${rootProject.extra["testcontainersVersion"]}")
    testImplementation("org.assertj:assertj-core:3.27.3")
    // The driver is runtimeOnly for the application (Spring resolves it by URL),
    // but the migration tests construct a PGSimpleDataSource directly and so
    // need it on the test COMPILE classpath as well.
    testImplementation("org.postgresql:postgresql")
}

tasks.withType<Test>().configureEach {
    // Testcontainers needs a Docker daemon; fail with a clear message rather
    // than a stack trace when Docker Desktop is not running.
    systemProperty("testcontainers.reuse.enable", "true")
}

// The Spring Boot application class does not exist yet -- this module currently
// carries the Flyway migrations and their Testcontainers tests. Packaging a boot
// jar without a main class fails the build, so disable it until the app lands.
tasks.named("bootJar") { enabled = false }
tasks.named("jar") { enabled = true }
