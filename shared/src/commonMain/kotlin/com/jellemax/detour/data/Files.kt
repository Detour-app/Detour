package com.jellemax.detour.data

import okio.Buffer
import okio.BufferedSink
import okio.FileSystem
import okio.ForwardingSource
import okio.Path
import okio.Path.Companion.toPath
import okio.Source
import okio.buffer
import okio.use
import kotlin.random.Random

/**
 * The handful of whole-file operations the stores actually perform, over okio.
 *
 * java.io.File carried these as methods; okio splits them across FileSystem,
 * so they are gathered here rather than at ~40 call sites. Most stores are
 * small enough to pass through one String. traces.jsonl is not: at ~420k points
 * it is over 20 MB, and holding the text beside its lines ran the heap out
 * (#1244), so [readLines] and [writeLinesAtomically] go line by line.
 */

/**
 * A file belonging to the device rather than to any rider — one copy, shared
 * by everyone who signs in here.
 *
 * This used to be `appFile`. The rename is deliberate: an unqualified
 * `appFile` that silently means device-scoped is the exact shape of #73, and
 * a name that reads as "the normal one" is how the next store inherits the
 * bug. What the rename bought is the 28 existing call sites: every one of
 * them had to be read and assigned a scope by hand, because the old name no
 * longer compiled.
 *
 * It buys nothing going forward. A new store can call this and silently share
 * one file across every rider on the device with no diagnostic of any kind —
 * the name is a signpost, not a check. `detour-trip-data`'s precondition
 * script is what actually holds the line: it asserts both directions across
 * AccountFiles.SCOPED_NAMES on every run.
 */
internal fun deviceFile(name: String): Path = appFilesDir() / name

/** The layout, as a pure function of the root — [accountDir]'s testable half.
 *  Ambient `appFilesDir()` needs a platform Context, so the seam is what makes
 *  the component order assertable at all. */
internal fun accountDirIn(root: Path, bucket: String): Path =
    root / AccountScope.ACCOUNTS_DIR / bucket

/** The directory holding the current rider's files. */
internal fun accountDir(): Path {
    // A path resolved before the migration has run points at an empty bucket
    // while the rider's real files are still at the root — and a *write*
    // through it makes that permanent, because migrate skips a name the bucket
    // already holds. Failing loudly at the offending call site is the whole
    // reason this design has no read-path fallback. Same shape as
    // Settings.prefs, which errors rather than returning an empty bag.
    check(AccountFiles.migrated) { "AccountFiles.migrate has not run; call Settings.init() first" }
    return accountDirIn(appFilesDir(), AccountScope.current())
}

/**
 * A file belonging to whoever is signed in, or to the anonymous bucket when
 * nobody is. Resolved per call rather than cached, because the answer changes
 * the moment [Auth.store] or [Auth.clear] moves the session.
 */
internal fun accountFile(name: String): Path = accountDir() / name

internal fun Path.exists(): Boolean = fileSystem.exists(this)

internal fun Path.readText(): String = fileSystem.read(this) { readUtf8() }

internal fun Path.readLines(): List<String> = fileSystem.readLines(this)

/** The lines of [file], empty when it is missing. Blank lines are kept; the
 *  newline ending the last line does not add one. Decoded one line at a time,
 *  so the whole text is never held beside the lines (#1244). */
internal fun FileSystem.readLines(file: Path): List<String> =
    if (!exists(file)) emptyList() else read(file) { generateSequence { readUtf8Line() }.toList() }

/** The lines in the first [byteCount] bytes of [file]: what it held when it was
 *  that long, whatever has been appended since. */
internal fun FileSystem.readLines(file: Path, byteCount: Long): List<String> {
    if (!exists(file)) return emptyList()
    return FirstBytes(source(file), byteCount).buffer().use { source ->
        generateSequence { source.readUtf8Line() }.toList()
    }
}

/** [delegate] cut off after [remaining] bytes. */
private class FirstBytes(delegate: Source, private var remaining: Long) : ForwardingSource(delegate) {
    override fun read(sink: Buffer, byteCount: Long): Long {
        if (remaining == 0L) return -1L
        val read = super.read(sink, minOf(byteCount, remaining))
        if (read > 0) remaining -= read
        return read
    }
}

/** The length of [file] in bytes, 0 when it is missing. */
internal fun FileSystem.sizeOrZero(file: Path): Long = metadataOrNull(file)?.size ?: 0L

