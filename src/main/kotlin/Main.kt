import com.google.adk.agents.LlmAgent

fun main() {
    val agent = LlmAgent.builder()
        .name("starter_agent")
        .model("gemini-2.0-flash")
        .instruction("You are a concise, helpful assistant.")
        .build()

    println("Initialized ADK agent: ${agent.name()}")
    JavaScriptIsolate().use { isolate ->
        println("JavaScript isolate ready: ${isolate.evaluate("1 + 1")}")
    }
}
