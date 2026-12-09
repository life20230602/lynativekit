package io.lynativekit.respack

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/**
 * Private storage for hot-update resource packs: download into the app's private directory, write to disk, check
 * file hashes, seal into version directories, and let the lazy-bundle entry resolve to them. Trust decisions (index
 * and manifest signatures, rollout, rollback) are all in JS; this class only trusts the paths, sizes and sha256 values
 * JS hands it from an already verified manifest.
 *
 * Layout: filesDir/res-hot/{staging/<version>/…, versions/<version>/…, active}
 * seal creates a version directory with one rename; it holds the seal record .sealed (size and sha256 of every
 * file), checked again on every read.
 */
class ResPackStore(private val root: File) {
    constructor(context: Context) : this(File(context.filesDir, "res-hot"))

    private val staging = File(root, "staging")
    private val versions = File(root, "versions")
    private val pointer = File(root, "active")

    /**
     * Downloads one file into staging; a size or hash mismatch, a redirect or a non-HTTPS URL fails. Returns "ok" or an
     * error string. Incremental: before any request, a verified copy already in staging is accepted (retries do not
     * download again), then a file with the same path, size and sha256 in a sealed version is copied (to .part, synced,
     * verified, then renamed); only then is the file downloaded. No hard links (old versions get pruned).
     */
    fun download(version: Int, url: String, path: String, size: Long, sha256: String, progress: Progress? = null): String {
        if (version <= 0 || size < 0 || size > MAX_FILE_BYTES || !SHA.matches(sha256) || !validPath(path)) return "bad-args"
        val target = File(File(staging, version.toString()), path)
        if (!inside(target, root)) return "bad-path"
        val part = File(target.parentFile, target.name + ".part")
        var connection: HttpURLConnection? = null
        try {
            val address = URL(url)
            if (address.protocol != "https" || address.host.isNullOrEmpty() || address.userInfo != null) return "bad-url"
            val gate = ProgressGate(progress, size)
            // A file already in staging or in a sealed version needs no download: report it complete once.
            if (intact(target, root, size, sha256) || reuse(path, target, part, size, sha256)) {
                gate.finish()
                return "ok"
            }
            target.parentFile?.mkdirs()
            val fetched = fetch(address, part, size, gate)
            connection = fetched.connection
            fetched.failure?.let { return it }
            if (fetched.digest != sha256) return "hash-mismatch"
            target.delete()
            if (!part.renameTo(target)) return "rename-failed"
            return "ok"
        } catch (error: Exception) {
            return "error-" + (error.message ?: error.javaClass.simpleName)
        } finally {
            connection?.disconnect()
            part.delete()
        }
    }

    /** Download byte progress: this request has received [received] of [total] bytes. For display only. */
    fun interface Progress {
        fun onBytes(received: Long, total: Long)
    }

    /**
     * Progress throttle: forwards to the sink at most every [intervalMs] ms, and always once on finish; exceptions from the
     * sink are swallowed and never affect the download. The sink must not block (the module only posts to the main thread).
     */
    class ProgressGate(private val sink: Progress?, private val total: Long, private val intervalMs: Long = 100) {
        private var lastAt = Long.MIN_VALUE
        private var lastValue = -1L

        fun report(received: Long) {
            if (sink == null) return
            val now = System.nanoTime() / 1_000_000
            if (lastAt != Long.MIN_VALUE && now - lastAt < intervalMs) return
            lastAt = now
            emit(received)
        }

        fun finish() {
            if (sink != null) emit(total)
        }

        private fun emit(received: Long) {
            if (received == lastValue) return
            lastValue = received
            try {
                sink?.onBytes(received, total)
            } catch (_: Throwable) {
                // A failing progress display does not affect the download.
            }
        }
    }

    /** One file in a pack: offset and size are its byte range in the pack, sha256 comes from the verified manifest. */
    data class PackEntry(val path: String, val offset: Long, val size: Long, val sha256: String)

    /**
     * Whole-version pack download: URL and size checks as in download; the pack is downloaded to
     * staging/<version>.pack.part and its size and sha256 checked, then each entry (path, offset, size, sha256 derived from
     * the verified manifest) is cut to staging/<version>/<path>: written to .part, sha256 checked again, synced, renamed.
     * Entries must lie inside the pack and not overlap; a path that leaves the root (after resolving symlinks) answers
     * "bad-path".
     * Returns "ok", or an error string after deleting the files this call wrote and the pack temp file. JS then calls seal.
     */
    fun downloadPack(version: Int, url: String, size: Long, sha256: String, entries: List<PackEntry>, progress: Progress? = null): String {
        if (version <= 0 || size <= 0 || size > MAX_PACK_BYTES || !SHA.matches(sha256)) return "bad-args"
        checkEntries(version, size, entries)?.let { return it }
        val pack = File(staging, "$version.pack.part")
        if (!inside(pack, root)) return "bad-path"
        var connection: HttpURLConnection? = null
        try {
            val address = URL(url)
            if (address.protocol != "https" || address.host.isNullOrEmpty() || address.userInfo != null) return "bad-url"
            staging.mkdirs()
            val fetched = fetch(address, pack, size, ProgressGate(progress, size))
            connection = fetched.connection
            fetched.failure?.let { return it }
            if (fetched.digest != sha256) return "hash-mismatch"
            return unpack(version, pack, entries)
        } catch (error: Exception) {
            return "error-" + (error.message ?: error.javaClass.simpleName)
        } finally {
            connection?.disconnect()
            pack.delete()
        }
    }

