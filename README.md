# Kotlin ADK + GraalJS

A Kotlin/JVM starter using Google's Agent Development Kit (ADK) and GraalVM's
JavaScript engine. The JavaScript example runs in a restricted `Context`, with
host access, host class lookup, I/O, and thread creation disabled.

## Requirements

- JDK 21+
- Gradle 8.7 or newer

## Run

```sh
gradle run
```

The starter constructs an ADK `LlmAgent` and evaluates `1 + 1` in its own
JavaScript context. To make model requests, configure the credentials required
by your chosen ADK model provider (for Gemini, set `GOOGLE_API_KEY`).

Each isolate is a separate GraalJS context. Close it with `use { ... }` when
finished. This configuration restricts JavaScript access to host capabilities;
it is a useful isolation boundary for guest code, but it does not replace
process or operating system level isolation for hostile workloads.
