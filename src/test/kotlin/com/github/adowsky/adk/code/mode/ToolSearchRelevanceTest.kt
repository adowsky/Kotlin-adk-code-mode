package com.github.adowsky.adk.code.mode

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.system.measureNanoTime
import org.junit.jupiter.api.Assumptions.assumeTrue

class ToolSearchRelevanceTest {
    private val toolSpecs = toolSpecsText.trimIndent().lines().map { line ->
        val (name, description, request) = line.split('|', limit = 3)
        ToolSpec(name, description, request)
    }
    private val tools = toolSpecs.map { ToolDescriptor(it.name, it.description, schemaFor(it.name)) }
    private val relevanceCases = toolSpecs.flatMap { spec ->
        requestContexts.getValue(spec.name.substringBefore('_')).map { context ->
            RelevanceCase("${spec.request} $context", spec.name)
        }
    }

    @Test
    fun `given MCP inspired catalog when using lightweight searcher then relevance clears baseline`() {
        // Given
        val searcher = Bm25ToolSearcher()

        // When and Then
        assertSearchQuality(searcher)
    }

    @Test
    fun `given MCP inspired catalog when using Lucene searcher then relevance clears baseline`() {
        // Given
        val searcher = LuceneToolSearcher()

        // When and Then
        assertSearchQuality(searcher)
    }

    @Test
    fun `given local MiniLM ONNX models when benchmarking hybrid search then report quality and CPU latency`() {
        // Given
        val embeddingModelPath = System.getenv("MINILM_EMBEDDING_MODEL")
        val rerankerModelPath = System.getenv("MINILM_RERANKER_MODEL")
        val vocabularyPath = System.getenv("MINILM_VOCAB")
        assumeTrue(
            !embeddingModelPath.isNullOrBlank() && !rerankerModelPath.isNullOrBlank() && !vocabularyPath.isNullOrBlank(),
            "Set MINILM_EMBEDDING_MODEL, MINILM_RERANKER_MODEL, and MINILM_VOCAB to run the real-model benchmark",
        )
        val config = OnnxMiniLmCpuConfig(
            embeddingModelPath = java.nio.file.Path.of(requireNotNull(embeddingModelPath)),
            rerankerModelPath = java.nio.file.Path.of(requireNotNull(rerankerModelPath)),
            vocabularyPath = java.nio.file.Path.of(requireNotNull(vocabularyPath)),
            intraOpThreads = 2,
        )
        val model: OnnxMiniLmCpuModel
        val startupNanos = measureNanoTime { model = OnnxMiniLmCpuModel(config) }
        val searcher = HybridToolSearcher(
            lexicalSearcher = Bm25ToolSearcher(Bm25ToolSearchConfig(topK = 32)),
            embeddingModel = model,
            reranker = CrossEncoderToolReranker(model, candidateLimit = 16),
            config = HybridToolSearchConfig(topK = 8, candidateLimit = 32, rerankCandidateLimit = 16),
        )
        var top1Hits = 0
        var top3Hits = 0
        var top8Hits = 0

        // When
        val firstSearchNanos = measureNanoTime {
            val result = searcher.search(relevanceCases.first().query, tools)
            if (result.firstOrNull()?.tool?.name == relevanceCases.first().expectedToolName) top1Hits++
            if (result.take(3).any { it.tool.name == relevanceCases.first().expectedToolName }) top3Hits++
            if (result.any { it.tool.name == relevanceCases.first().expectedToolName }) top8Hits++
        }
        val steadyStateNanos = relevanceCases.drop(1).map { relevanceCase ->
            measureNanoTime {
                val result = searcher.search(relevanceCase.query, tools)
                if (result.firstOrNull()?.tool?.name == relevanceCase.expectedToolName) top1Hits++
                if (result.take(3).any { it.tool.name == relevanceCase.expectedToolName }) top3Hits++
                if (result.any { it.tool.name == relevanceCase.expectedToolName }) top8Hits++
            }
        }.sorted()

        // Then
        val p50Millis = steadyStateNanos[steadyStateNanos.size / 2] / 1_000_000.0
        val p95Millis = steadyStateNanos[(steadyStateNanos.size * 95 / 100).coerceAtMost(steadyStateNanos.lastIndex)] /
            1_000_000.0
        println(
            "MiniLM CPU benchmark: startup=${startupNanos / 1_000_000.0}ms, " +
                "firstSearch=${firstSearchNanos / 1_000_000.0}ms, steady p50=${p50Millis}ms, " +
                "p95=${p95Millis}ms, top1=$top1Hits/1000, hit@3=$top3Hits/1000, hit@8=$top8Hits/1000",
        )
        model.close()
    }

