plugins {
    kotlin("jvm") version "2.5.0"
    application
}

repositories { mavenCentral() }

dependencies {
    implementation("com.google.adk:google-adk:0.1.0")
    implementation("org.graalvm.polyglot:polyglot:24.2.1")
    runtimeOnly("org.graalvm.polyglot:js:24.2.1")
}

kotlin {
    jvmToolchain(21)
}

application {
    mainClass.set("MainKt")
}
