package com.github.adowsky.adk.code.mode

import org.graalvm.polyglot.Context
import org.graalvm.polyglot.HostAccess
import org.graalvm.polyglot.io.IOAccess

/** A restricted GraalJS context with host access, I/O, and thread creation disabled. */
class JavaScriptIsolate : AutoCloseable {
    private val context = Context.newBuilder("js")
        .allowHostAccess(HostAccess.NONE)
        .allowHostClassLookup { false }
        .allowIO(IOAccess.NONE)
        .allowCreateThread(false)
        .build()

    fun evaluate(source: String): String = context.eval("js", source).toString()

    override fun close() = context.close(true)
}
