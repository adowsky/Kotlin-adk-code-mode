package com.github.adowsky.adk.code.mode

import org.apache.lucene.analysis.Analyzer
import org.apache.lucene.analysis.en.EnglishAnalyzer
import org.apache.lucene.analysis.standard.StandardAnalyzer
import org.apache.lucene.document.Document
import org.apache.lucene.document.Field
import org.apache.lucene.document.StringField
import org.apache.lucene.document.TextField
import org.apache.lucene.index.DirectoryReader
import org.apache.lucene.index.IndexWriter
import org.apache.lucene.index.IndexWriterConfig
import org.apache.lucene.search.BooleanClause
import org.apache.lucene.search.BooleanQuery
import org.apache.lucene.search.BoostQuery
import org.apache.lucene.search.IndexSearcher
import org.apache.lucene.search.similarities.BM25Similarity
import org.apache.lucene.store.ByteBuffersDirectory
import org.apache.lucene.util.QueryBuilder

enum class LuceneToolAnalyzer {
    ENGLISH,
    STANDARD,
}

data class LuceneToolSearchConfig(
    val topK: Int = 8,
    val k1: Float = 1.2f,
    val b: Float = 0.75f,
    val nameBoost: Float = 3.0f,
    val descriptionBoost: Float = 1.5f,
    val schemaBoost: Float = 0.5f,
    val analyzer: LuceneToolAnalyzer = LuceneToolAnalyzer.ENGLISH,
    val tokenizer: ToolSearchTokenizer = DefaultToolSearchTokenizer,
    val synonymProvider: ToolSearchSynonymProvider = DefaultToolSearchSynonymProvider,
    val synonymBoost: Float = 0.35f,
) {
    init {
        require(topK > 0) { "topK must be positive" }
        require(k1 > 0.0f && k1.isFinite()) { "k1 must be positive and finite" }
        require(b in 0.0f..1.0f) { "b must be between 0 and 1" }
        require(nameBoost > 0.0f && nameBoost.isFinite()) { "nameBoost must be positive and finite" }
        require(descriptionBoost > 0.0f && descriptionBoost.isFinite()) {
            "descriptionBoost must be positive and finite"
        }
        require(schemaBoost > 0.0f && schemaBoost.isFinite()) { "schemaBoost must be positive and finite" }
        require(synonymBoost >= 0.0f && synonymBoost.isFinite()) { "synonymBoost must be non-negative and finite" }
    }
}

/** Lucene-backed BM25 search over tool names, descriptions, and schemas. */
class LuceneToolSearcher(
    private val config: LuceneToolSearchConfig = LuceneToolSearchConfig(),
) : ToolSearcher {
    override fun search(query: String, tools: List<ToolDescriptor>): List<ToolSearchResult> {
        if (query.isBlank() || tools.isEmpty()) return emptyList()

        createAnalyzer().use { analyzer ->
            ByteBuffersDirectory().use { directory ->
                IndexWriter(directory, IndexWriterConfig(analyzer).setSimilarity(similarity())).use { writer ->
                    tools.forEachIndexed { index, tool ->
                        writer.addDocument(tool.toLuceneDocument(index))
                    }
                }

                DirectoryReader.open(directory).use { reader ->
                    val searcher = IndexSearcher(reader).apply { setSimilarity(similarity()) }
                    val queryBuilder = QueryBuilder(analyzer)
                    val luceneQuery = listOf(
                        NAME_FIELD to config.nameBoost,
                        DESCRIPTION_FIELD to config.descriptionBoost,
                        SCHEMA_FIELD to config.schemaBoost,
                    ).mapNotNull { (field, boost) ->
                        val fieldQueries = buildList {
                            queryBuilder.createBooleanQuery(field, query)?.let { add(BoostQuery(it, boost)) }
                            if (config.synonymBoost > 0.0f) {
                                config.tokenizer.tokenize(query).distinct().forEach { term ->
                                    val alternatives = setOf(term) + config.synonymProvider.synonyms(term)
                                    if (alternatives.size > 1) {
                                        queryBuilder.createBooleanQuery(field, alternatives.joinToString(" "))
                                            ?.let { add(BoostQuery(it, boost * config.synonymBoost)) }
                                    }
                                }
                            }
                        }
                        fieldQueries.takeIf { it.isNotEmpty() }?.let { queries ->
                            BooleanQuery.Builder().apply {
                                queries.forEach { add(it, BooleanClause.Occur.SHOULD) }
                            }.build()
                        }
                    }.takeIf { it.isNotEmpty() }?.let { fieldQueries ->
                        BooleanQuery.Builder().apply {
                            fieldQueries.forEach { add(it, BooleanClause.Occur.SHOULD) }
                        }.build()
                    } ?: return emptyList()

                    return searcher.search(luceneQuery, minOf(config.topK, tools.size)).scoreDocs
                        .map { scoreDoc ->
                            val document = searcher.storedFields().document(scoreDoc.doc)
                            val index = document.get(ID_FIELD).toInt()
                            ToolSearchResult(tools[index], scoreDoc.score.toDouble())
                        }
                        .sortedWith(compareByDescending<ToolSearchResult> { it.score }.thenBy { it.tool.name })
                }
            }
        }
    }

    private fun createAnalyzer(): Analyzer = when (config.analyzer) {
        LuceneToolAnalyzer.ENGLISH -> EnglishAnalyzer()
        LuceneToolAnalyzer.STANDARD -> StandardAnalyzer()
    }

    private fun similarity() = BM25Similarity(config.k1, config.b)

    private fun ToolDescriptor.toLuceneDocument(index: Int) = Document().apply {
        add(StringField(ID_FIELD, index.toString(), Field.Store.YES))
        add(TextField(NAME_FIELD, name, Field.Store.NO))
        add(TextField(DESCRIPTION_FIELD, description, Field.Store.NO))
        add(TextField(SCHEMA_FIELD, schema, Field.Store.NO))
    }

    private companion object {
        const val ID_FIELD = "toolId"
        const val NAME_FIELD = "name"
        const val DESCRIPTION_FIELD = "description"
        const val SCHEMA_FIELD = "schema"
    }
}
