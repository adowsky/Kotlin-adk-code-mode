package com.github.adowsky.adk.code.mode

import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type

/** ADK tool that searches the tools exposed to Code Mode. */
internal class SearchToolsTool(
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

    override fun declaration() = FunctionDeclaration(
        name = name,
        description = description,
        parameters = Schema(
            type = Type.OBJECT,
            properties = mapOf("query" to Schema(type = Type.STRING)),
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
