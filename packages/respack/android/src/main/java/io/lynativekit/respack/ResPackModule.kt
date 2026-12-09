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
 * Writes hot-update resource packs to disk (default module name `HostResPack`, see ResPackStore). JS verifies the
 * manifest first, then calls downloadPackDeflated (one compressed pack), downloadPack (one pack, split natively) or
 * download per file, and finally seal, setActive and prune.
 *
 * While downloading, the global event resPackProgress (default `hostResPackProgress`) reports byte progress
 * {version, path, received, total} (path is '' for a whole pack), at most every 100 ms per request plus once when
 * complete (including files reused without downloading). Events are only posted to the main thread and never block
 * the download.
 */
class ResPackModule(context: Context) : LynxModule(context) {
    private val store = ResPackPlugin.store(context)

    @LynxMethod
    fun download(version: Int, url: String, path: String, size: Int, sha256: String, callback: Callback) {
        Thread { callback.invoke(store.download(version, url, path, size.toLong(), sha256, progress(version, path))) }.start()
    }

    /** entriesJson: [{"path","offset","size","sha256"}], from the manifest and pack.json JS already verified. */
    @LynxMethod
    fun downloadPack(version: Int, url: String, size: Int, sha256: String, entriesJson: String, callback: Callback) {
        Thread {
            val entries = entriesOf(entriesJson)
            callback.invoke(if (entries == null) "bad-args" else store.downloadPack(version, url, size.toLong(), sha256, entries, progress(version, "")))
        }.start()
    }

    /**
     * Compressed pack (pack.z, raw deflate): packedSize and packedSha256 come from the packz.json JS verified; size,
     * sha256 and entriesJson as in downloadPack. Progress counts compressed bytes (total is packedSize).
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
