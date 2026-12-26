package com.github.adowsky.adk.code.mode

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.Closeable
import java.nio.LongBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.text.Normalizer
import java.util.Locale

data class OnnxMiniLmCpuConfig(
    val embeddingModelPath: Path,
    val vocabularyPath: Path,
    val rerankerModelPath: Path? = null,
    val maxSequenceLength: Int = 128,
    val intraOpThreads: Int = 0,
    val interOpThreads: Int = 1,
) {
    init {
        require(maxSequenceLength >= 8) { "maxSequenceLength must be at least 8" }
        require(intraOpThreads >= 0) { "intraOpThreads must not be negative" }
        require(interOpThreads > 0) { "interOpThreads must be positive" }
    }
}

/** CPU-only MiniLM ONNX embedding and optional cross-encoder runtime. */
class OnnxMiniLmCpuModel(
    private val config: OnnxMiniLmCpuConfig,
) : ToolEmbeddingModel, ToolPairScorer, Closeable {
    private val environment = OrtEnvironment.getEnvironment()
    private val tokenizer = BertWordPieceTokenizer(config.vocabularyPath)
    private val embeddingOptions = createSessionOptions()
    private val embeddingSession = environment.createSession(config.embeddingModelPath.toString(), embeddingOptions)
    private val rerankerOptions = config.rerankerModelPath?.let { createSessionOptions() }
    private val rerankerSession = config.rerankerModelPath?.let { path ->
        environment.createSession(path.toString(), requireNotNull(rerankerOptions))
    }

    override fun embed(text: String): FloatArray = embedBatch(listOf(text)).single()

    override fun embedBatch(texts: List<String>): List<FloatArray> {
        if (texts.isEmpty()) return emptyList()
        val encoded = texts.map { tokenizer.encode(it, config.maxSequenceLength) }
        val output = runBatch(embeddingSession, encoded)
        return encoded.indices.map { index -> meanPoolAndNormalize(output, output.attentionMasks[index], index) }
    }

    override fun score(query: String, documents: List<String>): List<Double> {
        if (documents.isEmpty()) return emptyList()
        val session = rerankerSession
            ?: error("No reranker model configured; set rerankerModelPath to use cross-encoder scoring")
        val encoded = documents.map { tokenizer.encodePair(query, it, config.maxSequenceLength) }
        val output = runBatch(session, encoded)
        val valuesPerExample = output.values.size / documents.size
        require(valuesPerExample > 0) { "Reranker returned an empty output" }
        return documents.indices.map { index ->
            output.values[index * valuesPerExample].toDouble()
        }
    }

    override fun close() {
        rerankerSession?.close()
        rerankerOptions?.close()
        embeddingSession.close()
        embeddingOptions.close()
    }

    private fun createSessionOptions() = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(config.intraOpThreads)
        setInterOpNumThreads(config.interOpThreads)
    }

    private fun runBatch(session: OrtSession, encoded: List<EncodedInput>): SessionOutput {
        val sequenceLength = encoded.maxOf { it.inputIds.size }
        val batchSize = encoded.size
        val ids = LongArray(batchSize * sequenceLength) { tokenizer.padId }
        val masks = LongArray(batchSize * sequenceLength)
        val tokenTypes = LongArray(batchSize * sequenceLength)
        val paddedMasks = List(batchSize) { LongArray(sequenceLength) }
        encoded.forEachIndexed { batchIndex, input ->
            val offset = batchIndex * sequenceLength
            input.inputIds.copyInto(ids, offset)
            input.attentionMask.copyInto(masks, offset)
            input.tokenTypeIds.copyInto(tokenTypes, offset)
            input.attentionMask.copyInto(paddedMasks[batchIndex])
        }
        val shape = longArrayOf(batchSize.toLong(), sequenceLength.toLong())
        val tensors = linkedMapOf<String, OnnxTensor>()
        try {
            tensors["input_ids"] = OnnxTensor.createTensor(environment, LongBuffer.wrap(ids), shape)
            if ("attention_mask" in session.inputNames) {
                tensors["attention_mask"] = OnnxTensor.createTensor(environment, LongBuffer.wrap(masks), shape)
            }
            if ("token_type_ids" in session.inputNames) {
                tensors["token_type_ids"] = OnnxTensor.createTensor(environment, LongBuffer.wrap(tokenTypes), shape)
            }
            session.run(tensors).use { result ->
                val tensor = result.get(session.outputNames.first()).orElseThrow() as OnnxTensor
                val dimensions = tensor.info.shape
                val values = FloatArray(tensor.floatBuffer.remaining()).also { tensor.floatBuffer.get(it) }
                return SessionOutput(dimensions, values, paddedMasks)
            }
        } finally {
            tensors.values.forEach(OnnxTensor::close)
        }
    }

    private fun meanPoolAndNormalize(output: SessionOutput, attentionMask: LongArray, batchIndex: Int): FloatArray {
        val dimensions = output.shape
        require(dimensions.size == 3) {
            "Expected embedding ONNX output [batch, sequence, hidden], got ${dimensions.contentToString()}"
        }
        val sequenceLength = dimensions[1].toInt()
        val hiddenSize = dimensions[2].toInt()
        require(sequenceLength > 0 && hiddenSize > 0) { "Embedding model returned an invalid shape" }
        val vector = FloatArray(hiddenSize)
        var tokenCount = 0
        for (sequenceIndex in 0 until sequenceLength) {
            if (attentionMask[sequenceIndex] == 0L) continue
            tokenCount++
            val offset = (batchIndex * sequenceLength + sequenceIndex) * hiddenSize
            for (dimension in 0 until hiddenSize) vector[dimension] += output.values[offset + dimension]
        }
        require(tokenCount > 0) { "Embedding input contains no active tokens" }
        for (dimension in vector.indices) vector[dimension] /= tokenCount
        normalize(vector)
        return vector
    }

    private fun normalize(vector: FloatArray) {
        val magnitude = kotlin.math.sqrt(vector.sumOf { it.toDouble() * it })
        if (magnitude > 0.0) vector.indices.forEach { vector[it] = (vector[it] / magnitude).toFloat() }
    }

    private data class SessionOutput(
        val shape: LongArray,
        val values: FloatArray,
        val attentionMasks: List<LongArray>,
    )
}

