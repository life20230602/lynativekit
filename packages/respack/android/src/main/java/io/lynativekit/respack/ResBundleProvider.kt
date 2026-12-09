package io.lynativekit.respack

import android.content.Context
import com.lynx.tasm.provider.LynxResourceCallback
import com.lynx.tasm.provider.LynxResourceProvider
import com.lynx.tasm.provider.LynxResourceRequest
import com.lynx.tasm.provider.LynxResourceResponse

/**
 * DYNAMIC_COMPONENT 资源提供者：把壳里写死的占位地址（[placeholder]，默认 https://res.bundle.invalid/main.lynx.bundle）
 * 解析成已封存的热更新版本入口，没有或校验不过就用 APK 内置的 [builtinAsset]（默认 null：没有封存版本时加载失败）。
 * 不联网。除了这个占位地址的任何动态组件请求都直接失败。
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
         * LynxResourceLoader 只认 LynxView 自己的运行时选项里的提供者（LynxEnv 全局表只进上下文登记表，动态组件不走它），
         * 而 Sparkling 创建 LynxView 时不留入口，所以在加载前经反射把提供者放进该 LynxView 的选项。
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
