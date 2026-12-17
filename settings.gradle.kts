plugins {
    // Lets Gradle auto-provision a JDK 25 toolchain on machines that don't have one installed.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "paymesh"

include("orchestrator", "psp-simulator")
