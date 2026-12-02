// Cross-platform Hunt Desktop Companion (macOS / Linux / Windows).
// Pure Kotlin/JVM reusing :core detection, DSP, ADS-B, BLE, trilateration & export engines directly.
// Zero external UI runtime downloads — builds 100% offline with JDK 17 + cached sqlite-jdbc.
plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    jvmToolchain(17)
}

application {
    mainClass.set("com.hunt.desktop.MainKt")
    applicationName = "hunt-desktop"
}

dependencies {
    implementation(project(":core"))
    implementation("org.xerial:sqlite-jdbc:3.41.2.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlin:kotlin-test:1.9.24")
}

// Reuse the single source of truth for Bluetooth SIG company IDs and IEEE OUI vendor tables.
tasks.named<Copy>("processResources") {
    from("../app/src/main/assets/vendors") {
        into("vendors")
    }
}

tasks.jar {
    manifest {
        attributes["Main-Class"] = "com.hunt.desktop.MainKt"
    }
}

tasks.test {
    useJUnit()
    maxHeapSize = "2g"
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
