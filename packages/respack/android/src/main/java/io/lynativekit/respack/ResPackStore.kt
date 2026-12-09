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
 * 热更新资源包的私有目录：下载到应用私有目录、落盘、文件哈希校验、封存成版本目录、让懒加载包的入口认这个目录。
 * 信任判断（索引和清单的签名、灰度、回退）全在 JS；这里只信 JS 给的、来自已验签清单的路径、大小和 sha256。
 *
 * 目录：filesDir/res-hot/{staging/<版本>/…, versions/<版本>/…, active}
 * 版本目录由 seal 一次改名生成，里面有封存标记 .sealed（每个文件的大小和 sha256）；加载时再核对一遍。
 */
class ResPackStore(private val root: File) {
    constructor(context: Context) : this(File(context.filesDir, "res-hot"))

    private val staging = File(root, "staging")
    private val versions = File(root, "versions")
    private val pointer = File(root, "active")

    /**
     * 下载一个文件到暂存目录；大小或哈希不符、重定向、非 HTTPS 都算失败。返回 "ok" 或错误说明。
     * 增量：发请求前先看暂存目录里是不是已经有校验过的同一文件（重试时不重下），再在已封存的版本目录里找同一路径、
     * 大小和 sha256 都一致的文件拷过来（拷到 .part、落盘、再校验一遍才改名）；都没有才下载。不用硬链接（旧版本目录会被 prune）。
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
            // 暂存或已封存版本里已有的同一文件不用下载，直接按收满报一次。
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

    /** 下载字节进度：这一次请求已收到 received 字节（共 total）。只用于界面显示。 */
    fun interface Progress {
        fun onBytes(received: Long, total: Long)
    }

    /**
     * 进度节流：距上次报至少 [intervalMs] 毫秒才转给 sink，收满（finish）总报一次；sink 抛的异常吞掉，绝不影响下载。
     * sink 自己不能阻塞（模块里只是把事件投到主线程）。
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
                // 进度显示出错不影响下载。
            }
        }
    }

    /** 单包里的一个文件：offset、size 是包内字节范围，sha256 来自 JS 已验签的清单。 */
    data class PackEntry(val path: String, val offset: Long, val size: Long, val sha256: String)

    /**
     * 整版单包下载：URL、大小上限检查同 download；整包下载到 staging/<版本>.pack.part，
     * 核对整包大小和 sha256，再按 entries（JS 已验签清单推出的 path、offset、size、sha256）逐个切到 staging/<版本>/<path>，
     * 每个文件写到 .part、复核 sha256、落盘再改名。目录项必须落在包内且互不重叠；路径越出根目录（解析符号链接后）回 "bad-path"。
     * 成功回 "ok"；失败回错误串，并删掉这次写过的文件和整包临时文件。之后 JS 照旧调用 seal。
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
     * 压缩单包下载：下载 pack.z（原始 deflate，RFC 1951）
     * 到 staging/<版本>.packz.part，核对压缩包大小和 sha256（来自 JS 已验签的 packz.json），流式解压到 staging/<版本>.pack.part，
     * 解压中超过 size 立即中止，解完核对整包大小和 sha256（来自已验签的 pack.json），再按 entries 拆包（同 downloadPack）。
     * 进度按压缩包字节报。失败回错误串，两个临时文件总删。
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

    /** 原始 deflate 流式解到 target 并落盘；解出超过 limit 或不等于 limit、流没正常结束都算失败（回错误串）。 */
    fun inflate(source: File, target: File, limit: Long): String? {
        val inflater = Inflater(true)
        try {
            var total = 0L
            // 原始 deflate 不带结尾校验：InflaterInputStream 需要多喂一个哑字节才能可靠收尾（Inflater nowrap 的已知要求）。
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
            // 坏数据（ZipException）或截断（EOFException）。
            return "inflate-failed"
        } finally {
            inflater.end()
        }
    }

