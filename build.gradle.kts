plugins {
    kotlin("jvm") version "2.3.21"
    id("com.google.devtools.ksp") version "2.3.9"
    application
}

val graalJsVersion = "25.0.4.1"
val luceneVersion = "10.6.1"
val onnxRuntimeVersion = "1.24.2"
val graalCompiler = configurations.create("graalCompiler")

group = "com.github.adowsky.adk.code.mode"
version = "0.1.0"

kotlin {
    jvmToolchain(25)
}

dependencies {
    implementation("com.google.adk:google-adk-kotlin-core:2.2.0")
    compileOnly("org.apache.lucene:lucene-analysis-common:$luceneVersion")
    compileOnly("com.microsoft.onnxruntime:onnxruntime:$onnxRuntimeVersion")
    implementation("org.graalvm.polyglot:polyglot:$graalJsVersion")
    runtimeOnly("org.graalvm.polyglot:js-community:$graalJsVersion")
    add(graalCompiler.name, "org.graalvm.compiler:compiler:$graalJsVersion")
    ksp("com.google.adk:google-adk-kotlin-processor:2.2.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("org.apache.lucene:lucene-analysis-common:$luceneVersion")
    testImplementation("com.microsoft.onnxruntime:onnxruntime:$onnxRuntimeVersion")
    testImplementation(kotlin("test-junit5"))
}

application {
    mainClass.set("com.github.adowsky.adk.code.mode.MainKt")
    applicationDefaultJvmArgs = listOf(
        "--enable-native-access=ALL-UNNAMED",
        "-XX:+UnlockExperimentalVMOptions",
        "-XX:+EnableJVMCI",
        "-XX:+UseJVMCICompiler",
        "--upgrade-module-path=${graalCompiler.asPath}",
    )
}

tasks.named<JavaExec>("run") {
    standardInput = System.`in`
}

tasks.test {
    useJUnitPlatform()
}
