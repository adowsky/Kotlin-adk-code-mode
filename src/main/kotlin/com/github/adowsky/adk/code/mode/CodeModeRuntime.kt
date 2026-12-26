package com.github.adowsky.adk.code.mode

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.future.await
import kotlinx.coroutines.future.future
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.graalvm.polyglot.Context
import org.graalvm.polyglot.Engine
import org.graalvm.polyglot.HostAccess
import org.graalvm.polyglot.Source
import org.graalvm.polyglot.Value
import org.graalvm.polyglot.io.IOAccess
import org.graalvm.polyglot.proxy.ProxyExecutable
import org.graalvm.polyglot.proxy.ProxyObject

private val defaultCodeTimeoutScheduler = ScheduledThreadPoolExecutor(
    maxOf(2, Runtime.getRuntime().availableProcessors().coerceAtMost(4)),
    { runnable -> Thread(runnable, "graal-code-timeout").apply { isDaemon = true } },
).apply { removeOnCancelPolicy = true }

data class CodeExecutionResult(
    val result: String,
    val toolCalls: Int,
)

/** Shared GraalJS engine and dispatcher for isolated Code Mode executions. */
class CodeModeRuntime(
    engine: Engine? = null,
    private val executionDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val timeoutScheduler: ScheduledExecutorService = defaultCodeTimeoutScheduler,
) : AutoCloseable {
    private val ownsEngine = engine == null
    private val engine = engine ?: Engine.create()
    suspend fun execute(
        source: String,
        timeout: Duration,
        maxToolCalls: Int,
        maxResultBytes: Int,
        callTool: suspend (name: String, args: Map<String, Any?>) -> Any?,
    ): CodeExecutionResult {
        require(timeout.isFinite() && timeout > Duration.ZERO) { "timeout must be finite and greater than zero" }
        require(maxToolCalls > 0) { "maxToolCalls must be positive" }
        require(maxResultBytes > 0) { "maxResultBytes must be positive" }

        val callerScope = CoroutineScope(currentCoroutineContext())
        return withContext(executionDispatcher) {
            val calls = AtomicInteger()
            val startedAt = TimeSource.Monotonic.markNow()
            val guest = Context.newBuilder("js")
                .engine(engine)
                .allowHostAccess(HostAccess.NONE)
                .allowHostClassLookup { false }
                .allowIO(IOAccess.NONE)
                .allowCreateThread(false)
                .build()
            var timeoutTask: ScheduledFuture<*>? = null
            try {
                val remainingBeforeSchedule = timeout - startedAt.elapsedNow()
                timeoutTask = timeoutScheduler.schedule(
                    { runCatching { guest.close(true) } },
                    remainingBeforeSchedule.inWholeNanoseconds.coerceAtLeast(0L),
                    TimeUnit.NANOSECONDS,
                )
                val completion = CompletableFuture<Any?>()
                val callToolBridge = ProxyExecutable { values ->
                    require(calls.incrementAndGet() <= maxToolCalls) {
                        "Tool-call limit ($maxToolCalls) exceeded"
                    }
                    val name = values.getOrNull(0)?.asString()
                        ?: error("tools.call requires a tool name")
                    val args = values.getOrNull(1)?.let { toKotlinMap(it, maxResultBytes) } ?: emptyMap()
                    callerScope.future { callTool(name, args) }
                }
                val resolveBridge = ProxyExecutable { values ->
                    try {
                        completion.complete(
                            values.firstOrNull()?.let { valueToKotlin(it, ValueConversionBudget(maxResultBytes)) },
                        )
                    } catch (failure: Throwable) {
                        completion.completeExceptionally(failure)
                    }
                    null
                }
                val rejectBridge = ProxyExecutable { values ->
                    completion.completeExceptionally(
                        IllegalStateException(values.firstOrNull()?.toString() ?: "JavaScript rejected"),
                    )
                    null
                }
                val codeFunction = guest.eval(Source.create("js", source))
                require(codeFunction.canExecute()) {
                    "execute_code expects a JavaScript function expression that accepts tools"
                }
                val tools = ProxyObject.fromMap(mapOf("call" to callToolBridge))
                val execution = codeFunction.execute(tools)
                require(execution.hasMember("then")) {
                    "execute_code expects an async JavaScript function expression"
                }
                execution.invokeMember("then", resolveBridge, rejectBridge)

                val remaining = timeout - startedAt.elapsedNow()
                val result = withTimeout(remaining) { completion.await() }?.toString() ?: "null"
                require(result.toByteArray(Charsets.UTF_8).size <= maxResultBytes) {
                    "Code result exceeds $maxResultBytes bytes"
                }
                CodeExecutionResult(result = result, toolCalls = calls.get())
            } finally {
                timeoutTask?.cancel(false)
                guest.close(true)
            }
        }
    }

    override fun close() {
        if (ownsEngine) engine.close()
    }

    private fun toKotlinMap(value: Value, maxBytes: Int): Map<String, Any?> {
        require(value.hasMembers()) { "tools.call args must be a plain object" }
        val budget = ValueConversionBudget(maxBytes)
        budget.visit(depth = 0)
        val keys = value.memberKeys
        budget.checkCollectionSize(keys.size)
        return keys.associate { key ->
            budget.consumeString(key)
            key to valueToKotlin(value.getMember(key), budget, depth = 1)
        }
    }

    private fun valueToKotlin(value: Value, budget: ValueConversionBudget, depth: Int = 0): Any? {
        budget.visit(depth)
        return when {
            value.isNull -> null.also { budget.consumeBytes(4) }
            value.isBoolean -> value.asBoolean().also { budget.consumeBytes(if (it) 4 else 5) }
            value.isString -> value.asString().also(budget::consumeString)
            value.fitsInLong() -> value.asLong().also { budget.consumeString(it.toString()) }
            value.fitsInDouble() -> value.asDouble().also { budget.consumeString(it.toString()) }
            value.hasArrayElements() -> {
                val size = value.arraySize
                budget.checkCollectionSize(size)
                (0 until size).map { index -> valueToKotlin(value.getArrayElement(index), budget, depth + 1) }
            }
            value.hasMembers() -> {
                val keys = value.memberKeys
                budget.checkCollectionSize(keys.size)
                keys.associate { key ->
                    budget.consumeString(key)
                    key to valueToKotlin(value.getMember(key), budget, depth + 1)
                }
            }
            else -> error("Only JSON-compatible tool arguments are supported")
        }
    }
}

