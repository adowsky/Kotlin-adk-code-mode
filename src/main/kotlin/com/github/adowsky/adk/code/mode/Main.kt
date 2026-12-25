package com.github.adowsky.adk.code.mode

import com.google.adk.kt.runners.ReplRunner

fun main() {
    JavaScriptIsolate().use { isolate ->
        println("GraalJS: ${isolate.evaluate("'runtime ready'")}")
    }
    ReplRunner(HelloTimeAgent.rootAgent).start()
}
