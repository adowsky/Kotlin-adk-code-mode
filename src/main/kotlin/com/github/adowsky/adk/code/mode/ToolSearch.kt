package com.github.adowsky.adk.code.mode

import kotlin.math.ln
import java.util.Locale

/** Public, immutable description passed to pluggable tool search implementations. */
data class ToolDescriptor(
    val name: String,
    val description: String,
    val schema: String = "",
)

/** A ranked tool candidate. Higher scores indicate a better match. */
data class ToolSearchResult(
    val tool: ToolDescriptor,
    val score: Double,
)

/** Search abstraction used by the ADK `search_tools` tool. */
fun interface ToolSearcher {
    fun search(query: String, tools: List<ToolDescriptor>): List<ToolSearchResult>
}

/** Replaceable tokenizer so callers can tune normalization or add domain-specific terms. */
fun interface ToolSearchTokenizer {
    fun tokenize(text: String): List<String>
}

object DefaultToolSearchTokenizer : ToolSearchTokenizer {
    private val tokenPattern = Regex("[\\p{L}\\p{N}]+", RegexOption.IGNORE_CASE)

    override fun tokenize(text: String): List<String> =
        tokenPattern.findAll(text.lowercase(Locale.ROOT)).map { it.value }.toList()
}

data class Bm25ToolSearchConfig(
    /** Maximum number of matching tools returned. */
    val topK: Int = 8,
    /** BM25 term-frequency saturation parameter. */
    val k1: Double = 1.2,
    /** BM25 document-length normalization parameter, in the range [0, 1]. */
    val b: Double = 0.75,
    val tokenizer: ToolSearchTokenizer = DefaultToolSearchTokenizer,
) {
    init {
        require(topK > 0) { "topK must be positive" }
        require(k1 > 0.0 && k1.isFinite()) { "k1 must be positive and finite" }
        require(b in 0.0..1.0) { "b must be between 0 and 1" }
    }
}

/** Lightweight lexical ranker; no embedding model, network access, or extra dependency required. */
class Bm25ToolSearcher(
    private val config: Bm25ToolSearchConfig = Bm25ToolSearchConfig(),
) : ToolSearcher {
    override fun search(query: String, tools: List<ToolDescriptor>): List<ToolSearchResult> {
        val queryTerms = config.tokenizer.tokenize(query).distinct()
        if (queryTerms.isEmpty() || tools.isEmpty()) return emptyList()

        val documents = tools.map { tool ->
            config.tokenizer.tokenize("${tool.name} ${tool.description} ${tool.schema}")
        }
        val averageLength = documents.sumOf { it.size }.toDouble() / documents.size
        val documentFrequency = queryTerms.associateWith { term ->
            documents.count { document -> term in document }
        }

        return documents.mapIndexedNotNull { index, terms ->
            val termCounts = terms.groupingBy { it }.eachCount()
            val score = queryTerms.sumOf { term ->
                val frequency = termCounts[term] ?: 0
                if (frequency == 0) return@sumOf 0.0
                val df = documentFrequency.getValue(term)
                val inverseDocumentFrequency = ln(1.0 + (tools.size - df + 0.5) / (df + 0.5))
                val lengthNormalization = 1.0 - config.b + config.b * terms.size / averageLength
                inverseDocumentFrequency *
                    (frequency * (config.k1 + 1.0)) /
                    (frequency + config.k1 * lengthNormalization)
            }
            if (score > 0.0) ToolSearchResult(tools[index], score) else null
        }.sortedWith(compareByDescending<ToolSearchResult> { it.score }.thenBy { it.tool.name })
            .take(config.topK)
    }
}