internal fun Path.writeText(text: String) = fileSystem.writeAtomically(this, text)

/** Writes the bytes of `lines.joinToString("\n", postfix = "\n")`, so an empty
 *  list is a single newline, without building that String (#1244). [land] is
 *  [writeAtomically]'s. */
internal fun FileSystem.writeLinesAtomically(
    target: Path,
    lines: List<String>,
    land: (tmp: Path) -> Unit = { atomicMove(it, target) },
) = writeAtomically(target, land) {
    lines.forEachIndexed { i, line ->
        if (i > 0) writeUtf8("\n")
        writeUtf8(line)
    }
    writeUtf8("\n")
}

internal fun FileSystem.writeAtomically(target: Path, text: String) = writeAtomically(target) { writeUtf8(text) }

/**
 * Replace [target] with what [write] emits so a reader only ever sees the old
 * file or the new one, never a prefix of the new one (#694).
 *
 * A plain `write` truncates first, so a process kill mid-write left a cut-off
 * trips.json that `load()` read as no trips at all. Here the bytes go to a
 * sibling temp file, are flushed (an fsync on the JVM), and only then renamed
 * over the target. The temp name is unique per call, so two writers racing on
 * one store each rename a whole file and the last one wins; a kill between
 * write and rename leaves a stray `.tmp` behind, never a broken target.
 *
 * [land] is the rename, handed the flushed temp file. A store that must hold a
 * lock for the rename but not for the write passes its own (#1302); returning
 * without moving the file abandons the write.
 */
internal fun FileSystem.writeAtomically(
    target: Path,
    land: (tmp: Path) -> Unit = { atomicMove(it, target) },
    write: BufferedSink.() -> Unit,
) {
    val dir = target.parent
    dir?.let { createDirectories(it) }
    val tmpName = "${target.name}.${Random.nextLong().toULong()}.tmp"
    val tmp = dir?.div(tmpName) ?: tmpName.toPath()
    try {
        openReadWrite(tmp, mustCreate = true).use { handle ->
            handle.sink().buffer().use { it.write() }
            handle.flush()
        }
        land(tmp)
    } finally {
        // Already gone when [land] moved it.
        delete(tmp, mustExist = false)
    }
}

/** Adds the bytes of [from] past [offset] to the end of [to], flushed like
 *  [writeAtomically]'s own. Nothing past [offset] costs no write at all. */
internal fun FileSystem.appendTail(from: Path, offset: Long, to: Path) {
    if (sizeOrZero(from) <= offset) return
    val tail = openReadOnly(from).use { handle -> handle.source(offset).buffer().use { it.readByteString() } }
    openReadWrite(to, mustExist = true).use { handle ->
        handle.appendingSink().buffer().use { it.write(tail) }
        handle.flush()
    }
}

/**
 * If [file] exists but [parse] throws on its text, rename it to
 * `<name>.unreadable-<[atMs]>` and return that path; otherwise null (#694).
 *
 * A store that reads a bad file as empty and then writes over it destroys
 * bytes that may still be recoverable. Setting it aside first keeps them, and
 * never throws on bad content, so a caller in a scope with no exception
 * handler cannot be crashed by it.
 *
 * Only a parse failure sets the file aside. A failed read says nothing about
 * the content, so it propagates and the file stays where it is: a passing
 * `EIO` or `EMFILE` must not hide a healthy history.
 */
internal fun FileSystem.setAsideIfUnreadable(file: Path, atMs: Long, parse: (String) -> Unit): Path? {
    if (!exists(file)) return null
    val text = read(file) { readUtf8() }
    val ok = try {
        parse(text)
        true
    } catch (e: Exception) {
        false
    }
    if (ok) return null
    val aside = file.parent?.div("${file.name}.unreadable-$atMs") ?: "${file.name}.unreadable-$atMs".toPath()
    atomicMove(file, aside)
    return aside
}

internal fun Path.setAsideIfUnreadable(atMs: Long, parse: (String) -> Unit): Path? =
    fileSystem.setAsideIfUnreadable(this, atMs, parse)

internal fun Path.appendText(text: String) {
    parent?.let { fileSystem.createDirectories(it) }
    fileSystem.appendingSink(this).buffer().use { it.writeUtf8(text) }
}

/** Missing file is not an error, matching java.io.File.delete()'s false. */
internal fun Path.deleteIfExists() {
    if (exists()) fileSystem.delete(this)
}
