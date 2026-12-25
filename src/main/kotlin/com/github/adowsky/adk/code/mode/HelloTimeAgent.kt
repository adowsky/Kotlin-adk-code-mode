package com.github.adowsky.adk.code.mode

import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.annotations.Param
import com.google.adk.kt.annotations.Tool
import com.google.adk.kt.models.Gemini

class TimeService {
    @Tool
    fun getCurrentTime(@Param("Name of the city") city: String): Map<String, String> =
        mapOf("city" to city, "time" to "Example time response")
}

object HelloTimeAgent {
    private val timeTools = TimeService().generatedTools()

    fun createRootAgent(runtime: CodeModeRuntime): LlmAgent = LlmAgent(
        name = "hello_time_agent",
        description = "Answers a time question using an example tool.",
        model = Gemini(
            name = "gemini-flash-latest",
            apiKey = System.getenv("GOOGLE_API_KEY")
                ?: error("Set GOOGLE_API_KEY before starting the agent."),
        ),
        instruction = Instruction(
            "Answer the user's question about the time in a city. " +
                "Use the getCurrentTime tool and explain that its response is an example."
        ),
        toolsets = listOf(CodeModeToolset(directTools = timeTools, runtime = runtime)),
    )
}