internal data class EncodedInput(
    val inputIds: LongArray,
    val attentionMask: LongArray,
    val tokenTypeIds: LongArray,
)

/** Small uncased BERT WordPiece tokenizer for the MiniLM vocabulary format. */
internal class BertWordPieceTokenizer(vocabularyPath: Path) {
    private val vocabulary = Files.readAllLines(vocabularyPath).withIndex().associate { it.value to it.index }
    private val unknownId = vocabulary.getValue("[UNK]").toLong()
    private val clsId = vocabulary.getValue("[CLS]").toLong()
    private val sepId = vocabulary.getValue("[SEP]").toLong()
    val padId = vocabulary.getValue("[PAD]").toLong()
    private val basicTokenPattern = Regex("[\\p{L}\\p{N}]+|[^\\s\\p{L}\\p{N}]")

    fun encode(text: String, maxLength: Int): EncodedInput =
        buildInput(wordPieces(text).take(maxLength - 2), emptyList(), maxLength)

    fun encodePair(first: String, second: String, maxLength: Int): EncodedInput {
        val firstPieces = wordPieces(first).toMutableList()
        val secondPieces = wordPieces(second).toMutableList()
        while (firstPieces.size + secondPieces.size > maxLength - 3) {
            if (firstPieces.size > secondPieces.size) firstPieces.removeAt(firstPieces.lastIndex)
            else secondPieces.removeAt(secondPieces.lastIndex)
        }
        return buildInput(firstPieces, secondPieces, maxLength)
    }

    private fun wordPieces(text: String): List<Long> = basicTokenPattern.findAll(normalizeText(text))
        .flatMap { wordPiece(it.value).asSequence() }
        .toList()

    private fun wordPiece(token: String): List<Long> {
        val points = token.codePoints().toArray()
        if (points.size > 100) return listOf(unknownId)
        val pieces = mutableListOf<Long>()
        var start = 0
        while (start < points.size) {
            var end = points.size
            var match: Pair<Int, Long>? = null
            while (end > start) {
                val piece = buildString {
                    if (start > 0) append("##")
                    append(String(points, start, end - start))
                }
                vocabulary[piece]?.let { match = end to it.toLong() }
                if (match != null) break
                end--
            }
            val (nextStart, id) = match ?: return listOf(unknownId)
            pieces += id
            start = nextStart
        }
        return pieces
    }

    private fun buildInput(first: List<Long>, second: List<Long>, maxLength: Int): EncodedInput {
        val secondSegment = if (second.isEmpty()) 0 else 1
        val size = 1 + first.size + 1 + second.size + secondSegment
        require(size <= maxLength) { "Encoded input exceeds maxSequenceLength" }
        val ids = LongArray(size) { padId }
        val masks = LongArray(size)
        val types = LongArray(size)
        var position = 0
        ids[position] = clsId
        masks[position++] = 1
        first.forEach { ids[position] = it; masks[position++] = 1 }
        ids[position] = sepId
        masks[position++] = 1
        second.forEach { ids[position] = it; masks[position] = 1; types[position++] = 1 }
        if (second.isNotEmpty()) {
            ids[position] = sepId
            masks[position] = 1
            types[position] = 1
        }
        return EncodedInput(ids, masks, types)
    }

    private fun normalizeText(text: String): String {
        val decomposed = Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        return buildString(decomposed.length) {
            decomposed.forEach { character ->
                val type = Character.getType(character)
                if (type != Character.NON_SPACING_MARK.toInt() &&
                    type != Character.COMBINING_SPACING_MARK.toInt() &&
                    type != Character.ENCLOSING_MARK.toInt()
                ) {
                    append(if (Character.isWhitespace(character)) ' ' else character)
                }
            }
        }
    }
}
