package com.neotys.k6.validate

import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path

/**
 * Follows a file written line by line by another process (the `--console-output` of k6, which k6 writes as the
 * script runs) and gives each complete line to [onLine], from a daemon thread, every [intervalMs] ms.
 *
 * - The file is opened and closed at every pass: on Windows an open file could not be deleted by the next run.
 * - Bytes are split on '\n' before being decoded: a UTF-8 character cut between two passes stays whole
 *   (0x0A never appears inside a multi-byte UTF-8 sequence). A trailing '\r' is removed.
 * - An incomplete line waits for the next pass; a line longer than [maxLineBytes] is dropped.
 * - [stopAndDrain] stops the thread and reads what is left; an incomplete last line is ignored.
 */
class ConsoleTail(
    private val file: Path,
    private val intervalMs: Long = 250,
    private val maxLineBytes: Int = 128 * 1024 * 1024,
    private val onLine: (String) -> Unit,
) {
    private var pos = 0L
    private val pending = ByteArrayOutputStream()
    private var dropping = false
    @Volatile private var running = true
    private val thread = Thread({ loop() }, "k6-console-tail").apply { isDaemon = true }

    fun start(): ConsoleTail = apply { thread.start() }

    private fun loop() {
        while (running) {
            poll()
            try { Thread.sleep(intervalMs.coerceIn(20, 10_000)) } catch (e: InterruptedException) { break }
        }
    }

    /** Reads what was appended since the last pass. */
    @Synchronized
    fun poll() {
        try {
            if (!Files.exists(file)) return
            RandomAccessFile(file.toFile(), "r").use { raf ->
                val len = raf.length()
                if (len < pos) { pos = 0; pending.reset(); dropping = false } // file recreated
                if (len == pos) return
                raf.seek(pos)
                val buf = ByteArray(1 shl 16)
                var left = len - pos
                while (left > 0) {
                    val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n <= 0) break
                    pos += n
                    left -= n
                    split(buf, n)
                }
            }
        } catch (e: Exception) {
            // file being written or replaced: read again at the next pass
        }
    }

    private fun split(buf: ByteArray, n: Int) {
        var start = 0
        for (i in 0 until n) {
            if (buf[i] != '\n'.code.toByte()) continue
            if (!dropping) {
                pending.write(buf, start, i - start)
                emit(pending.toByteArray())
            }
            pending.reset()
            dropping = false
            start = i + 1
        }
        if (start < n && !dropping) {
            if (pending.size() + (n - start) > maxLineBytes) { pending.reset(); dropping = true }
            else pending.write(buf, start, n - start)
        }
    }

    private fun emit(bytes: ByteArray) {
        var end = bytes.size
        if (end > 0 && bytes[end - 1] == '\r'.code.toByte()) end--
        val line = String(bytes, 0, end, Charsets.UTF_8)
        try { onLine(line) } catch (e: Throwable) { /* a callback error must not stop the reader */ }
    }

    /** Stops the thread, then reads the lines written since the last pass. */
    fun stopAndDrain() {
        running = false
        thread.interrupt()
        runCatching { thread.join(2000) }
        poll()
    }
}
