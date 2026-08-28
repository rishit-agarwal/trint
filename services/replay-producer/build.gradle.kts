// Placeholder so the multi-module build and the Docker dependency layer resolve.
// Filled in when this service is implemented.

plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

dependencies {
    implementation(project(":services:common-avro"))
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.kafka:spring-kafka")
    implementation("io.micrometer:micrometer-registry-prometheus")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
}

// No application class yet, so there is nothing to package.
tasks.named("bootJar") { enabled = false }
tasks.named("jar") { enabled = true }
