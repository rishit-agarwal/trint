// Root build. Version pins live here so every module agrees; each version below
// was verified to resolve against its real repository metadata rather than
// guessed, because a wrong pin surfaces as an opaque resolution failure.

plugins {
    java
    id("org.springframework.boot") version "3.5.16" apply false
    id("io.spring.dependency-management") version "1.1.7" apply false
    id("com.github.davidmc24.gradle.plugin.avro") version "1.9.1" apply false
}

// --- Version catalogue -------------------------------------------------------
// Spring Boot 3.5, deliberately NOT 4.1. Boot 4 is GA, but resilience4j's Boot 4
// artifact was omitted from its BOM and remained unresolved as of March 2026 --
// and fraud-scoring-service needs circuit breaker + bulkhead. Boot 4 is a clean
// later upgrade once that settles.
extra["springBootVersion"] = "3.5.16"
extra["confluentVersion"] = "7.9.9"
extra["avroVersion"] = "1.12.2"
// Matches the Python onnxruntime 1.29.0 used to export and verify the model.
// Keeping the runtimes on the same version removes one source of scoring drift.
extra["onnxRuntimeVersion"] = "1.29.0"
extra["resilience4jVersion"] = "2.4.0"
extra["archUnitVersion"] = "1.5.0"
extra["testcontainersVersion"] = "1.21.3"

allprojects {
    group = "com.tip"
    version = "0.1.0"
}

subprojects {
    apply(plugin = "java")

    configure<JavaPluginExtension> {
        toolchain {
            // Pinned rather than inherited: the machine also has a JDK 11, and
            // silently compiling against it would fail far from the cause.
            languageVersion.set(JavaLanguageVersion.of(21))
        }
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.compilerArgs.addAll(listOf("-Xlint:all", "-Xlint:-processing"))
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        // Avro 1.12 added a class-security validator: SpecificDatumReader refuses
        // to deserialise into a class whose package is not explicitly trusted.
        // This bites at RUNTIME too, not just in tests -- the Confluent
        // KafkaAvroDeserializer with specific.avro.reader=true hits the same
        // check, so every service image must set this property as well.
        systemProperty("org.apache.avro.SERIALIZABLE_PACKAGES", "com.tip.avro")
        testLogging {
            events("passed", "skipped", "failed")
            showStandardStreams = false
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
    }
}
