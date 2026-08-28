// Consumes transactions.raw, scores in-process via ONNX Runtime, produces
// transactions.scored.
//
// The build-failing gates live here: ParityTest asserts Java scoring matches
// Python to 1e-5 over 10,000 held-out rows, and ArchitectureTest asserts no
// scoring class can reach the fraud label.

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

    // In-process inference. Pinned to the same version as the Python
    // onnxruntime that exported and verified the model, so the two runtimes
    // cannot drift in how they evaluate the same graph.
    implementation("com.microsoft.onnxruntime:onnxruntime:${rootProject.extra["onnxRuntimeVersion"]}")

    implementation("io.github.resilience4j:resilience4j-spring-boot3:${rootProject.extra["resilience4jVersion"]}")
    implementation("io.micrometer:micrometer-registry-prometheus")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.assertj:assertj-core:3.27.3")
    // ArchUnit enforces the label-leakage rule as a build failure rather than a
    // code-review convention.
    testImplementation("com.tngtech.archunit:archunit-junit5:${rootProject.extra["archUnitVersion"]}")
}

tasks.withType<Test>().configureEach {
    // The parity fixture and model live outside the module, at the repo root.
    // Passed as a property rather than resolved by walking up from the working
    // directory, which differs between Gradle, IDEs and CI.
    systemProperty("tip.artifacts.dir", rootProject.layout.projectDirectory.dir("artifacts/model").asFile.absolutePath)
}
