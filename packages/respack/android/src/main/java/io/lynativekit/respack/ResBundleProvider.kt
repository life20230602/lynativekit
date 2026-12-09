package io.lynativekit.respack

import android.content.Context
import com.lynx.tasm.provider.LynxResourceCallback
import com.lynx.tasm.provider.LynxResourceProvider
import com.lynx.tasm.provider.LynxResourceRequest
import com.lynx.tasm.provider.LynxResourceResponse

/**
 * DYNAMIC_COMPONENT resource provider: resolves the placeholder URL the app imports ([placeholder], default
 * https://res.bundle.invalid/main.lynx.bundle) to the entry of the sealed active version; when there is none or it
 * fails its check, the APK asset [builtinAsset] is used (default null: the load fails without a sealed version).
 * No network access. Any other dynamic-component request fails.
 */
class ResBundleProvider @JvmOverloads constructor(
    context: Context,
    private val store: ResPackStore,
    private val placeholder: String = PLACEHOLDER,
    private val builtinAsset: String? = null,
) : LynxResourceProvider<Any?, ByteArray>() {
    private val app = context.applicationContext

    override fun request(request: LynxResourceRequest<Any?>, callback: LynxResourceCallback<ByteArray>) {
        val url = request.url ?: ""
        if (url != placeholder) {
            callback.onResponse(LynxResourceResponse.failed(-1, IllegalArgumentException(url)) as LynxResourceResponse<ByteArray>)
            return
        }
        Thread {
            val bytes = store.readActiveEntry() ?: try {
                builtinAsset?.let { name -> app.assets.open(name).use { it.readBytes() } }
            } catch (_: Exception) {
                null
            }
            if (bytes != null && bytes.isNotEmpty()) {
                callback.onResponse(LynxResourceResponse.success(bytes))
            } else {
                @Suppress("UNCHECKED_CAST")
                callback.onResponse(LynxResourceResponse.failed(-1, IllegalStateException("bundle missing")) as LynxResourceResponse<ByteArray>)
            }
        }.start()
    }

    companion object {
        /**
         * LynxResourceLoader only uses providers in the LynxView's own runtime options (the global LynxEnv table only reaches
         * the context registry, which dynamic components do not use), and hosts such as Sparkling create the LynxView without
         * a hook for them, so the provider is put into that LynxView's options by reflection before it loads.
         */
        fun install(view: com.lynx.tasm.LynxView, provider: ResBundleProvider): Boolean = try {
            val renderField = com.lynx.tasm.LynxView::class.java.getDeclaredField("mLynxTemplateRender").apply { isAccessible = true }
            val render = renderField.get(view)
            val optionsField = com.lynx.tasm.LynxTemplateRender::class.java.getDeclaredField("mLynxRuntimeOptions").apply { isAccessible = true }
            (optionsField.get(render) as com.lynx.tasm.LynxBackgroundRuntimeOptions).setResourceProviders("DYNAMIC_COMPONENT", provider)
            true
        } catch (error: Throwable) {
            android.util.Log.e("ResBundleProvider", "install failed", error)
            false
        }

        const val PLACEHOLDER = "https://res.bundle.invalid/main.lynx.bundle"
    }
}
