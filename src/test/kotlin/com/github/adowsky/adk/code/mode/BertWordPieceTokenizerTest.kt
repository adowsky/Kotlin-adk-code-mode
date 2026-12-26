package com.github.adowsky.adk.code.mode

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import org.junit.jupiter.api.io.TempDir

class BertWordPieceTokenizerTest {
    @field:TempDir
    lateinit var tempDirectory: Path

    @Test
    fun `given uncased vocabulary when encoding sentence then special tokens and wordpieces are emitted`() {
        // Given
        val tokenizer = tokenizer()

        // When
        val encoded = tokenizer.encode("Hello cats!", maxLength = 8)

        // Then
        assertContentEquals(longArrayOf(2, 4, 6, 7, 8, 3), encoded.inputIds)
        assertContentEquals(longArrayOf(1, 1, 1, 1, 1, 1), encoded.attentionMask)
        assertContentEquals(longArrayOf(0, 0, 0, 0, 0, 0), encoded.tokenTypeIds)
    }

    @Test
    fun `given two texts when encoding pair then segment ids separate the texts`() {
        // Given
        val tokenizer = tokenizer()

        // When
        val encoded = tokenizer.encodePair("hello", "cats", maxLength = 8)

        // Then
        assertContentEquals(longArrayOf(2, 4, 3, 6, 7, 3), encoded.inputIds)
        assertContentEquals(longArrayOf(0, 0, 0, 1, 1, 1), encoded.tokenTypeIds)
    }

    private fun tokenizer(): BertWordPieceTokenizer {
        val vocabulary = tempDirectory.resolve("vocab.txt")
        Files.writeString(
            vocabulary,
            listOf("[PAD]", "[UNK]", "[CLS]", "[SEP]", "hello", ",", "cat", "##s", "!")
                .joinToString("\n"),
        )
        return BertWordPieceTokenizer(vocabulary)
    }
}
