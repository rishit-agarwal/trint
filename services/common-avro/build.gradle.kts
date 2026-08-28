// Shared Avro schemas and the Java classes generated from them. Every service
// depends on this module, so the wire format has exactly one definition.

plugins {
    `java-library`
    id("com.github.davidmc24.gradle.plugin.avro")
}

dependencies {
    api("org.apache.avro:avro:${rootProject.extra["avroVersion"]}")
    api("io.confluent:kafka-avro-serializer:${rootProject.extra["confluentVersion"]}")

    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core:3.27.3")
}

avro {
    // String fields become java.lang.String rather than Avro's Utf8. Utf8 is
    // faster in principle but leaks an Avro type into every service's domain
    // logic and compares badly against String literals -- a subtle source of
    // "why does this equals() fail" bugs.
    stringType.set("String")
    fieldVisibility.set("PRIVATE")
    outputCharacterEncoding.set("UTF-8")
}
