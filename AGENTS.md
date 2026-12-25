# Repository Guidelines

## Language

- Write repository documentation, source comments, user-facing strings, examples,
  and other human-readable project text in English.
- Keep code identifiers and API names clear and consistent with the existing
  Kotlin and ADK conventions.

## Project documentation

- Keep `README.md` as maintained documentation describing the project, its
  supported behavior, configuration, and usage.
- Do not use `README.md` as a work log, planning document, scratchpad, or record
  of agent activity. Put durable contributor instructions in `AGENTS.md` and
  task planning in the relevant issue or pull request.
- Keep README examples aligned with the public API and current implementation.
- Document limitations accurately, especially around JavaScript isolation and
  tool-search behavior.

## Library design

- Preserve replaceable interfaces and configuration points for behavior that
  consumers may want to customize.
- Keep defaults lightweight and avoid adding dependencies without a clear need.
- Preserve existing public API behavior when making additive changes; avoid
  changing positional constructor parameters unnecessarily.
- Represent timeouts and other time values with `kotlin.time.Duration` and
  explicit unit extensions instead of bare numeric values.
- Use `CodeModeRuntime` as the shared GraalJS execution abstraction. Reuse its
  engine across toolsets and close caller-owned runtimes at the application
  boundary; toolsets must not close runtimes they do not own.
- Keep suspendable ADK dispatch non-blocking. Do not wait on futures with
  blocking `get()` from coroutine-based tool execution.
- Keep timeout cancellation separate from the JavaScript dispatcher and use a
  scheduled pool so a slow context close cannot hold up every other deadline.
- Do not expose ADK internals through the public API when a small library-owned
  type can represent the required data.

## Kotlin and tests

- Follow the existing Kotlin style and keep implementation details private unless
  consumers need them as extension points.
- Add or update tests when behavior changes, and use the Gradle wrapper to run
  the relevant checks when requested or needed to verify a code change.
- Keep test names and test descriptions in English.
