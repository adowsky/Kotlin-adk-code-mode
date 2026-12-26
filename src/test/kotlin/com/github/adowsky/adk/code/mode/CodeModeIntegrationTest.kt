package com.github.adowsky.adk.code.mode

import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.Part
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration.Companion.seconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CodeModeIntegrationTest {
    @Test
    fun `tool argument string budget counts UTF-16 units`() = runBlocking {
        val runtime = CodeModeRuntime()
        try {
            val result = runtime.execute(
                source = "async tools => await tools.call('echo', { value: '€' })",
                timeout = 5.seconds,
                maxToolCalls = 1,
                maxResultBytes = 10,
            ) { _, args ->
                assertEquals("€", args["value"])
                "ok"
            }
            assertEquals("ok", result.result)

            assertFails {
                runtime.execute(
                    source = "async tools => await tools.call('echo', { value: 'abcd' })",
                    timeout = 5.seconds,
                    maxToolCalls = 1,
                    maxResultBytes = 10,
                ) { _, _ -> "ok" }
            }
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `model searches tools then executes code that awaits ADK tool`() = runBlocking {
        val invoked = mutableListOf<String>()
        val model = CodeModeStubModel()
        val runtime = CodeModeRuntime()
        val codeMode = CodeModeToolset(directTools = listOf(EchoTool(invoked)), runtime = runtime)
        try {
            assertSame(codeMode.getTools(null), codeMode.getTools(null))
            val executeCodeDescription = codeMode.getTools(null)
                .single { it.name == "execute_code" }
                .description
            assertTrue(executeCodeDescription.contains("async/await"))
            assertTrue(executeCodeDescription.contains("arrays"))
            assertTrue(executeCodeDescription.contains("JSON"))
            assertTrue(!executeCodeDescription.contains("GraalJS"))
            val warmup = runtime.execute(
                source = "async tools => 'runtime-ready'",
                timeout = 5.seconds,
                maxToolCalls = 1,
                maxResultBytes = 1024,
            ) { _, _ -> error("Warmup script must not call a tool") }
            assertEquals("runtime-ready", warmup.result)
            val cyclicResultRejected = try {
                runtime.execute(
                    source = "async tools => { const cycle = {}; cycle.self = cycle; return cycle; }",
                    timeout = 5.seconds,
                    maxToolCalls = 1,
                    maxResultBytes = 1024,
                ) { _, _ -> error("Cyclic result script must not call a tool") }
                false
            } catch (_: IllegalArgumentException) {
                true
            }
            assertTrue(cyclicResultRejected, "Cyclic JavaScript results should be rejected during conversion.")
            val agent = LlmAgent(
                name = "code_mode_test_agent",
                model = model,
                instruction = Instruction("Find the echo tool and call it through execute_code."),
                toolsets = listOf(codeMode),
            )
            val events = InMemoryRunner(agent).runAsync(
                userId = "test-user",
                sessionId = "code-mode-test",
                newMessage = Content.fromText("user", "run it"),
            ).toList()

            assertEquals(listOf("echo:hello"), invoked)
            assertEquals(3, model.calls)
            assertTrue(model.sawSearchResponse, "The model should receive search_tools results before execute_code.")
            assertTrue(events.any { it.content?.text()?.contains("done") == true })
            codeMode.close()
            val afterToolsetClose = runtime.execute(
                source = "async tools => 'runtime-still-open'",
                timeout = 5.seconds,
                maxToolCalls = 1,
                maxResultBytes = 1024,
            ) { _, _ -> error("Warmup script must not call a tool") }
            assertEquals("runtime-still-open", afterToolsetClose.result)
        } finally {
            runtime.close()
        }
    }
}

private class CodeModeStubModel : Model {
    override val name = "stub-model"
    var calls = 0
    var sawSearchResponse = false

    override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> {
        calls++
        if (calls == 2) {
            sawSearchResponse = request.contents
                .flatMap { it.parts }
                .any { part -> part.functionResponse?.response?.toString()?.contains("echo") == true }
        }
        val response = when (calls) {
            1 -> LlmResponse(content = Content(role = "model", parts = listOf(
                Part(functionCall = FunctionCall(
                    name = "search_tools",
                    id = "search-1",
                    args = mapOf("query" to "echo"),
                )),
            )))
            2 -> LlmResponse(content = Content(role = "model", parts = listOf(
                Part(functionCall = FunctionCall(
                    name = "execute_code",
                    id = "code-1",
                    args = mapOf("code" to "async tools => await tools.call('echo', { value: 'hello' })"),
                )),
            )))
            else -> LlmResponse(content = Content.fromText("model", "done"))
        }
        return flowOf(response)
    }
}

private class EchoTool(private val invoked: MutableList<String>) : BaseTool("echo", "Returns its value") {
    override fun declaration() = null

    override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
        val value = args["value"] as String
        invoked += "echo:$value"
        return mapOf("value" to "echo:$value")
    }
}