    /**
     * Compressed pack download: downloads pack.z (raw deflate, RFC 1951)
     * to staging/<version>.packz.part, checks its size and sha256 (from the verified packz.json), inflates it as a stream
     * to staging/<version>.pack.part, aborting as soon as it exceeds size, checks the pack's size and sha256 (from the
     * verified pack.json), then splits it by entries (as downloadPack).
     * Progress counts compressed bytes. Returns an error string on failure; both temp files are always deleted.
     */
    fun downloadPackDeflated(version: Int, url: String, packedSize: Long, packedSha256: String, size: Long, sha256: String,
                             entries: List<PackEntry>, progress: Progress? = null): String {
        if (version <= 0 || packedSize <= 0 || packedSize > MAX_PACK_BYTES || !SHA.matches(packedSha256) ||
            size <= 0 || size > MAX_PACK_BYTES || !SHA.matches(sha256)) return "bad-args"
        checkEntries(version, size, entries)?.let { return it }
        val packed = File(staging, "$version.packz.part")
        val pack = File(staging, "$version.pack.part")
        if (!inside(packed, root) || !inside(pack, root)) return "bad-path"
        var connection: HttpURLConnection? = null
        try {
            val address = URL(url)
            if (address.protocol != "https" || address.host.isNullOrEmpty() || address.userInfo != null) return "bad-url"
            staging.mkdirs()
            val fetched = fetch(address, packed, packedSize, ProgressGate(progress, packedSize))
            connection = fetched.connection
            fetched.failure?.let { return it }
            if (fetched.digest != packedSha256) return "hash-mismatch"
            inflate(packed, pack, size)?.let { return it }
            if (hex(this.sha256(pack)) != sha256) return "hash-mismatch"
            return unpack(version, pack, entries)
        } catch (error: Exception) {
            return "error-" + (error.message ?: error.javaClass.simpleName)
        } finally {
            connection?.disconnect()
            packed.delete()
            pack.delete()
        }
    }

