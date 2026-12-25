package com.github.adowsky.adk.code.mode

import com.google.adk.kt.agents.ReadonlyContext
import com.google.adk.kt.events.Event
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.tools.Toolset
import com.google.adk.kt.types.FunctionCall
import java.util.concurrent.atomic.AtomicInteger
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
    private val codeModeRuntime = runtime ?: CodeModeRuntime()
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

private class SearchToolsTool(
    registry: Map<String, BaseTool>,
    private val toolSearcher: ToolSearcher,
) : BaseTool(
    name = "search_tools",
    description = "Search tools available to execute_code by name, description, or schema.",
) {
    private val descriptors = registry.values.map { tool ->
        ToolDescriptor(
            name = tool.name,
            description = tool.description,
            schema = tool.declaration()?.parameters.toString(),
        )
    }

    override fun declaration() = com.google.adk.kt.types.FunctionDeclaration(
        name = name,
        description = description,
        parameters = com.google.adk.kt.types.Schema(
            type = com.google.adk.kt.types.Type.OBJECT,
            properties = mapOf("query" to com.google.adk.kt.types.Schema(type = com.google.adk.kt.types.Type.STRING)),
            required = listOf("query"),
        ),
    )

    override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
        val query = args["query"] as? String ?: error("search_tools requires string argument 'query'")
        return toolSearcher.search(query, descriptors).map { result ->
            mapOf(
                "name" to result.tool.name,
                "description" to result.tool.description,
                "schema" to result.tool.schema,
                "score" to result.score,
            )
        }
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
    description = "Run an async JavaScript function with GraalJS. Provide a function expression that accepts tools, such as async tools => await tools.call(name, args). Discover tools with search_tools first.",
) {
    override fun declaration() = com.google.adk.kt.types.FunctionDeclaration(
        name = name,
        description = description,
        parameters = com.google.adk.kt.types.Schema(
            type = com.google.adk.kt.types.Type.OBJECT,
            properties = mapOf("code" to com.google.adk.kt.types.Schema(type = com.google.adk.kt.types.Type.STRING, description = "Async JavaScript function expression accepting the tools object")),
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
