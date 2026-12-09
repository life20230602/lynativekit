package io.lynativekit.respack

import android.content.Context
import com.lynx.jsbridge.LynxMethod
import com.lynx.jsbridge.LynxModule
import com.lynx.react.bridge.Callback
import com.lynx.react.bridge.JavaOnlyMap
import io.lynativekit.core.HostPlugins
import org.json.JSONArray
import org.json.JSONObject

/**
 * 热更新资源包的落盘模块（默认模块名 `HostResPack`，见 ResPackStore）。JS 先验签清单，再整版调用 downloadPackDeflated（压缩单包）或 downloadPack（单包，原生拆包）或逐个文件调用 download，
 * 最后 seal、setActive、prune。
 *
 * 下载中经全局事件 resPackProgress（默认 `hostResPackProgress`）报字节进度 {version, path, received, total}（单包 path 为空串），
 * 每个请求至多每 100 毫秒一次、收满（含增量复用、不用下载的文件）再报一次；只投递到主线程，不阻塞下载，旧 JS 不听也无妨。
 */
class ResPackModule(context: Context) : LynxModule(context) {
    private val store = ResPackPlugin.store(context)

    @LynxMethod
    fun download(version: Int, url: String, path: String, size: Int, sha256: String, callback: Callback) {
        Thread { callback.invoke(store.download(version, url, path, size.toLong(), sha256, progress(version, path))) }.start()
    }

    /** entriesJson：[{"path","offset","size","sha256"}]，来自 JS 已验签的清单和 pack.json。 */
    @LynxMethod
    fun downloadPack(version: Int, url: String, size: Int, sha256: String, entriesJson: String, callback: Callback) {
        Thread {
            val entries = entriesOf(entriesJson)
            callback.invoke(if (entries == null) "bad-args" else store.downloadPack(version, url, size.toLong(), sha256, entries, progress(version, "")))
        }.start()
    }

    /**
     * 压缩单包（pack.z，原始 deflate）：packedSize、packedSha256 来自 JS 已验签的 packz.json，size、sha256、entriesJson 同 downloadPack。
     * 进度按压缩包字节报（total 为 packedSize）。
     */
    @LynxMethod
    fun downloadPackDeflated(version: Int, url: String, packedSize: Int, packedSha256: String, size: Int, sha256: String, entriesJson: String, callback: Callback) {
        Thread {
            val entries = entriesOf(entriesJson)
            callback.invoke(if (entries == null) "bad-args"
                else store.downloadPackDeflated(version, url, packedSize.toLong(), packedSha256, size.toLong(), sha256, entries, progress(version, "")))
        }.start()
    }

    private fun entriesOf(entriesJson: String): List<ResPackStore.PackEntry>? = try {
        JSONArray(entriesJson).let { array ->
            (0 until array.length()).map { index ->
                val item: JSONObject = array.getJSONObject(index)
                ResPackStore.PackEntry(item.getString("path"), item.getLong("offset"), item.getLong("size"), item.getString("sha256"))
            }
        }
    } catch (_: Exception) {
        null
    }

    private fun progress(version: Int, path: String) = ResPackStore.Progress { received, total ->
        HostPlugins.emit("resPackProgress", JavaOnlyMap().apply {
            putInt("version", version)
            putString("path", path)
            putDouble("received", received.toDouble())
            putDouble("total", total.toDouble())
        })
    }

    @LynxMethod
    fun seal(version: Int, pathsJson: String, callback: Callback) {
        Thread {
            val paths = try {
                JSONArray(pathsJson).let { array -> (0 until array.length()).map { array.getString(it) } }
            } catch (_: Exception) {
                null
            }
            callback.invoke(if (paths == null) "bad-args" else store.seal(version, paths))
        }.start()
    }

    @LynxMethod
    fun setActive(version: Int, callback: Callback) {
        Thread { callback.invoke(store.setActive(version)) }.start()
    }

    @LynxMethod
    fun prune(keepJson: String, callback: Callback) {
        Thread {
            val keep = try {
                JSONArray(keepJson).let { array -> (0 until array.length()).map { array.getInt(it) } }
            } catch (_: Exception) {
                null
            }
            callback.invoke(if (keep == null) "bad-args" else store.prune(keep))
        }.start()
    }
}
