package com.github.adowsky.adk.code.mode

import com.google.adk.kt.runners.ReplRunner

fun main() {
    CodeModeRuntime().use { runtime ->
        ReplRunner(HelloTimeAgent.createRootAgent(runtime)).start()
    }
}