    /** 目录项检查：路径合法且不重复、大小和哈希格式对、落在 [0, size) 内、按 offset 排开后互不重叠，目标都在根目录内。 */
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
     * 把已核对过整包哈希的 pack 按 entries 切到 staging/<版本>/：每个文件写 .part、复核 sha256、落盘再改名。
     * 任一失败就删掉这次写过的文件。单独拆出来是为了 JVM 单测（不联网）。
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
                    // 父目录可能刚建：建完再按解析后的路径判一次（防已有的符号链接把写入引到根目录外）。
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
     * 不跟随重定向，非 200 即失败，超过 limit 立即中止，边收边算 sha256，写到 part 并落盘；大小不等于 limit 也算失败。
     * 边收边经 gate 报已收字节（节流，只用于界面显示）。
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

    /** 暂存目录里恰好是 paths 这些文件（并且都过了 download 的校验）才封存成 versions/<版本>。 */
    fun seal(version: Int, paths: List<String>): String = synchronized(LOCK) {
        if (version <= 0 || paths.isEmpty() || paths.any { !validPath(it) } || paths.toSet().size != paths.size) return "bad-args"
        val source = File(staging, version.toString())
        val onDisk = listFiles(source, source)
        if (onDisk.toSet() != paths.toSet() || !paths.contains(ENTRY)) return "file-set-mismatch"
        // 封存记录：每行「路径 TAB 大小 TAB sha256」。路径不含 TAB 和换行（validPath 保证）。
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

    /** 0 = 安装包内置版本。目录没封存或不存在时不改指针，返回 "not-sealed"。 */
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

    /** 只留 keep 里的版本目录，清掉其余版本和全部暂存目录。 */
    fun prune(keep: List<Int>): String = synchronized(LOCK) {
        val wanted = keep.map { it.toString() }.toSet()
        versions.listFiles()?.forEach { if (it.name !in wanted) it.deleteRecursively() }
        staging.deleteRecursively()
        return "ok"
    }

    /** 当前指针指向的版本入口（main.lynx.bundle）字节；没有、没封存、或和封存记录对不上就返回 null（调用方回落到内置版本）。 */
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
     * 当前指针指向的已封存版本里某个静态文件的字节（如通话用的声网 Web SDK `static/rtc/…`），按封存记录核对大小和 sha256；
     * 没有、没封存或对不上返回 null（调用方回落到 APK 内置）。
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

    /** 文件在 base 目录之内（按 canonicalPath，符号链接解析后），是普通文件，大小和 sha256 都对。 */
    private fun intact(file: File, base: File, size: Long, sha256: String): Boolean = try {
        inside(file, base) && file.isFile && !Files.isSymbolicLink(file.toPath()) && file.length() == size && hex(sha256(file)) == sha256
    } catch (_: Exception) {
        false
    }

    /** 在已封存的版本目录（有 .sealed，含当前 active）里找同一路径且大小、sha256 一致的文件，拷进暂存目录。失败返回 false，调用方照常下载。 */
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
                // 拷贝失败：换下一个候选，最后照常下载。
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

    /** 和 android-ledger.mjs 的路径规则一致：每段 [a-zA-Z0-9_-] 开头、之后可含 .，不以 . 结尾，不能有 .. 或空段。 */
    private fun validPath(path: String): Boolean =
        path.isNotEmpty() && path.length <= 240 && path.split('/').all { SEGMENT.matches(it) && !it.endsWith(".") }

    companion object {
        // 提供者和 JS 模块各有一个 ResPackStore 实例，读写同一目录，锁要共用。
        private val LOCK = Any()
        const val ENTRY = "main.lynx.bundle"
        private const val SEALED = ".sealed"
        private const val MAX_FILE_BYTES = 16L * 1024 * 1024
        // 整包上限与 iOS 一致，JS 侧的总量上限应不大于它。
        private const val MAX_PACK_BYTES = 64L * 1024 * 1024
        private const val MAX_PACK_ENTRIES = 1024
        private val SHA = Regex("^[0-9a-f]{64}$")
        private val SEGMENT = Regex("^[a-zA-Z0-9_-][a-zA-Z0-9_.-]*$")
    }
}