    private fun assertSearchQuality(searcher: ToolSearcher) {
        assertEquals(100, tools.size, "The MCP inspired catalog must contain exactly 100 tools")
        assertEquals(100, tools.map { it.name }.toSet().size, "Tool names must be unique")
        assertEquals(1000, relevanceCases.size, "The benchmark must contain exactly 1000 queries")
        assertEquals(1000, relevanceCases.map { it.query }.toSet().size, "Queries must be unique")

        var top1Hits = 0
        var top3Hits = 0
        var top8Hits = 0
        val hitCountsByServer = mutableMapOf<String, Int>()
        val caseCountsByServer = mutableMapOf<String, Int>()
        val top8MissesByServer = mutableMapOf<String, MutableList<String>>()
        val failures = relevanceCases.mapNotNull { relevanceCase ->
            val results = searcher.search(relevanceCase.query, tools)
            val top3Names = results.take(3).joinToString { it.tool.name }
            val top1Match = results.firstOrNull()?.tool?.name == relevanceCase.expectedToolName
            val top3Match = results.take(3).any { it.tool.name == relevanceCase.expectedToolName }
            val top8Match = results.take(8).any { it.tool.name == relevanceCase.expectedToolName }
            val server = relevanceCase.expectedToolName.substringBefore('_')
            caseCountsByServer[server] = (caseCountsByServer[server] ?: 0) + 1
            if (top1Match) top1Hits++
            if (top3Match) top3Hits++
            if (top8Match) {
                top8Hits++
                hitCountsByServer[server] = (hitCountsByServer[server] ?: 0) + 1
            } else {
                top8MissesByServer.getOrPut(server) { mutableListOf() }
                    .add("${relevanceCase.query} => ${relevanceCase.expectedToolName}")
            }
            if (top1Match && top3Match) null
            else "'${relevanceCase.query}' expected '${relevanceCase.expectedToolName}', got [$top3Names]"
        }

        val top1Rate = top1Hits.toDouble() / relevanceCases.size
        val top3Rate = top3Hits.toDouble() / relevanceCases.size
        val top8Rate = top8Hits.toDouble() / relevanceCases.size
        println(
            "${searcher::class.simpleName}: Top-1 $top1Hits/${relevanceCases.size}; " +
                "hit@3 $top3Hits/${relevanceCases.size}; hit@8 $top8Hits/${relevanceCases.size}",
        )
        val serverHitRates = caseCountsByServer.toSortedMap().mapValues { (server, total) ->
            "${hitCountsByServer[server] ?: 0}/$total"
        }
        println("${searcher::class.simpleName} hit@8 by server: $serverHitRates")
        println(
            "${searcher::class.simpleName} top-8 miss samples: " +
                top8MissesByServer.toSortedMap().mapValues { (_, misses) -> misses.take(2) },
        )
        assertTrue(
            top1Rate >= minimumTop1Rate,
            "Top-1 $top1Hits/${relevanceCases.size}; hit@3 $top3Hits/${relevanceCases.size}; " +
                "hit@8 $top8Hits/${relevanceCases.size}; " +
                "minimum top-1 is $minimumTop1Rate. Misses: $failures",
        )
        assertTrue(
            top3Rate >= minimumTop3Rate,
            "Hit@3 $top3Hits/${relevanceCases.size} is below $minimumTop3Rate. Misses: $failures",
        )
        assertTrue(
            top8Rate >= minimumTop8Rate,
            "Hit@8 $top8Hits/${relevanceCases.size} is below $minimumTop8Rate. Misses: $failures",
        )
    }

