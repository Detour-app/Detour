package com.jellemax.detour.data

import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import okio.FileHandle
import okio.ForwardingFileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.Source

/**
 * [TraceStore.replaceLines] and [TraceStore.removeWindow] over real files, with
 * another writer landing in the middle (#1302): what a ride appends survives,
 * what a rider clears stays gone. Android-only for the reason
 * [TripStoreDeleteTest] gives.
 */
class TraceStoreRewriteTest {

    private lateinit var root: Path

    @BeforeTest
    fun startInAnEmptyFilesDir() {
        root = Files.createTempDirectory("trace-store-rewrite").toString().toPath()
        filesDirForTest = root
        AccountFiles.migrate(fileSystem, root)
        fileSystem.createDirectories(accountDir())
    }

    @AfterTest
    fun putTheGlobalsBack() {
        fileSystemForTest = null
        AccountScope.set("")
        fileSystem.deleteRecursively(root)
        filesDirForTest = null
        AccountFiles.resetMigratedForTest()
        TraceStore.reset()
    }

    /** Runs [action] once, on another thread, at a step of the rewrite. It must
     *  finish while the rewrite is still at that step: on a phone it is the main
     *  thread, which may not wait for a multi-megabyte parse or write. */
    private inner class Interrupted(
        private val beforeRead: Boolean = false,
        private val action: () -> Unit,
    ) : ForwardingFileSystem(okio.FileSystem.SYSTEM) {
        var ran = false

        private fun runOnce() {
            if (ran) return
            ran = true
            val other = thread(isDaemon = true) { action() }
            other.join(5_000)
            assertFalse(other.isAlive, "the other writer had to wait for the rewrite")
        }

        /** Reading traces.jsonl: its path is resolved, no byte is read yet. */
        override fun source(file: Path): Source {
            if (beforeRead && file.name == "traces.jsonl") runOnce()
            return super.source(file)
        }

        /** Opening the temp file: the store has been read, nothing is renamed. */
        override fun openReadWrite(file: Path, mustCreate: Boolean, mustExist: Boolean): FileHandle {
            if (!beforeRead && file.name.endsWith(".tmp")) runOnce()
            return super.openReadWrite(file, mustCreate, mustExist)
        }
    }

    private fun during(interruption: Interrupted, rewrite: () -> Unit) {
        fileSystemForTest = interruption
        rewrite()
        fileSystemForTest = null
        assertTrue(interruption.ran, "the rewrite never reached the step under test")
    }

    private fun points(vararg times: Long) = times.map { TraceStore.TracePoint(LatLon(50.0, 4.0), it, 50.0, null) }

    private fun line(vararg times: Long) = TraceStore.encodeLine(points(*times))

    private fun givenTrace(vararg lines: String) {
        accountFile("traces.jsonl").writeText(lines.joinToString("\n", postfix = "\n"))
    }

    private fun assertNoTempFileLeft() {
        assertEquals(listOf("traces.jsonl"), fileSystem.list(accountDir()).map { it.name })
    }

    @Test
    fun aLineAppendedWhileASyncWritesBackIsKept() {
        givenTrace(line(1, 2))

        during(Interrupted { TraceStore.append(points(10, 11)) }) {
            TraceStore.replaceLines(listOf(line(1, 2), line(5, 6)), setOf(line(1, 2)))
        }

        assertEquals(
            listOf(line(1, 2), line(5, 6), line(10, 11)),
            TraceStore.rawLines(),
            "the segment a ride flushed during the write-back was lost",
        )
        assertNoTempFileLeft()
    }

    @Test
    fun aLineAppendedWhileARideIsDeletedIsKept() {
        givenTrace(line(1, 2), line(5, 6))

        during(Interrupted { TraceStore.append(points(10, 11)) }) { TraceStore.removeWindow(1, 2) }

        assertEquals(
            listOf(line(5, 6), line(10, 11)),
            TraceStore.rawLines(),
            "the segment a ride flushed during the delete was lost",
        )
        assertNoTempFileLeft()
    }

    @Test
    fun aLineAppendedJustBeforeTheReadIsKeptOnce() {
        givenTrace(line(1, 2), line(5, 6))

        during(Interrupted(beforeRead = true) { TraceStore.append(points(10, 11)) }) { TraceStore.removeWindow(1, 2) }

        assertEquals(listOf(line(5, 6), line(10, 11)), TraceStore.rawLines())
    }

    @Test
    fun clearingDuringASyncWriteBackStaysCleared() {
        givenTrace(line(1, 2))

        during(Interrupted { TraceStore.clear() }) {
            TraceStore.replaceLines(listOf(line(1, 2)), setOf(line(1, 2)))
        }

        assertEquals(emptyList(), TraceStore.rawLines(), "the write-back restored the cleared traces")
        assertEquals(emptyList(), fileSystem.list(accountDir()), "a temp file was left behind")
    }

    @Test
    fun clearingDuringARideDeleteKeepsOnlyWhatIsRecordedAfterwards() {
        givenTrace(line(1, 2), line(5, 6))

        during(
            Interrupted {
                TraceStore.clear()
                // Longer than the file was, so its size alone does not give the clear away.
                TraceStore.append(points(*LongArray(20) { 10L + it }))
            },
        ) { TraceStore.removeWindow(1, 2) }

        assertEquals(listOf(line(*LongArray(20) { 10L + it })), TraceStore.rawLines())
        assertNoTempFileLeft()
    }

    @Test
    fun anAccountSwitchMidRewriteDoesNotMoveTracesToTheNextRider() {
        givenTrace(line(1, 2), line(5, 6))
        val firstRiders = accountFile("traces.jsonl")

        during(Interrupted(beforeRead = true) { AccountScope.set("0123456789abcdef") }) { TraceStore.removeWindow(1, 2) }

        assertEquals(listOf(line(5, 6)), firstRiders.readLines())
        assertFalse(accountFile("traces.jsonl").exists(), "one rider's traces were written to another's folder (#73)")
    }

    @Test
    fun anAccountSwitchWhileARewriteIsQueuedDoesNotMoveTracesToTheNextRider() {
        givenTrace(line(1, 2), line(5, 6))
        val firstRiders = accountFile("traces.jsonl")
        val queued = thread(start = false, isDaemon = true) {
            TraceStore.replaceLines(listOf(line(5, 6), line(20, 21)), setOf(line(5, 6)))
        }

        during(
            Interrupted {
                queued.start()
                val deadline = System.nanoTime() + 4_000_000_000L
                while (queued.state != Thread.State.WAITING && System.nanoTime() < deadline) Thread.sleep(1)
                assertEquals(Thread.State.WAITING, queued.state, "the second rewrite never queued behind the first")
                AccountScope.set("0123456789abcdef")
            },
        ) { TraceStore.removeWindow(1, 2) }
        queued.join(5_000)

        assertFalse(queued.isAlive, "the queued rewrite never finished")
        assertEquals("0123456789abcdef", AccountScope.current(), "the account was not switched while it waited")
        assertFalse(accountFile("traces.jsonl").exists(), "one rider's traces were written to another's folder (#73)")
        assertEquals(listOf(line(5, 6), line(20, 21)), firstRiders.readLines())
    }

    @Test
    fun aTornLineIsStillClearedFromDisk() {
        givenTrace(line(1, 2), "\u0000\u0000,50.0,null]]", line(5, 6))

        TraceStore.replaceLines(listOf(line(1, 2)), setOf(line(1, 2)))

        assertEquals(listOf(line(1, 2), line(5, 6)), accountFile("traces.jsonl").readLines())
    }
}
