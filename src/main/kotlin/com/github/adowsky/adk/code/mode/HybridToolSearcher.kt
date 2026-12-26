package com.github.adowsky.adk.code.mode

import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

/** Produces normalized sentence embeddings used for semantic candidate retrieval. */
fun interface ToolEmbeddingModel {
    fun embed(text: String): FloatArray

    fun embedBatch(texts: List<String>): List<FloatArray> = texts.map(::embed)
}

/** Scores query/document pairs with a cross-encoder. */
fun interface ToolPairScorer {
    fun score(query: String, documents: List<String>): List<Double>
}

/** Applies a cross-encoder to a bounded list of lexical/semantic candidates. */
class CrossEncoderToolReranker(
    private val scorer: ToolPairScorer,
    private val candidateLimit: Int = 16,
) {
    init {
        require(candidateLimit > 0) { "candidateLimit must be positive" }
    }

    fun rerank(query: String, candidates: List<ToolSearchResult>): List<ToolSearchResult> {
        if (candidates.isEmpty()) return candidates
        val rerankCount = minOf(candidateLimit, candidates.size)
        val toRerank = candidates.take(rerankCount)
        val scores = scorer.score(query, toRerank.map { it.tool.rankingText() })
        require(scores.size == toRerank.size) {
            "Pair scorer returned ${scores.size} scores for ${toRerank.size} candidates"
        }
        val ranked = toRerank.mapIndexed { index, result -> result.copy(score = scores[index]) }
            .sortedWith(compareByDescending<ToolSearchResult> { it.score }.thenBy { it.tool.name })
        return ranked + candidates.drop(rerankCount)
    }
}

data class HybridToolSearchConfig(
    val topK: Int = 8,
    val candidateLimit: Int = 32,
    val reciprocalRankConstant: Int = 60,
    val rerankCandidateLimit: Int = 16,
) {
    init {
        require(topK > 0) { "topK must be positive" }
        require(candidateLimit >= topK) { "candidateLimit must be at least topK" }
        require(reciprocalRankConstant > 0) { "reciprocalRankConstant must be positive" }
        require(rerankCandidateLimit >= topK) { "rerankCandidateLimit must be at least topK" }
    }
}

/** Combines lexical and semantic retrieval with reciprocal-rank fusion and optional reranking. */
class HybridToolSearcher(
    private val lexicalSearcher: ToolSearcher,
    private val embeddingModel: ToolEmbeddingModel,
    private val reranker: CrossEncoderToolReranker? = null,
    private val config: HybridToolSearchConfig = HybridToolSearchConfig(),
) : ToolSearcher {
    private val embeddingCache = ConcurrentHashMap<ToolDescriptor, FloatArray>()

    override fun search(query: String, tools: List<ToolDescriptor>): List<ToolSearchResult> {
        if (query.isBlank() || tools.isEmpty()) return emptyList()
        val lexical = lexicalSearcher.search(query, tools)
        val uncachedTools = tools.distinct().filterNot(embeddingCache::containsKey)
        if (uncachedTools.isNotEmpty()) {
            val vectors = embeddingModel.embedBatch(uncachedTools.map { it.rankingText() })
            require(vectors.size == uncachedTools.size) {
                "Embedding model returned ${vectors.size} vectors for ${uncachedTools.size} tools"
            }
            uncachedTools.zip(vectors).forEach { (tool, vector) ->
                require(vector.isNotEmpty()) { "Embedding model returned an empty vector for '${tool.name}'" }
                embeddingCache.putIfAbsent(tool, vector)
            }
        }
        val queryEmbedding = embeddingModel.embed(query)
        require(queryEmbedding.isNotEmpty()) { "Embedding model returned an empty query vector" }
        val semantic = tools.mapNotNull { tool ->
            val documentEmbedding = embeddingCache.getValue(tool)
            require(documentEmbedding.size == queryEmbedding.size) {
                "Embedding size mismatch for '${tool.name}': ${documentEmbedding.size} != ${queryEmbedding.size}"
            }
            ToolSearchResult(tool, cosineSimilarity(queryEmbedding, documentEmbedding))
        }.sortedWith(compareByDescending<ToolSearchResult> { it.score }.thenBy { it.tool.name })
            .take(config.candidateLimit)

        val fused = reciprocalRankFusion(lexical, semantic)
        val reranked = reranker?.rerank(query, fused.take(config.rerankCandidateLimit)) ?: fused
        return reranked.take(config.topK)
    }

    private fun reciprocalRankFusion(
        lexical: List<ToolSearchResult>,
        semantic: List<ToolSearchResult>,
    ): List<ToolSearchResult> {
        val toolsByName = (lexical + semantic).associateBy { it.tool.name }
        val fusedScores = mutableMapOf<String, Double>()
        listOf(lexical, semantic).forEach { ranking ->
            ranking.take(config.candidateLimit).forEachIndexed { index, result ->
                fusedScores.merge(
                    result.tool.name,
                    1.0 / (config.reciprocalRankConstant + index + 1),
                    Double::plus,
                )
            }
        }
        return fusedScores.entries.map { (name, score) ->
            ToolSearchResult(toolsByName.getValue(name).tool, score)
        }.sortedWith(compareByDescending<ToolSearchResult> { it.score }.thenBy { it.tool.name })
    }

    private fun cosineSimilarity(left: FloatArray, right: FloatArray): Double {
        var dot = 0.0
        var leftMagnitude = 0.0
        var rightMagnitude = 0.0
        for (index in left.indices) {
            dot += left[index].toDouble() * right[index]
            leftMagnitude += left[index].toDouble() * left[index]
            rightMagnitude += right[index].toDouble() * right[index]
        }
        if (leftMagnitude == 0.0 || rightMagnitude == 0.0) return 0.0
        return dot / (sqrt(leftMagnitude) * sqrt(rightMagnitude))
    }
}

private fun ToolDescriptor.rankingText() = "$name. $description. $schema"
