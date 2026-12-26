package com.github.adowsky.adk.code.mode

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HybridToolSearcherTest {
    @Test
    fun `given semantic paraphrase when searching then embedding retrieves matching tool`() {
        // Given
        val tools = listOf(
            ToolDescriptor("weather_forecast", "Get the weather forecast"),
            ToolDescriptor("email_send", "Send an email message"),
        )
        val embedder = ToolEmbeddingModel { text ->
            if ("outside" in text || "forecast" in text || "weather" in text) {
                floatArrayOf(1f, 0f)
            } else {
                floatArrayOf(0f, 1f)
            }
        }
        val searcher = HybridToolSearcher(
            lexicalSearcher = Bm25ToolSearcher(),
            embeddingModel = embedder,
            config = HybridToolSearchConfig(topK = 1, candidateLimit = 2, rerankCandidateLimit = 1),
        )

        // When
        val results = searcher.search("what is it like outside", tools)

        // Then
        assertEquals("weather_forecast", results.single().tool.name)
    }

    @Test
    fun `given fused candidates when reranking then cross encoder order is used`() {
        // Given
        val tools = listOf(
            ToolDescriptor("alpha_tool", "Find a result"),
            ToolDescriptor("beta_tool", "Find a preferred result"),
        )
        val scorer = ToolPairScorer { _, documents ->
            documents.map { if ("preferred" in it) 10.0 else 0.0 }
        }
        val searcher = HybridToolSearcher(
            lexicalSearcher = Bm25ToolSearcher(),
            embeddingModel = ToolEmbeddingModel { floatArrayOf(1f, 0f) },
            reranker = CrossEncoderToolReranker(scorer, candidateLimit = 2),
            config = HybridToolSearchConfig(topK = 1, candidateLimit = 2, rerankCandidateLimit = 2),
        )

        // When
        val results = searcher.search("find a result", tools)

        // Then
        assertEquals("beta_tool", results.single().tool.name)
    }

    @Test
    fun `given repeated catalog when searching twice then tool embeddings are reused`() {
        // Given
        val tools = listOf(ToolDescriptor("tool", "Do a task"))
        var embeddings = 0
        val searcher = HybridToolSearcher(
            lexicalSearcher = Bm25ToolSearcher(),
            embeddingModel = ToolEmbeddingModel {
                embeddings++
                floatArrayOf(1f, 0f)
            },
            config = HybridToolSearchConfig(topK = 1, candidateLimit = 1, rerankCandidateLimit = 1),
        )

        // When
        searcher.search("first query", tools)
        searcher.search("second query", tools)

        // Then
        assertEquals(3, embeddings)
    }

    @Test
    fun `given invalid reranker scores when reranking then mismatched output is rejected`() {
        // Given
        val reranker = CrossEncoderToolReranker(ToolPairScorer { _, _ -> emptyList() })
        val candidates = listOf(ToolSearchResult(ToolDescriptor("tool", "Do work"), 1.0))

        // When
        val failure = runCatching { reranker.rerank("work", candidates) }.exceptionOrNull()

        // Then
        assertTrue(failure is IllegalArgumentException)
    }
}
