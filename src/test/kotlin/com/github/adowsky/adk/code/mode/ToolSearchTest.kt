package com.github.adowsky.adk.code.mode

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ToolSearchTest {
    @Test
    fun `BM25 ranks matching tools and respects topK`() {
        val tools = listOf(
            ToolDescriptor("weather", "Get the current weather forecast"),
            ToolDescriptor("email_send", "Send an email message to a recipient"),
            ToolDescriptor("email_search", "Search received email messages"),
        )

        val results = Bm25ToolSearcher(Bm25ToolSearchConfig(topK = 1)).search("send email", tools)

        assertEquals(1, results.size)
        assertEquals("email_send", results.single().tool.name)
        assertTrue(results.single().score > 0.0)
    }

    @Test
    fun `custom tokenizer can map domain synonyms`() {
        val synonymTokenizer = ToolSearchTokenizer { text ->
            val tokens = DefaultToolSearchTokenizer.tokenize(text).toMutableList()
            if ("dispatch" in tokens) tokens += "send"
            tokens
        }
        val searcher = Bm25ToolSearcher(Bm25ToolSearchConfig(tokenizer = synonymTokenizer))

        val results = searcher.search(
            "dispatch",
            listOf(ToolDescriptor("mailer", "Send a message to a recipient")),
        )

        assertEquals("mailer", results.single().tool.name)
    }
}
