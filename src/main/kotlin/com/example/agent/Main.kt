package com.example.agent

import com.google.adk.kt.runners.ReplRunner
import org.graalvm.polyglot.Context

fun main() {
    Context.create("js").use { context ->
        println("GraalJS: ${context.eval("js", "'runtime ready'").asString()}")
    }
    ReplRunner(HelloTimeAgent.rootAgent).start()
}
