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
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import kotlin.time.Duration.Companion.seconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CodeModeIntegrationTest {
    private lateinit var runtime: CodeModeRuntime
    private lateinit var invoked: MutableList<String>
    private lateinit var codeMode: CodeModeToolset

    @BeforeEach
    fun setUp() {
        runtime = CodeModeRuntime()
        invoked = mutableListOf()
        codeMode = CodeModeToolset(directTools = listOf(EchoTool(invoked)), runtime = runtime)
    }

    @AfterEach
    fun tearDown() {
        codeMode.close()
        runtime.close()
    }

    @Test
    fun `given direct tools when requesting tools repeatedly then tool instances are reused`() = runTest {
        // Given
        val toolset = codeMode

        // When
        val firstTools = toolset.getTools(null)
        val secondTools = toolset.getTools(null)

        // Then
        assertSame(firstTools, secondTools)
    }

    @Test
    fun `given execute code when describing it then description documents JavaScript access`() = runTest {
        // Given
        val toolset = codeMode

        // When
        val description = toolset.getTools(null).single { it.name == "execute_code" }.description

        // Then
        assertTrue(description.contains("async/await"))
        assertTrue(description.contains("arrays"))
        assertTrue(description.contains("JSON"))
        assertFalse(description.contains("GraalJS"))
    }

    @Test
    fun `given async JavaScript when executing it then its value is returned`() = runTest {
        // Given
        val source = "async tools => 'runtime-ready'"

        // When
        val result = runtime.execute(source, 5.seconds, 1, 1024) { _, _ -> error("No tool call expected") }

        // Then
        assertEquals("runtime-ready", result.result)
        assertEquals(0, result.toolCalls)
    }

    @Test
    fun `given cyclic JavaScript result when converting it then execution fails`() = runTest {
        // Given
        val source = "async tools => { const cycle = {}; cycle.self = cycle; return cycle; }"

        // When
        val failure = runCatching {
            runtime.execute(source, 5.seconds, 1, 1024) { _, _ -> error("No tool call expected") }
        }.exceptionOrNull()

        // Then
        assertTrue(failure is IllegalArgumentException)
    }

    @Test
    fun `given tool argument within conversion budget when calling tool then argument is preserved`() = runTest {
        // Given
        val source = "async tools => await tools.call('echo', { value: '€' })"
        var observedValue: Any? = null

        // When
        val result = runtime.execute(source, 5.seconds, 1, 10) { _, args ->
            observedValue = args["value"]
            mapOf("status" to "ok")
        }

        // Then
        assertEquals("€", observedValue)
        assertEquals(1, result.toolCalls)
    }

    @Test
    fun `given tool argument over conversion budget when calling tool then execution fails`() = runTest {
        // Given
        val source = "async tools => await tools.call('echo', { value: 'abcd' })"

        // When
        val failure = runCatching {
            runtime.execute(source, 5.seconds, 1, 10) { _, _ -> "ok" }
        }.exceptionOrNull()

        // Then
        assertTrue(failure != null)
    }

    @Test
    fun `given model search and execution requests when running agent then discovered tool is called`() = runTest {
        // Given
        val model = CodeModeStubModel()
        val agent = LlmAgent(
            name = "code_mode_test_agent",
            model = model,
            instruction = Instruction("Find the echo tool and call it through execute_code."),
            toolsets = listOf(codeMode),
        )

        // When
        val events = InMemoryRunner(agent).runAsync(
            userId = "test-user",
            sessionId = "code-mode-test",
            newMessage = Content.fromText("user", "run it"),
        ).toList()

        // Then
        assertEquals(listOf("echo:hello"), invoked)
        assertEquals(3, model.calls)
        assertTrue(model.sawSearchResponse)
        assertTrue(events.any { it.content?.text()?.contains("done") == true })
    }

    @Test
    fun `given caller owned runtime when closing toolset then runtime remains usable`() = runTest {
        // Given
        codeMode.close()

        // When
        val result = runtime.execute("async tools => 'still-open'", 5.seconds, 1, 1024) { _, _ ->
            error("No tool call expected")
        }

        // Then
        assertEquals("still-open", result.result)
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
