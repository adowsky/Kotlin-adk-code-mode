import org.graalvm.polyglot.Context
import org.graalvm.polyglot.HostAccess
import org.graalvm.polyglot.io.IOAccess

/** A restricted GraalJS context. Create one instance per isolated execution. */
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
