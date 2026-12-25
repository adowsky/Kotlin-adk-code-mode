package com.github.adowsky.adk.code.mode

import com.google.adk.kt.agents.ReadonlyContext
import com.google.adk.kt.events.Event
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.tools.Toolset
import com.google.adk.kt.types.FunctionCall
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.future.future
import org.graalvm.polyglot.Engine
import org.graalvm.polyglot.HostAccess
import org.graalvm.polyglot.Source
import org.graalvm.polyglot.Value
import org.graalvm.polyglot.proxy.ProxyExecutable

private val codeTimeoutScheduler = Executors.newSingleThreadScheduledExecutor { r ->
    Thread(r, "graal-code-timeout").apply { isDaemon = true }
}

/** Replaces an agent's visible tools with one JS entry point while retaining their ADK dispatch. */
class CodeModeToolset(
    private val directTools: List<BaseTool>,
    private val delegatedToolsets: List<Toolset> = emptyList(),
    private val engine: Engine = Engine.create(),
    private val executionTimeout: Duration = 15.seconds,
    private val maxToolCalls: Int = 32,
    private val maxResultBytes: Int = 64 * 1024,
    private val toolSearcher: ToolSearcher = Bm25ToolSearcher(),
) : Toolset {
    init {
        require(executionTimeout.isFinite() && executionTimeout > Duration.ZERO) {
            "executionTimeout must be finite and greater than zero"
        }
    }

    override suspend fun getTools(readonlyContext: ReadonlyContext?): List<BaseTool> {
        val innerTools = directTools + delegatedToolsets.flatMap { it.getTools(readonlyContext) }
        val duplicates = innerTools.groupBy { it.name }.filterValues { it.size > 1 }.keys
        require(duplicates.isEmpty()) { "Duplicate ADK tool names: ${duplicates.sorted()}" }
        val registry = innerTools.associateBy { it.name }
        return listOf(
            SearchToolsTool(registry, toolSearcher),
            ExecuteCodeTool(registry, engine, executionTimeout, maxToolCalls, maxResultBytes),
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
        engine.close()
    }
}

private class SearchToolsTool(
    private val registry: Map<String, BaseTool>,
    private val toolSearcher: ToolSearcher,
) : BaseTool(
    name = "search_tools",
    description = "Search tools available to execute_code by name, description, or schema.",
) {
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
        val descriptors = registry.values.map { tool ->
            ToolDescriptor(
                name = tool.name,
                description = tool.description,
                schema = tool.declaration()?.parameters.toString(),
            )
        }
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
    private val engine: Engine,
    private val executionTimeout: Duration,
    private val maxToolCalls: Int,
    private val maxResultBytes: Int,
) : BaseTool(
    name = "execute_code",
    description = "Run JavaScript with GraalJS. Discover tools with search_tools, then call them using await tools.call(name, args).",
) {
    override fun declaration() = com.google.adk.kt.types.FunctionDeclaration(
        name = name,
        description = description,
        parameters = com.google.adk.kt.types.Schema(
            type = com.google.adk.kt.types.Type.OBJECT,
            properties = mapOf("code" to com.google.adk.kt.types.Schema(type = com.google.adk.kt.types.Type.STRING, description = "JavaScript source")),
            required = listOf("code"),
        ),
    )

    override suspend fun run(context: ToolContext, args: Map<String, Any?>): Any {
        val code = args["code"] as? String ?: error("execute_code requires string argument 'code'")
        val calls = AtomicInteger()
        var current: Map<String, Any?>? = null
        val scope = CoroutineScope(currentCoroutineContext())
        val bridge = ProxyExecutable { values ->
            require(calls.incrementAndGet() <= maxToolCalls) { "Tool-call limit ($maxToolCalls) exceeded" }
            val name = values.getOrNull(0)?.asString() ?: error("tools.call requires a tool name")
            val input = values.getOrNull(1)?.let(::toKotlinMap) ?: emptyMap()
            require(registry.containsKey(name)) { "Unknown ADK tool '$name'" }
            val call = FunctionCall(name = name, args = input, id = "code-${calls.get()}")
            scope.future {
                val event: Event =
                context.invocationContext.handleFunctionCalls(listOf(call), registry)
                    ?: error("ADK did not return a response for '$name'")
                event.content?.parts?.mapNotNull { it.functionResponse?.response }?.lastOrNull()
                    ?: mapOf("tool" to name, "status" to "completed")
            }
        }

        val contextBuilder = org.graalvm.polyglot.Context.newBuilder("js")
            .engine(engine)
            .allowHostAccess(HostAccess.NONE)
            .allowHostClassLookup { false }
            .allowIO(org.graalvm.polyglot.io.IOAccess.NONE)
            .allowCreateThread(false)
        val guest = contextBuilder.build()
        val timeoutTask = codeTimeoutScheduler.schedule(
            { runCatching { guest.close(true) } },
            executionTimeout.inWholeNanoseconds,
            TimeUnit.NANOSECONDS,
        )
        try {
            guest.getBindings("js").putMember("__adkCall", bridge)
            val completion = CompletableFuture<Any?>()
            guest.getBindings("js").putMember("__resolve", ProxyExecutable { values ->
                completion.complete(values.firstOrNull()?.let(::valueToKotlin))
                null
            })
            guest.getBindings("js").putMember("__reject", ProxyExecutable { values ->
                completion.completeExceptionally(IllegalStateException(values.firstOrNull()?.toString() ?: "JavaScript rejected"))
                null
            })
            val wrapped = "const tools = Object.freeze({ call: (name, args = {}) => __adkCall(name, args) });\n" +
                "Promise.resolve((async () => {\n$code\n})()).then(__resolve, __reject);"
            guest.eval(Source.create("js", wrapped))
            val value = completion.get(executionTimeout.inWholeNanoseconds, TimeUnit.NANOSECONDS)?.toString() ?: "null"
            require(value.toByteArray(Charsets.UTF_8).size <= maxResultBytes) { "Code result exceeds $maxResultBytes bytes" }
            return mapOf("result" to value, "toolCalls" to calls.get())
        } finally {
            timeoutTask.cancel(false)
            guest.close(true)
        }
    }

    private fun toKotlinMap(value: Value): Map<String, Any?> {
        require(value.hasMembers()) { "tools.call args must be a plain object" }
        return value.memberKeys.associateWith { key -> valueToKotlin(value.getMember(key)) }
    }

    private fun valueToKotlin(value: Value): Any? = when {
        value.isNull -> null
        value.isBoolean -> value.asBoolean()
        value.isString -> value.asString()
        value.fitsInLong() -> value.asLong()
        value.fitsInDouble() -> value.asDouble()
        value.hasArrayElements() -> (0 until value.arraySize).map { valueToKotlin(value.getArrayElement(it)) }
        value.hasMembers() -> value.memberKeys.associateWith { valueToKotlin(value.getMember(it)) }
        else -> error("Only JSON-compatible tool arguments are supported")
    }
}
