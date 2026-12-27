package com.jellemax.detour.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import okio.ForwardingFileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem

/**
 * Covers [readLines] and [writeLinesAtomically], which carry traces.jsonl.
 *
 * Two contracts: the bytes are the ones the joined-String write produced, and
 * the write streams, because joining a long history ran the heap out (#1244).
 */
class LineFileTest {

    private val dir = "/data/files/accounts/_local".toPath()
    private val traces = dir / "traces.jsonl"

    private fun FakeFileSystem.textAt(path: Path) = read(path) { readUtf8() }

    @Test
    fun writtenBytesMatchTheJoinedText() {
        val cases = listOf(
            emptyList(),
            listOf("[[1.0,2.0]]"),
            listOf("[[1.0,2.0]]", "", "[[3.0,4.0]]"),
            listOf("é€😀", "b"),
        )
        for (lines in cases) {
            val fs = FakeFileSystem()
            fs.writeLinesAtomically(traces, lines)
            assertEquals(lines.joinToString("\n", postfix = "\n"), fs.textAt(traces))
            assertEquals(listOf(traces), fs.list(dir))
        }
    }

    /** Lines produced on demand, reporting each index as it is asked for. */
    private class OnDemand(override val size: Int, val line: String, val onGet: (Int) -> Unit) : AbstractList<String>() {
        override fun get(index: Int): String {
            onGet(index)
            return line
        }
    }

    @Test
    fun earlierLinesReachTheFileBeforeLaterOnesAreRead() {
        val fs = FakeFileSystem()
        val line = "x".repeat(1_000)
        var onDiskAtLastLine = 0L
        val lines = OnDemand(size = 1_000, line = line) { i ->
            if (i == 999) onDiskAtLastLine = fs.list(dir).sumOf { fs.metadata(it).size ?: 0L }
        }

        fs.writeLinesAtomically(traces, lines)

        assertTrue(
            onDiskAtLastLine > 900_000L,
            "only $onDiskAtLastLine bytes written by the last line: the history is held in memory (#1244)",
        )
    }

    private class MoveFails(delegate: FakeFileSystem) : ForwardingFileSystem(delegate) {
        override fun atomicMove(source: Path, target: Path) {
            throw IOException("simulated rename failure")
        }
    }

    @Test
    fun aLineWriteThatNeverLandsLeavesTheOldFileWhole() {
        val fake = FakeFileSystem()
        fake.writeLinesAtomically(traces, listOf("old"))

        assertFailsWith<IOException> { MoveFails(fake).writeLinesAtomically(traces, listOf("new")) }

        assertEquals("old\n", fake.textAt(traces))
        assertEquals(listOf(traces), fake.list(dir))
    }

    @Test
    fun readsLinesWithOrWithoutAFinalNewlineAndKeepsBlankOnes() {
        val expected = mapOf(
            "" to emptyList(),
            "\n" to listOf(""),
            "a\nb\n" to listOf("a", "b"),
            "a\nb" to listOf("a", "b"),
            "a\r\n\nb\n" to listOf("a", "", "b"),
        )
        for ((text, lines) in expected) {
            val fs = FakeFileSystem()
            fs.writeAtomically(traces, text)
            assertEquals(lines, fs.readLines(traces))
        }
    }

    @Test
    fun aMissingFileHasNoLines() {
        assertEquals(emptyList(), FakeFileSystem().readLines(traces))
    }

    @Test
    fun readingUpToALengthStopsBeforeWhatWasAppendedAfterIt() {
        val fs = FakeFileSystem()
        fs.writeAtomically(traces, "a\nb\nc\n")
        assertEquals(listOf("a", "b"), fs.readLines(traces, byteCount = 4))
        assertEquals(emptyList(), fs.readLines(traces, byteCount = 0))
    }

    @Test
    fun onlyTheBytesPastTheOffsetAreCopiedToTheEnd() {
        val fs = FakeFileSystem()
        val copy = dir / "copy"
        fs.writeAtomically(traces, "a\nb\n")
        fs.writeAtomically(copy, "x\n")
        fs.appendTail(from = traces, offset = 4, to = copy)
        assertEquals("x\n", fs.textAt(copy))
        fs.appendTail(from = traces, offset = 2, to = copy)
        assertEquals("x\nb\n", fs.textAt(copy))
    }
}