    /** Inflates raw deflate from source into target and syncs it; output over or under limit, or an unfinished stream, fails (error string). */
    fun inflate(source: File, target: File, limit: Long): String? {
        val inflater = Inflater(true)
        try {
            var total = 0L
            // Raw deflate has no trailer: InflaterInputStream needs one extra dummy byte to finish reliably (a known Inflater nowrap requirement).
            val input = java.io.SequenceInputStream(source.inputStream(), java.io.ByteArrayInputStream(ByteArray(1)))
            InflaterInputStream(input, inflater, 64 * 1024).use { stream ->
                FileOutputStream(target).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > limit) return "too-large"
                        output.write(buffer, 0, read)
                    }
                    output.fd.sync()
                }
            }
            if (!inflater.finished()) return "inflate-truncated"
            if (total != limit) return "size-mismatch"
            return null
        } catch (error: java.io.IOException) {
            // Corrupt data (ZipException) or truncation (EOFException).
            return "inflate-failed"
        } finally {
            inflater.end()
        }
    }

    /** Entry check: valid unique paths, well-formed sizes and hashes, inside [0, size), no overlap once sorted by offset, every target under the root. */
    private fun checkEntries(version: Int, size: Long, entries: List<PackEntry>): String? {
        if (entries.isEmpty() || entries.size > MAX_PACK_ENTRIES || entries.map { it.path }.toSet().size != entries.size) return "bad-args"
        for (entry in entries) {
            if (!validPath(entry.path) || entry.size < 0 || entry.size > MAX_FILE_BYTES || !SHA.matches(entry.sha256) ||
                entry.offset < 0 || entry.offset > size - entry.size) return "bad-args"
        }
        val sorted = entries.sortedBy { it.offset }
        for (index in 1 until sorted.size) {
            if (sorted[index - 1].offset + sorted[index - 1].size > sorted[index].offset) return "bad-args"
        }
        val directory = File(staging, version.toString())
        if (entries.any { !inside(File(directory, it.path), root) }) return "bad-path"
        return null
    }

    /**
     * Cuts a pack whose hash is already checked into staging/<version>/ by entries: each file is written to .part, its
     * sha256 checked, synced and renamed. Any failure deletes the files written so far. Separate so it can be unit-tested
     * on the JVM without network.
     */
    fun unpack(version: Int, pack: File, entries: List<PackEntry>): String {
        checkEntries(version, pack.length(), entries)?.let { return it }
        val directory = File(staging, version.toString())
        val written = ArrayList<File>()
        var success = false
        try {
            RandomAccessFile(pack, "r").use { source ->
                val buffer = ByteArray(64 * 1024)
                for (entry in entries) {
                    val target = File(directory, entry.path)
                    // The parent directory may be new: check the resolved path again (an existing symlink must not lead writes outside the root).
                    target.parentFile?.mkdirs()
                    if (!inside(target, root)) return "bad-path"
                    val part = File(target.parentFile, target.name + ".part")
                    written.add(part)
                    val digest = MessageDigest.getInstance("SHA-256")
                    source.seek(entry.offset)
                    FileOutputStream(part).use { output ->
                        var left = entry.size
                        while (left > 0) {
                            val read = source.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                            if (read < 0) return "size-mismatch"
                            digest.update(buffer, 0, read)
                            output.write(buffer, 0, read)
                            left -= read
                        }
                        output.fd.sync()
                    }
                    if (hex(digest.digest()) != entry.sha256) return "hash-mismatch"
                    target.delete()
                    written.add(target)
                    if (!part.renameTo(target)) return "rename-failed"
                }
            }
            success = true
            return "ok"
        } catch (error: Exception) {
            return "error-" + (error.message ?: error.javaClass.simpleName)
        } finally {
            if (!success) written.forEach { it.delete() }
        }
    }

    private class Fetched(val connection: HttpURLConnection?, val failure: String?, val digest: String?)

    /**
     * No redirects; anything but 200 fails; aborts once over limit; hashes while receiving, writes to part and syncs; a
     * size other than limit also fails. Received bytes are reported through gate (throttled, for display only).
     */
    private fun fetch(address: URL, part: File, limit: Long, gate: ProgressGate): Fetched {
        part.delete()
        val connection = (address.openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 15_000
            readTimeout = 60_000
            requestMethod = "GET"
        }
        if (connection.responseCode != 200) return Fetched(connection, "http-${connection.responseCode}", null)
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        connection.inputStream.use { input ->
            FileOutputStream(part).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > limit) return Fetched(connection, "too-large", null)
                    digest.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                    gate.report(total)
                }
                output.fd.sync()
            }
        }
        if (total != limit) return Fetched(connection, "size-mismatch", null)
        gate.finish()
        return Fetched(connection, null, hex(digest.digest()))
    }

    /** Seals staging/<version> into versions/<version> only when it holds exactly [paths] (all verified by download). */
    fun seal(version: Int, paths: List<String>): String = synchronized(LOCK) {
        if (version <= 0 || paths.isEmpty() || paths.any { !validPath(it) } || paths.toSet().size != paths.size) return "bad-args"
        val source = File(staging, version.toString())
        val onDisk = listFiles(source, source)
        if (onDisk.toSet() != paths.toSet() || !paths.contains(ENTRY)) return "file-set-mismatch"
        // Seal record: one "path TAB size TAB sha256" line per file. Paths contain no TAB or newline (validPath).
        val record = paths.joinToString("\n") { path ->
            val file = File(source, path)
            "$path\t${file.length()}\t${hex(sha256(file))}"
        }
        File(source, SEALED).writeText(record)
        val destination = File(versions, version.toString())
        versions.mkdirs()
        if (destination.exists() && !destination.deleteRecursively()) return "replace-failed"
        return if (source.renameTo(destination)) "ok" else "rename-failed"
    }

    /** 0 = the version built into the app. A version that is missing or not sealed leaves the pointer and answers "not-sealed". */
    fun setActive(version: Int): String = synchronized(LOCK) {
        if (version < 0) return "bad-args"
        if (version == 0) {
            pointer.delete()
            return "ok"
        }
        if (!File(File(versions, version.toString()), SEALED).isFile) return "not-sealed"
        root.mkdirs()
        val temp = File(root, "active.tmp")
        temp.writeText(version.toString())
        if (!temp.renameTo(pointer)) {
            pointer.writeText(version.toString())
            temp.delete()
        }
        return "ok"
    }

    /** Keeps only the versions in keep; removes the others and all of staging. */
    fun prune(keep: List<Int>): String = synchronized(LOCK) {
        val wanted = keep.map { it.toString() }.toSet()
        versions.listFiles()?.forEach { if (it.name !in wanted) it.deleteRecursively() }
        staging.deleteRecursively()
        return "ok"
    }

    /** Bytes of the active version's entry (main.lynx.bundle); null when missing, not sealed or not matching its seal record (callers fall back to the built-in version). */
    fun readActiveEntry(): ByteArray? = synchronized(LOCK) {
        try {
            val version = pointer.takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull() ?: return null
            val directory = File(versions, version.toString())
            val marker = File(directory, SEALED).takeIf { it.isFile } ?: return null
            val fields = marker.readLines().map { it.split('\t') }.firstOrNull { it.size == 3 && it[0] == ENTRY } ?: return null
            val entry = File(directory, ENTRY).takeIf { it.isFile } ?: return null
            val bytes = entry.readBytes()
            if (bytes.size.toLong() != fields[1].toLongOrNull() ||
                hex(MessageDigest.getInstance("SHA-256").digest(bytes)) != fields[2]) return null
            return bytes
        } catch (_: Exception) {
            return null
        }
    }

    /**
     * Bytes of one static file of the active sealed version (for example the call plugin's web SDK `static/rtc/…`),
     * checked against the seal record's size and sha256; null when missing, not sealed or not matching (callers fall back to the APK assets).
     */
    fun readActiveFile(path: String): ByteArray? = synchronized(LOCK) {
        try {
            if (!validPath(path)) return null
            val version = pointer.takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull() ?: return null
            val directory = File(versions, version.toString())
            val marker = File(directory, SEALED).takeIf { it.isFile } ?: return null
            val fields = marker.readLines().map { it.split('\t') }.firstOrNull { it.size == 3 && it[0] == path } ?: return null
            val file = File(directory, path)
            if (!inside(file, directory) || !file.isFile || Files.isSymbolicLink(file.toPath())) return null
            val bytes = file.readBytes()
            if (bytes.size.toLong() != fields[1].toLongOrNull() ||
                hex(MessageDigest.getInstance("SHA-256").digest(bytes)) != fields[2]) return null
            return bytes
        } catch (_: Exception) {
            return null
        }
    }

    /** The file is inside base (canonical path, symlinks resolved), a regular file, with the right size and sha256. */
    private fun intact(file: File, base: File, size: Long, sha256: String): Boolean = try {
        inside(file, base) && file.isFile && !Files.isSymbolicLink(file.toPath()) && file.length() == size && hex(sha256(file)) == sha256
    } catch (_: Exception) {
        false
    }

    /** Copies a file with the same path, size and sha256 from a sealed version (one with .sealed, the active one included) into staging. False when none works; the caller then downloads. */
    private fun reuse(path: String, target: File, part: File, size: Long, sha256: String): Boolean {
        val candidates = versions.listFiles()?.filter { it.isDirectory && File(it, SEALED).isFile }?.sortedByDescending { it.name.toIntOrNull() ?: 0 }
            ?: return false
        for (directory in candidates) {
            val source = File(directory, path)
            if (!intact(source, versions, size, sha256)) continue
            try {
                target.parentFile?.mkdirs()
                part.delete()
                source.inputStream().use { input ->
                    FileOutputStream(part).use { output ->
                        input.copyTo(output, 64 * 1024)
                        output.fd.sync()
                    }
                }
                if (!intact(part, root, size, sha256)) continue
                target.delete()
                if (part.renameTo(target)) return true
            } catch (_: Exception) {
                // Copy failed: try the next candidate, then download.
            } finally {
                part.delete()
            }
        }
        return false
    }

    private fun inside(file: File, base: File): Boolean = try {
        file.canonicalPath.startsWith(base.canonicalPath + File.separator)
    } catch (_: Exception) {
        false
    }

    private fun listFiles(directory: File, base: File): List<String> {
        val result = ArrayList<String>()
        directory.listFiles()?.forEach { child ->
            if (child.isDirectory) result.addAll(listFiles(child, base))
            else if (child.name != SEALED) result.add(child.relativeTo(base).invariantSeparatorsPath)
        }
        return result
    }

    private fun sha256(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest()
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    /** Path rule (same as the JS manifest builder): each segment starts with [a-zA-Z0-9_-] and may contain '.', does not end with '.', no '..' or empty segments. */
    private fun validPath(path: String): Boolean =
        path.isNotEmpty() && path.length <= 240 && path.split('/').all { SEGMENT.matches(it) && !it.endsWith(".") }

    companion object {
        // The provider and the JS module each hold a ResPackStore over the same directory, so they share one lock.
        private val LOCK = Any()
        const val ENTRY = "main.lynx.bundle"
        private const val SEALED = ".sealed"
        private const val MAX_FILE_BYTES = 16L * 1024 * 1024
        // Pack size limit, same as iOS; the JS-side total limit should not exceed it.
        private const val MAX_PACK_BYTES = 64L * 1024 * 1024
        private const val MAX_PACK_ENTRIES = 1024
        private val SHA = Regex("^[0-9a-f]{64}$")
        private val SEGMENT = Regex("^[a-zA-Z0-9_-][a-zA-Z0-9_.-]*$")
    }
}