    private data class ToolSpec(
        val name: String,
        val description: String,
        val request: String,
    )

    private data class RelevanceCase(
        val query: String,
        val expectedToolName: String,
    )

    private fun schemaFor(toolName: String): String = when (toolName.substringBefore('_')) {
        "filesystem" -> "path filePath pattern glob excludePatterns depth head tail line range"
        "git" -> "repo_path repository branch target revision files context_lines"
        "github" -> "owner repo number issue_number pull_number branch state title body labels"
        "playwright" -> "url target element text fields selector option key file path"
        "chrome" -> "pageId url uid filePath format selector expression requestId"
        "context7" -> "libraryName libraryId query version language repo symbol path glob"
        "netdata" -> "node context instance dimensions labels metric from after before duration function"
        "azure" -> "organization project team workItemId repository pullRequestId query iteration"
        "memory" -> "entity name observations relations source target"
        "gdrive" -> "query fileId folderId mimeType modifiedTime owner"
        "postgres" -> "sql schema table column type relation"
        "markitdown" -> "uri url file type markdown"
        "slack" -> "channel channelId text user ts thread_ts emoji"
        else -> ""
    }

    private companion object {
        const val minimumTop1Rate = 0.25
        const val minimumTop3Rate = 0.50
        const val minimumTop8Rate = 0.70

        // These are synthesized tool descriptions, not copies of upstream MCP schemas.
        // Families follow the MCP Registry and public server tool catalogs:
        // modelcontextprotocol/servers, github/github-mcp-server, microsoft/playwright-mcp,
        // ChromeDevTools/chrome-devtools-mcp, upstash/context7, netdata/netdata,
        // microsoft/azure-devops-mcp, and microsoft/markitdown.
        val requestContexts = mapOf(
            "filesystem" to listOf(
                "using path /workspace/shop/src/Main.kt", "using path /workspace/shop/docs",
                "using path ./config/staging.yaml", "using path /workspace/shop/README.md",
                "using path /workspace/shop/test-results", "using path ./packages/api/src",
                "using path /workspace/shop/.env.example", "using path ./logs/server-2026-03.log",
                "using path /workspace/shop/assets/logo.svg", "using path /workspace/shop",
            ),
            "git" to listOf(
                "in repository /workspace/shop", "on branch feature/oauth", "against origin/main",
                "for commit a81c22f", "in the working tree at /workspace/api", "on branch release/2.4",
                "for the staged files only", "between v1.8.0 and v1.9.0", "in repository ~/src/checkout",
                "without changing the worktree",
            ),
            "github" to listOf(
                "in acme/payments", "for repository octo-labs/agent-kit", "on issue #418 in acme/web",
                "for pull request #72 in acme/api", "on branch feature/session-refresh", "in the platform-tools repository",
                "for release v2.4.1", "owned by the acme organization", "for issue 991 assigned to me",
                "in repository northwind/mobile",
            ),
            "playwright" to listOf(
                "at https://staging.example.test/login", "on the checkout page", "in the browser tab with the signup form",
                "at https://shop.example.test/cart", "on the page after the redirect", "in the account settings dialog",
                "at https://docs.example.test/search?q=api", "on the visible submit button", "in the file upload form",
                "after the page finishes loading",
            ),
            "chrome" to listOf(
                "on page id 1", "for https://app.example.test/dashboard", "using the latest page snapshot",
                "from the active Chrome tab", "for request id 42", "while tracing the checkout interaction",
                "on page id 3 after navigation", "for the console errors from this reload", "with a full-page capture",
                "for the slow product page request",
            ),
            "context7" to listOf(
                "for Next.js version 16", "using the /prisma/prisma library id", "for the React server components API",
                "in Kotlin examples for Ktor", "for the latest PostgreSQL client docs", "in the /vercel/next.js repository",
                "for version 5.4.0 of the SDK", "about configuring middleware", "for the createClient symbol",
                "inside the src/router directory",
            ),
            "netdata" to listOf(
                "on node prod-db-3 over the last 30 minutes", "for the checkout service in production",
                "between 14:00 and 14:30 UTC", "on host edge-eu-2", "for the database connection pool context",
                "during incident INC-2041", "on every node in the payments cluster", "for the previous seven days",
                "with dimensions grouped by instance", "on the worker node that raised alert 311",
            ),
            "azure" to listOf(
                "in the Contoso project", "for team Fabrikam in the current sprint", "for work item 12345",
                "in organization contoso-dev", "for repository web-portal", "on pull request 72 in project Payments",
                "for active bugs assigned to my team", "in the Features backlog for iteration Sprint 18",
                "for the current user in project Platform", "with the latest work item revision",
            ),
            "memory" to listOf(
                "for the billing gateway entity", "about the staging endpoint and port 8443",
                "linking worker-service to redis-cache", "in the saved project architecture graph",
                "matching the customer migration note", "for the retired test environment", "about the owner of checkout-api",
                "between the frontend and identity-provider entities", "for the observation that expires in April",
                "from the current knowledge graph",
            ),
            "gdrive" to listOf(
                "in the shared drive named Product", "for file 1AbC9x in the roadmap folder", "owned by the design team",
                "modified after 2026-01-01", "for the Q2 launch plan spreadsheet", "in folder 0B7reports",
                "with MIME type application/pdf", "for the customer research presentation", "in the Finance shared drive",
                "as CSV text for the planning sheet",
            ),
            "postgres" to listOf(
                "against analytics.orders", "in schema public for table customers", "using a read-only SQL statement",
                "for columns in billing.invoice_items", "in the reporting database", "for rows created after 2026-02-01",
                "with a join from orders to accounts", "for the query plan on inventory.stock", "in schema warehouse",
                "without modifying any database rows",
            ),
            "markitdown" to listOf(
                "from file:///workspace/reports/q1.pdf", "at https://docs.example.test/handbook.docx",
                "from the local budget.xlsx workbook", "for https://example.test/terms", "from file:///workspace/slides/demo.pptx",
                "for the scanned invoice PDF", "from the exported HTML page", "at https://files.example.test/archive.csv",
                "from file:///workspace/notes/meeting.rtf", "for the attached product specification",
            ),
            "slack" to listOf(
                "in #release-eng", "for message timestamp 1712345678.000200", "in the thread under the incident alert",
                "from user maya in #platform", "in direct message with Robin", "during the March 12 deployment discussion",
                "in #customer-escalations", "for the message announcing version 2.4", "in channel C08PLATFORM",
                "on the thread about cache invalidation",
            ),
        )

        val toolSpecsText = """
            filesystem_read_text_file|Read text content from a file path, optionally selecting a line range|read the configuration file and show its contents
            filesystem_read_multiple_files|Read several text files in one request and return their contents|read the README and build file together
            filesystem_write_file|Create or replace a file with supplied text content|save this release note as a markdown file
            filesystem_edit_file|Apply an exact text replacement to an existing file|replace the old endpoint in the settings file
            filesystem_list_directory|List files and child directories at a path|show the files in the project source folder
            filesystem_directory_tree|Return a recursive tree of files and folders|show me the nested directory structure under app
            filesystem_search_files|Find file and directory paths matching a glob pattern|find every Kotlin source file below src
            filesystem_move_file|Move or rename a file or directory within allowed paths|rename draft txt to final txt
            filesystem_get_file_info|Read file type size timestamps and permissions|check the size and last modified time of the archive
            filesystem_list_allowed_directories|List directories the filesystem server is permitted to access|which folders can the file server read and write
            git_status|Show staged unstaged and untracked changes in a repository|check whether my repository has uncommitted changes
            git_diff_unstaged|Show working tree changes that have not been staged|review edits that are not in the index yet
            git_diff_staged|Show changes currently staged for the next commit|inspect the patch already added to the index
            git_diff|Compare a working tree branch or commit with a selected revision|compare my feature branch against main
            git_diff_summary|Summarize changed files with added and removed line counts|list changed paths and line totals without the patch
            git_add|Stage selected repository paths for a future commit|stage the source and test changes
            git_reset|Remove staged changes from the index while keeping working files|unstage every file without discarding my edits
            git_log|List commits newest first with authors dates and messages|show the recent history for this repository
            git_create_branch|Create a branch at the current commit or another start point|create a feature branch for the login fix
            git_checkout|Switch the working tree to a branch or revision|switch to the release branch
            github_search_repositories|Search GitHub repositories by name description topic or owner|find public Kotlin projects about MCP servers
            github_search_code|Search source code across GitHub repositories|find code that calls the old authentication method
            github_get_file_contents|Read a file or directory from a GitHub repository branch|open the Gradle build file from the main branch
            github_create_issue|Create an issue with a title body labels and assignees|file a bug report for the broken export flow
            github_update_issue|Change issue fields such as title labels assignee or state|assign issue 418 to Maya and add the bug label
            github_add_issue_comment|Add a comment to an existing GitHub issue|comment on issue 418 with the reproduction steps
            github_list_pull_requests|List pull requests filtered by state branch or author|show open pull requests created by me
            github_get_pull_request|Read pull request details files checks and review state|inspect pull request 72 and its changed files
            github_create_pull_request|Open a pull request from a source branch to a base branch|open a pull request from feature login into main
            github_merge_pull_request|Merge an eligible pull request using a supported strategy|merge pull request 72 with squash
            playwright_browser_navigate|Navigate the browser page to a URL|open the staging dashboard in the browser
            playwright_browser_snapshot|Read a structured accessibility snapshot of the current page|inspect the page controls and visible text
            playwright_browser_click|Click a page element identified from the latest snapshot|click the continue button on the sign in form
            playwright_browser_type|Type text into the currently focused page element|enter the search phrase into the focused box
            playwright_browser_fill_form|Fill multiple named fields in a page form|complete the checkout form with these values
            playwright_browser_select_option|Choose an option from a page select control|set the country dropdown to Canada
            playwright_browser_hover|Move the pointer over a page element|hover over the account menu to reveal its items
            playwright_browser_press_key|Press a keyboard key or shortcut on the page|press Enter after typing the query
            playwright_browser_handle_dialog|Accept or dismiss a browser alert confirm or prompt|dismiss the confirmation dialog
            playwright_browser_upload_file|Upload a local file through a page file input|attach the invoice pdf to the support form
            chrome_list_pages|List open browser pages and their page identifiers|show the tabs currently open in Chrome
            chrome_navigate_page|Navigate a selected Chrome page to a URL|load the product page in the active tab
            chrome_new_page|Open a new browser page at a URL|open a separate tab for the admin console
            chrome_take_snapshot|Capture a text snapshot of page structure and accessible elements|read the current page accessibility tree
            chrome_take_screenshot|Capture a screenshot of a page or selected element|take a full page screenshot of the checkout
            chrome_evaluate_script|Evaluate JavaScript in the context of a selected page|read the page title and current route from JavaScript
            chrome_list_console_messages|List browser console messages for debugging|show JavaScript errors from the current page
            chrome_list_network_requests|List network requests made by a page|inspect API calls sent after the page loaded
            chrome_get_network_request|Read details and response data for one network request|show the response body for request 42
            chrome_performance_start_trace|Start collecting a browser performance trace|record a performance trace while I reproduce the slowdown
            context7_resolve_library_id|Resolve a library name to its documentation index identifier|find the Context7 library id for Next.js
            context7_query_docs|Retrieve current documentation snippets and examples for a library|look up the current Prisma relation query syntax
            context7_grep_code|Search indexed source code for a text or symbol pattern|find where the library defines createClient
            context7_glob_code|Find indexed source files matching a path glob|list files matching src slash hooks star ts
            context7_read_code|Read source code from an indexed library repository|open the implementation of the router function
            netdata_discover_nodes|Find monitored nodes and inspect operating system and topology details|which production nodes are connected to Netdata
            netdata_search_metrics|Search metric names contexts instances dimensions and labels|find metrics related to database connection pools
            netdata_query_metrics|Query and aggregate time series metrics over a time window|plot API request rate for the last thirty minutes
            netdata_score_metrics|Rank anomalous metrics and likely root causes for an incident window|identify what changed most during the outage
            netdata_list_alerts|List active raised or recently cleared monitoring alerts|show active critical alerts across the cluster
            netdata_get_alert_history|Read state transitions and timestamps for an alert|show when alert 311 fired and recovered
            netdata_search_logs|Search collected logs by text fields and time range|find error logs with trace id abc91
            netdata_execute_function|Run a supported live diagnostic function on a monitored node|show active processes on the payment node
            netdata_discover_functions|List available live system and network diagnostic functions|what live diagnostic commands can Netdata run
            netdata_query_traces|Search distributed traces by service duration status or attributes|find checkout traces slower than two seconds
            azure_core_list_projects|List projects available in an Azure DevOps organization|show the projects I can access in ADO
            azure_core_list_project_teams|List teams that belong to an Azure DevOps project|list teams in the Contoso project
            azure_wit_work_item_get|Read one work item and its selected fields and relations|get work item 12345 with its current state
            azure_wit_work_item_my|List work items relevant to the signed in user|show my active Azure DevOps work items
            azure_wit_work_item_create|Create a work item with type fields and project context|create a bug for the failing payment test
            azure_wit_work_item_update|Patch fields and relations on an existing work item|change work item 12345 priority to high
            azure_wit_query_wiql|Run an ad hoc WIQL query against project work items|query active bugs assigned to my team
            azure_wit_work_item_add_comment|Add a comment to a work item discussion|comment on work item 12345 that the fix is ready
            azure_repo_repository_get|Read repository metadata and default branch details|get repository details for the web app project
            azure_repo_pull_request_list|List pull requests in an Azure DevOps repository|list pull requests waiting for my review
            memory_create_entities|Create named entities in the persistent knowledge graph|remember the new service called billing gateway
            memory_create_relations|Create directed relationships between graph entities|record that billing gateway depends on postgres
            memory_add_observations|Add facts or observations to existing graph entities|note that the staging endpoint uses port 8443
            memory_read_graph|Return the stored knowledge graph entities and relationships|show the saved project architecture graph
            memory_search_nodes|Find graph entities by name or matching observations|search memory for the billing service details
            memory_delete_entities|Delete selected entities and their associated graph data|forget the retired test environment entity
            memory_delete_observations|Remove selected facts from a graph entity|remove the obsolete staging port observation
            memory_delete_relations|Delete selected relationships between graph entities|remove the dependency link from worker to cache
            gdrive_search|Search Google Drive files by query and return names and MIME types|find the latest launch plan in Drive
            gdrive_read_file|Read or export the contents of a Google Drive file|open the project brief from shared Drive
            gdrive_list_files|List files in a Drive folder with names and metadata|show documents in the release folder
            gdrive_get_file_metadata|Read Drive file identifiers owners and modification details|check who owns the roadmap and when it changed
            gdrive_export_workspace_file|Export a Google document spreadsheet or presentation to text|export the planning sheet as csv
            postgres_query|Execute a read only SQL query against PostgreSQL|count orders placed in the last seven days
            postgres_list_schemas|Discover schemas available in the connected PostgreSQL database|list the schemas in the analytics database
            postgres_describe_table|Read columns and data types for a PostgreSQL table|show the columns of the customer table
            postgres_list_relations|List tables and views in a selected PostgreSQL schema|list relations in the public schema
            postgres_explain_query|Inspect a read only SQL query plan without changing data|explain why this customer join scans the full table
            markitdown_convert_uri|Convert a file or web resource URI into Markdown content|convert this PDF report into markdown
            markitdown_extract_document_text|Extract readable text from a supported document resource|pull the text out of this Word document
            slack_search_messages|Search Slack messages by text user channel and date|find the thread about cache invalidation
            slack_list_channels|List Slack channels visible to the authenticated user|show channels whose names start with platform
            slack_send_message|Post a message to a Slack channel or direct conversation|send the deployment update to the release channel
            slack_reply_thread|Reply to an existing Slack message thread|reply in the incident thread that the fix shipped
            slack_add_reaction|Add an emoji reaction to a Slack message|react with eyes to the release announcement
        """.trimIndent()
    }
}
