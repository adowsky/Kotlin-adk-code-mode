package com.github.adowsky.adk.code.mode

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.BeforeEach

class ToolSearchTest {
    private lateinit var tools: List<ToolDescriptor>

    @BeforeEach
    fun setUp() {
        tools = listOf(
            ToolDescriptor("weather", "Get the current weather forecast"),
            ToolDescriptor("email_send", "Send an email message to a recipient"),
            ToolDescriptor("email_search", "Search received email messages"),
        )
    }

    @Test
    fun `given matching tools when searching with topK one then best match ranks first`() {
        // Given
        val searcher = Bm25ToolSearcher(Bm25ToolSearchConfig(topK = 1))

        // When
        val results = searcher.search("send email", tools)

        // Then
        assertEquals(1, results.size)
        assertEquals("email_send", results.single().tool.name)
        assertTrue(results.single().score > 0.0)
    }

    @Test
    fun `given tokenizer with domain synonym when searching synonym then matching tool is returned`() {
        // Given
        val synonymTokenizer = ToolSearchTokenizer { text ->
            val tokens = DefaultToolSearchTokenizer.tokenize(text).toMutableList()
            if ("dispatch" in tokens) tokens += "send"
            tokens
        }
        val searcher = Bm25ToolSearcher(Bm25ToolSearchConfig(tokenizer = synonymTokenizer))

        // When
        val results = searcher.search("dispatch", tools)

        // Then
        assertEquals("email_send", results.single().tool.name)
    }

    @Test
    fun `given English analyzer when searching inflected term then stemmed tool matches`() {
        // Given
        val searcher = LuceneToolSearcher()
        val tools = listOf(ToolDescriptor("scheduled_task", "Run a scheduled task"))

        // When
        val results = searcher.search("running", tools)

        // Then
        assertEquals("scheduled_task", results.single().tool.name)
    }

    @Test
    fun `given default synonyms when finding a source symbol then BM25 returns search tool`() {
        // Given
        val searchTools = listOf(
            ToolDescriptor("source_search", "Search source code for a symbol or text pattern"),
            ToolDescriptor("file_read", "Read a source file by path"),
        )
        val searcher = Bm25ToolSearcher()

        // When
        val results = searcher.search("find a source symbol", searchTools)

        // Then
        assertEquals("source_search", results.first().tool.name)
    }

    @Test
    fun `given default synonyms when finding a source symbol then Lucene returns search tool`() {
        // Given
        val searchTools = listOf(
            ToolDescriptor("source_search", "Search source code for a symbol or text pattern"),
            ToolDescriptor("file_read", "Read a source file by path"),
        )
        val searcher = LuceneToolSearcher()

        // When
        val results = searcher.search("find a source symbol", searchTools)

        // Then
        assertEquals("source_search", results.first().tool.name)
    }

    @Test
    fun `given blank query when using Lucene searcher then no tools match`() {
        // Given
        val searcher = LuceneToolSearcher()

        // When
        val results = searcher.search("  ", tools)

        // Then
        assertTrue(results.isEmpty())
    }
}
