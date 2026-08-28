rootProject.name = "nostro"

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        // Confluent's Avro serialiser and Schema Registry client are not on
        // Maven Central; they ship from Confluent's own repository.
        maven {
            name = "confluent"
            url = uri("https://packages.confluent.io/maven/")
            content {
                includeGroup("io.confluent")
                // Confluent ships its own kafka-clients build (e.g. 7.9.9-ccs)
                // under the Apache group id; it is not on Maven Central.
                includeGroup("org.apache.kafka")
            }
        }
    }
}

include(
    "services:common-avro",
    "services:replay-producer",
    "services:fraud-scoring-service",
    "services:ledger-service",
    "services:audit-service",
)