private class ValueConversionBudget(private val maxBytes: Int) {
    // A budget is created per conversion and used only by that synchronous traversal.
    private var nodes = 0
    private var bytes = 0

    fun visit(depth: Int) {
        require(depth <= MAX_DEPTH) { "JavaScript value exceeds maximum nesting depth ($MAX_DEPTH)" }
        nodes++
        require(nodes <= MAX_NODES) { "JavaScript value exceeds maximum node count ($MAX_NODES)" }
        consumeBytes(1)
    }

    fun checkCollectionSize(size: Long) {
        require(size <= MAX_NODES - nodes) { "JavaScript value exceeds maximum node count ($MAX_NODES)" }
    }

    fun checkCollectionSize(size: Int) = checkCollectionSize(size.toLong())

    fun consumeString(value: String) {
        val remainingBytes = maxBytes - bytes
        require(value.length <= remainingBytes) { "JavaScript value exceeds $maxBytes bytes" }
        consumeBytes(value.toByteArray(Charsets.UTF_8).size)
    }

    fun consumeBytes(size: Int) {
        require(size <= maxBytes - bytes) { "JavaScript value exceeds $maxBytes bytes" }
        bytes += size
    }

    private companion object {
        const val MAX_DEPTH = 64
        const val MAX_NODES = 16_384
    }
}
