# Kotlin ADK Code Mode

Kotlin ADK Code Mode is a JVM project that demonstrates a library-style Code Mode
toolset for the Google Agent Development Kit (ADK) for Kotlin. It exposes an
agent's ADK tools through two model-facing tools: `search_tools` for discovering
available tools and `execute_code` for invoking them from JavaScript running in
GraalJS Community Edition.

The toolset supports direct ADK tools and delegated toolsets. JavaScript tool
calls are asynchronous and use the ADK invocation context, so existing tool
implementations keep their normal dispatch behavior.

## Features

- GraalJS Community Edition embedded in a standard JVM.
- Configurable execution timeout, tool-call limit, and result-size limit.
- Tool discovery using BM25 over tool names, descriptions, and schemas.
- Public search interfaces for custom ranking and tokenization.
- Coroutine-based dispatch for asynchronous ADK tools.

## Requirements

- JDK 25.
- A writable `GRADLE_USER_HOME` directory.
- `GOOGLE_API_KEY` to run the example agent.

## Build and run

Run the test suite:

```bash
./gradlew test
```

Start the example ADK agent:

```bash
export GOOGLE_API_KEY="your-key"
./gradlew run
```

The example agent uses `CodeModeToolset` to expose its time service through Code
Mode. The time service returns an example response; it does not query a live time
service.

## Library usage

Create a code-mode toolset from the tools that should be available to JavaScript:

```kotlin
import com.github.adowsky.adk.code.mode.CodeModeRuntime
import com.github.adowsky.adk.code.mode.CodeModeToolset
import kotlin.time.Duration.Companion.seconds

val runtime = CodeModeRuntime()
val codeMode = CodeModeToolset(
    directTools = tools,
    runtime = runtime,
    executionTimeout = 15.seconds,
    maxToolCalls = 32,
    maxResultBytes = 64 * 1024,
)
```

Add the toolset to an ADK `LlmAgent`. The model can search for a tool by calling
`search_tools` with a query. It can then call that tool from JavaScript:

```javascript
async tools => {
  return await tools.call("tool_name", { value: "example" });
}
```

The `tools` object only exposes `call(name, args)`. Calls are routed to registered
ADK tools, and the JavaScript execution is limited by the configured timeout,
call count, and result size. A toolset creates and owns a runtime if `runtime`
is omitted. When a runtime is provided, the caller owns it and should close it
after all toolsets using it have stopped. The runtime shares one GraalJS engine
across executions while creating a fresh context for each script.

JavaScript runs on the configurable `executionDispatcher`, which defaults to
`Dispatchers.Default`. Tool calls suspend while ADK handles them, rather than
blocking the JavaScript worker on a future. When `CodeModeToolset` creates its
own runtime, pass `executionDispatcher` to the toolset constructor to select a
dispatcher. When you provide a runtime, pass the dispatcher to
`CodeModeRuntime` instead.

Timeout-triggered context closures use a separate shared scheduled pool with two
to four daemon workers by default. It is separate because context cancellation
can take longer than scheduling a deadline. Applications can inject a
`ScheduledExecutorService` through `CodeModeRuntime` when they need to manage
that pool themselves.

## Tool search

`CodeModeToolset` uses `Bm25ToolSearcher` by default. It requires no embedding
model, network access, or additional dependency. Configure its result count,
BM25 parameters, or tokenizer as needed:

```kotlin
import com.github.adowsky.adk.code.mode.Bm25ToolSearchConfig
import com.github.adowsky.adk.code.mode.Bm25ToolSearcher
import com.github.adowsky.adk.code.mode.CodeModeRuntime
import com.github.adowsky.adk.code.mode.CodeModeToolset
import com.github.adowsky.adk.code.mode.DefaultToolSearchTokenizer
import kotlin.time.Duration.Companion.seconds

val searcher = Bm25ToolSearcher(
    Bm25ToolSearchConfig(
        topK = 5,
        k1 = 1.2,
        b = 0.75,
        tokenizer = DefaultToolSearchTokenizer,
    ),
)

val runtime = CodeModeRuntime()
val codeMode = CodeModeToolset(
    directTools = tools,
    runtime = runtime,
    executionTimeout = 15.seconds,
    toolSearcher = searcher,
)
```

`ToolSearcher` is the extension point for a different ranking strategy.
Implementations receive `ToolDescriptor` values containing a tool's name,
description, and schema, and return ranked `ToolSearchResult` values. A custom
`ToolSearchTokenizer` can normalize terms or add domain-specific aliases. The
default BM25 search is lexical and does not infer meaning between unrelated
words.

For Lucene-backed analysis and ranking, pass `LuceneToolSearcher` explicitly:

```kotlin
val codeMode = CodeModeToolset(
    directTools = tools,
    toolSearcher = LuceneToolSearcher(
        LuceneToolSearchConfig(
            topK = 5,
            analyzer = LuceneToolAnalyzer.ENGLISH,
            nameBoost = 3.0f,
            descriptionBoost = 1.5f,
            schemaBoost = 0.5f,
        ),
    ),
)
```

`LuceneToolSearcher` builds a temporary in-memory index for each search. Its
English analyzer applies English stemming and stop words. `STANDARD` selects
Lucene's general-purpose analyzer without English stemming. This option adds
Lucene's `lucene-analysis-common` dependency, which brings in `lucene-core`.

For a fixed direct tool list, the toolset and search descriptors are prepared
once and reused. Delegated toolsets are queried per ADK context because they may
provide context-dependent tools.

`CodeModeRuntime` is the single JavaScript execution abstraction. It owns or
wraps a shared GraalJS engine, runs each script in a fresh context, and exposes
the restricted `tools.call(name, args)` bridge to registered ADK tools. Its
dispatcher is configurable for applications that need a custom execution pool.

## JavaScript access controls

Each execution gets a GraalJS context with host access, host class lookup, I/O,
and thread creation disabled. The context is closed when execution completes or
the timeout expires. These restrictions limit guest access but do not provide
operating-system process isolation for untrusted code.

## License

This project is licensed under MITNC-1.1. See [LICENSE](LICENSE) for the full
terms. The license includes restrictions related to Anthropic and actions it
supports.
