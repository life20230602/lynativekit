package io.lynativekit.respack

import android.content.Context
import com.lynx.tasm.LynxView
import io.lynativekit.core.BundleFileReader
import io.lynativekit.core.HostPlugins
import java.io.File

/**
 * Hot-update resource packs (module `HostResPack`): download, hash check, seal into version directories, switch the
 * active version, prune old ones. All trust decisions (signed index and manifest, rollout, rollback) stay in JS; the
 * native side only trusts the paths, sizes and sha256 JS hands it from an already verified manifest.
 *
 * Files live in `filesDir/<directoryName>/{staging,versions,active}`. [installBundleProvider] makes a LynxView resolve
 * the lazy-bundle placeholder URL to the active version. The active version is also registered as a
 * [BundleFileReader], so other plugins (the call plugin's web SDK) read sealed files from it first.
 */
object ResPackPlugin {
    /** Directory under filesDir. Change it before [install] only. */
    @JvmStatic
    var directoryName: String = "res-hot"

    private var installed = false
    @Volatile private var shared: ResPackStore? = null

    @JvmStatic
    @Synchronized
    fun install(context: Context) {
        if (installed) return
        installed = true
        val store = store(context)
        HostPlugins.registerModule("resPack", ResPackModule::class.java)
        HostPlugins.addBundleFileReader(BundleFileReader { path -> store.readActiveFile(path) })
    }

    /** The one store for this process. */
    @JvmStatic
    fun store(context: Context): ResPackStore =
        shared ?: synchronized(this) {
            shared ?: ResPackStore(File(context.applicationContext.filesDir, directoryName)).also { shared = it }
        }

    /**
     * Puts the DYNAMIC_COMPONENT provider into [view]'s runtime options; call before `view.load()`/`renderTemplateUrl`.
     * Returns false when the Lynx internals it reaches by reflection changed.
     */
    @JvmStatic
    @JvmOverloads
    fun installBundleProvider(
        view: LynxView,
        placeholder: String = ResBundleProvider.PLACEHOLDER,
        builtinAsset: String? = null,
    ): Boolean = ResBundleProvider.install(view, ResBundleProvider(view.context, store(view.context), placeholder, builtinAsset))
}
