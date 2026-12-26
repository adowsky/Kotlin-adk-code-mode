package com.github.adowsky.adk.code.mode

import com.google.adk.kt.agents.ReadonlyContext
import com.google.adk.kt.events.Event
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.tools.Toolset
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Exposes ADK tools through tool discovery and JavaScript execution. */
class CodeModeToolset(
    private val directTools: List<BaseTool>,
    private val delegatedToolsets: List<Toolset> = emptyList(),
    runtime: CodeModeRuntime? = null,
    private val executionTimeout: Duration = 15.seconds,
    private val maxToolCalls: Int = 32,
    private val maxResultBytes: Int = 64 * 1024,
    private val toolSearcher: ToolSearcher = Bm25ToolSearcher(),
    executionDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : Toolset {
    init {
        require(executionTimeout.isFinite() && executionTimeout > Duration.ZERO) {
            "executionTimeout must be finite and greater than zero"
        }
        require(maxToolCalls > 0) { "maxToolCalls must be positive" }
        require(maxResultBytes > 0) { "maxResultBytes must be positive" }
        if (delegatedToolsets.isEmpty()) {
            val duplicates = directTools.groupBy { it.name }.filterValues { it.size > 1 }.keys
            require(duplicates.isEmpty()) { "Duplicate ADK tool names: ${duplicates.sorted()}" }
        }
    }

    private val ownsRuntime = runtime == null
    private val codeModeRuntime = runtime ?: CodeModeRuntime(executionDispatcher = executionDispatcher)
    private val precomputedTools = if (delegatedToolsets.isEmpty()) {
        try {
            createTools(directTools)
        } catch (failure: Throwable) {
            if (ownsRuntime) codeModeRuntime.close()
            throw failure
        }
    } else {
        null
    }

    override suspend fun getTools(readonlyContext: ReadonlyContext?): List<BaseTool> {
        precomputedTools?.let { return it }
        val innerTools = directTools + delegatedToolsets.flatMap { it.getTools(readonlyContext) }
        return createTools(innerTools)
    }

    private fun createTools(innerTools: List<BaseTool>): List<BaseTool> {
        val duplicates = innerTools.groupBy { it.name }.filterValues { it.size > 1 }.keys
        require(duplicates.isEmpty()) { "Duplicate ADK tool names: ${duplicates.sorted()}" }
        val registry = innerTools.associateBy { it.name }
        return listOf(
            SearchToolsTool(registry, toolSearcher),
            ExecuteCodeTool(registry, codeModeRuntime, executionTimeout, maxToolCalls, maxResultBytes),
        )
    }

    override suspend fun processLlmRequest(toolContext: ToolContext, llmRequest: LlmRequest): LlmRequest {
        var request = llmRequest
        for (tool in directTools) request = tool.processLlmRequest(toolContext, request)
        for (toolset in delegatedToolsets) {
            request = toolset.processLlmRequest(toolContext, request)
            for (tool in toolset.getTools(toolContext)) request = tool.processLlmRequest(toolContext, request)
        }
        return request
    }

    override fun close() {
        delegatedToolsets.forEach(Toolset::close)
        if (ownsRuntime) codeModeRuntime.close()
    }
}

private class ExecuteCodeTool(
    private val registry: Map<String, BaseTool>,
    private val runtime: CodeModeRuntime,
    private val executionTimeout: Duration,
    private val maxToolCalls: Int,
    private val maxResultBytes: Int,
) : BaseTool(
    name = "execute_code",
    description = """
        Execute an async JavaScript function expression. The function receives a `tools` object;
        `await tools.call(name, args)` invokes a registered ADK tool and resolves to its response.
        Use JavaScript syntax and built-ins, including async/await, promises, arrays, objects,
        strings, numbers, and JSON. First call `search_tools` to find the tool and its argument
        schema. Return a JSON-compatible value. For example:
        `async tools => await tools.call('weather', { city: 'Oslo' })`.
        Each run has configured timeout, tool-call, and result-size limits. Host classes, I/O,
        and thread creation are unavailable.
    """.trimIndent(),
) {
    override fun declaration() = FunctionDeclaration(
        name = name,
        description = description,
        parameters = Schema(
            type = Type.OBJECT,
            properties = mapOf("code" to Schema(type = Type.STRING, description = "An async JavaScript function expression that accepts tools and returns a JSON-compatible value")),
            required = listOf("code"),
        ),
    )

    override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
        val source = args["code"] as? String ?: error("execute_code requires string argument 'code'")
        val callIds = AtomicInteger()
        val result = runtime.execute(
            source = source,
            timeout = executionTimeout,
            maxToolCalls = maxToolCalls,
            maxResultBytes = maxResultBytes,
        ) { name, input ->
            require(registry.containsKey(name)) { "Unknown ADK tool '$name'" }
            val call = FunctionCall(name = name, args = input, id = "code-${callIds.incrementAndGet()}")
            val event: Event = context.invocationContext.handleFunctionCalls(listOf(call), registry)
                ?: error("ADK did not return a response for '$name'")
            event.content?.parts?.mapNotNull { it.functionResponse?.response }?.lastOrNull()
                ?: mapOf("tool" to name, "status" to "completed")
        }
        return mapOf("result" to result.result, "toolCalls" to result.toolCalls)
    }
}
