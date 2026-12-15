package io.lynativekit.statusbar

import android.app.Activity
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.doOnAttach
import io.lynativekit.core.HostListener
import io.lynativekit.core.HostPlugins
import io.lynativekit.core.PluginHost
import java.lang.ref.WeakReference
import kotlin.math.ceil

/**
 * System bars follow the page (module `HostStatusBar`): status bar colour and icon shade (`setStyle`), navigation bar
 * colour and icon shade (`setNavigationStyle`), and the edge-to-edge launch page (`setStartupFullscreen`).
 *
 * Fullscreen: the decor stops fitting the system bars, both bars turn transparent with light icons, the colour strips
 * hide and the content frame from [wrapContent] drops its padding. Page colours JS sends meanwhile are remembered and
 * put back when fullscreen ends. On Android 15+ (edge to edge is forced) the bar colours are drawn as strips in the decor.
 */
object StatusBarPlugin {
    /** Colour shown under the bars before JS sent any (and the host canvas). */
    @JvmStatic
    var canvasColor: Int = 0xFFF3F5F7.toInt()

    /** Whether a cold start begins fullscreen (set true when the window background is launch artwork). */
    @JvmStatic
    var startsFullscreen: Boolean = false

    /** Set false when the host manages decor fitting, cutout mode and contrast itself. */
    @JvmStatic
    var manageWindow: Boolean = true

    private const val STRIP_TAG = "lynativekit-status-strip"
    private const val NAV_STRIP_TAG = "lynativekit-navigation-strip"

    private data class BarStyle(val color: Int?, val darkIcons: Boolean)

    private var installed = false
    private var lastStatus: BarStyle? = null
    private var lastNavigation: BarStyle? = null
    private var fullscreen = false
    private var frame: WeakReference<FrameLayout>? = null

    @JvmStatic
    @Synchronized
    fun install() {
        if (installed) return
        installed = true
        HostPlugins.registerModule("statusBar", StatusBarModule::class.java)
        HostPlugins.addListener(object : HostListener {
            override fun onAttached(host: PluginHost) {
                fullscreen = startsFullscreen
                if (manageWindow) configureWindow(host.activity)
            }

            override fun onResumed(host: PluginHost) {
                restoreStatusIcons(host.activity)
            }
        })
    }

    /** True while the launch page is fullscreen. */
    @JvmStatic
    fun isFullscreen(): Boolean = fullscreen

    /**
     * Wraps the app's LynxView in a frame that pads for the system bars, display cutout and keyboard (none while
     * fullscreen). Use it as the Activity content when the plugin manages the window. Re-applies the status icon shade
     * when system UI hands the bars back (permission dialogs, notification shade, some ROM gestures reset it).
     */
    /**
     * How much of the box the system bars, cutout or keyboard really cover (left, top, right, bottom). Only used on Android 15+;
     * older systems avoid the bars and the keyboard themselves (see wrapContent). With Android 15+ edge to edge the window fills
     * the screen and adjustResize no longer shrinks it, so the cover is the whole inset. Some ROMs (seen on Huawei / Honor) still
     * place the window below the status bar and shrink it above the keyboard: the box already avoids them and the cover is 0.
     * The covered area is the window's visible display frame (system bars and keyboard already taken out), compared with where
     * the box sits on screen; falls back to the screen bounds, then to the raw insets, when it cannot be measured.
     */
    private fun coveredSides(activity: Activity, view: View, left: Int, top: Int, right: Int, bottom: Int): IntArray {
        val raw = intArrayOf(left, top, right, bottom)
        if (view.width <= 0 || view.height <= 0) return raw
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        val viewRight = location[0] + view.width
        val viewBottom = location[1] + view.height
        val visible = Rect().also { view.getWindowVisibleDisplayFrame(it) }
        if (visible.width() > 0 && visible.height() > 0) {
            lastVisibleFrame = Rect(visible)
            return intArrayOf(
                (visible.left - location[0]).coerceIn(0, left),
                (visible.top - location[1]).coerceIn(0, top),
                (viewRight - visible.right).coerceIn(0, right),
                (viewBottom - visible.bottom).coerceIn(0, bottom),
            )
        }
        val screen = runCatching {
            if (Build.VERSION.SDK_INT >= 30) activity.windowManager.maximumWindowMetrics.bounds else null
        }.getOrNull() ?: return raw
        return intArrayOf(
            (screen.left + left - location[0]).coerceIn(0, left),
            (screen.top + top - location[1]).coerceIn(0, top),
            (viewRight - (screen.right - right)).coerceIn(0, right),
            (viewBottom - (screen.bottom - bottom)).coerceIn(0, bottom),
        )
    }

    private var lastVisibleFrame: Rect? = null

    @JvmStatic
    fun wrapContent(activity: Activity, content: View): FrameLayout {
        val box = FrameLayout(activity)
        (content.parent as? ViewGroup)?.removeView(content)
        box.addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        ViewCompat.setOnApplyWindowInsetsListener(box) { v, insets ->
            // Android 14 and older: the decor avoids the system bars and adjustResize shrinks the window above the keyboard, so
            // the box never pads. Some ROMs (Huawei Enjoy 60, HarmonyOS 3.0) still report those insets to the app; padding by them
            // gave a blank band under the status bar and a page avoiding the keyboard twice.
            if (fullscreen || Build.VERSION.SDK_INT < 35) {
                v.setPadding(0, 0, 0, 0)
            } else {
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
                val cover = coveredSides(activity, v, bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
                v.setPadding(cover[0], cover[1], cover[2], cover[3])
            }
            WindowInsetsCompat.CONSUMED
        }
        // The padding depends on where the box sits on screen (see coveredSides); re-apply when the system moves or resizes it.
        box.addOnLayoutChangeListener { v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom) ViewCompat.requestApplyInsets(v)
        }
        // On some devices the visible display frame (keyboard, bars) only settles after the insets callback: re-apply once
        // layout finishes with a different visible frame.
        box.viewTreeObserver.addOnGlobalLayoutListener {
            val visible = Rect().also { box.getWindowVisibleDisplayFrame(it) }
            if (!fullscreen && Build.VERSION.SDK_INT >= 35 && visible.width() > 0 && visible != lastVisibleFrame) {
                lastVisibleFrame = Rect(visible)
                ViewCompat.requestApplyInsets(box)
            }
        }
        box.doOnAttach { attached ->
            WindowCompat.getInsetsController(activity.window, attached).addOnControllableInsetsChangedListener { _, types ->
                if (types and WindowInsetsCompat.Type.statusBars() != 0) restoreStatusIcons(activity)
            }
        }
        frame = WeakReference(box)
        return box
    }

    internal fun setStyle(activity: Activity, color: Int?, darkIcons: Boolean) {
        lastStatus = BarStyle(color, darkIcons)
        if (!fullscreen) applyStatus(activity, color, darkIcons)
    }

    internal fun setNavigationStyle(activity: Activity, color: Int?, darkIcons: Boolean) {
        lastNavigation = BarStyle(color, darkIcons)
        if (!fullscreen) applyNavigation(activity, color, darkIcons)
    }

    /** Main thread. Returns the system bar heights in dp (top, bottom). */
    internal fun setStartupFullscreen(activity: Activity, on: Boolean): Pair<Int, Int> {
        if (fullscreen != on) {
            fullscreen = on
            if (manageWindow) applyWindowMode(activity)
        }
        val bars = ViewCompat.getRootWindowInsets(activity.window.decorView)
            ?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        return dp(activity, bars?.top ?: 0) to dp(activity, bars?.bottom ?: 0)
    }

    /** Puts back the icon shade the current page wants (light icons while fullscreen). */
    @JvmStatic
    fun restoreStatusIcons(activity: Activity) {
        val window = activity.window
        WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars =
            if (fullscreen) false else lastStatus?.darkIcons ?: true
    }

    private fun configureWindow(activity: Activity) {
        val window = activity.window
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        applyWindowMode(activity)
    }

    private fun applyWindowMode(activity: Activity) {
        WindowCompat.setDecorFitsSystemWindows(activity.window, !fullscreen)
        if (fullscreen) enterFullscreen(activity) else leaveFullscreen(activity)
        frame?.get()?.let { box ->
            if (fullscreen) box.setPadding(0, 0, 0, 0)
            ViewCompat.requestApplyInsets(box)
        }
    }

    private fun dp(activity: Activity, px: Int): Int {
        val density = activity.resources.displayMetrics.density
        return if (px <= 0 || density <= 0f) 0 else ceil(px / density).toInt()
    }

    private fun applyStatus(activity: Activity, color: Int?, darkIcons: Boolean) {
        val window = activity.window
        if (color != null) {
            if (Build.VERSION.SDK_INT >= 35) {
                // Android 15+ draws the status bar transparent and ignores statusBarColor: paint a strip under it.
                paintStatusStrip(activity, color)
            } else {
                @Suppress("DEPRECATION")
                window.statusBarColor = color
            }
        }
        WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = darkIcons
    }

    private fun applyNavigation(activity: Activity, color: Int?, darkIcons: Boolean) {
        val window = activity.window
        if (color != null) {
            if (Build.VERSION.SDK_INT >= 35) {
                paintNavigationStrip(activity, color)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // Dark navigation icons need API 26; below that keep the host default so the icons stay visible.
                @Suppress("DEPRECATION")
                window.navigationBarColor = color
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightNavigationBars = darkIcons
        }
    }

    private fun paintStatusStrip(activity: Activity, color: Int) {
        val decor = activity.window.decorView as? ViewGroup ?: return
        val strip = decor.findViewWithTag<View>(STRIP_TAG) ?: View(activity).also {
            it.tag = STRIP_TAG
            it.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            decor.addView(it, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, Gravity.TOP))
        }
        val height = ViewCompat.getRootWindowInsets(decor)?.getInsets(WindowInsetsCompat.Type.statusBars())?.top
            ?: (24 * activity.resources.displayMetrics.density).toInt() // insets not dispatched yet: the usual 24dp
        fitStrip(strip, coveredTop(activity, decor, height))
        strip.setBackgroundColor(color)
    }

    /**
     * A strip exactly the navigation bar's height at the bottom of the decor. The content frame pads by
     * max(navigation bar, keyboard), so the strip only covers that padding, never an input bar above the keyboard.
     */
    private fun paintNavigationStrip(activity: Activity, color: Int) {
        val decor = activity.window.decorView as? ViewGroup ?: return
        val strip = decor.findViewWithTag<View>(NAV_STRIP_TAG) ?: View(activity).also { view ->
            view.tag = NAV_STRIP_TAG
            view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            decor.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, Gravity.BOTTOM))
            ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
                fitStrip(v, coveredBottom(activity, decor, insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom))
                insets
            }
            ViewCompat.requestApplyInsets(view)
        }
        ViewCompat.getRootWindowInsets(decor)?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom
            ?.let { fitStrip(strip, coveredBottom(activity, decor, it)) }
        strip.setBackgroundColor(color)
    }

    /**
     * The strips only paint the part of the window a bar really covers. Some ROMs (seen on Huawei / Honor) still place the
     * window below the status bar and above the navigation bar under Android 15+; a full-height strip there would cover the
     * top or bottom of the page. Falls back to the inset when the position cannot be measured.
     */
    private fun coveredTop(activity: Activity, decor: View, inset: Int): Int {
        val screen = screenBounds(activity) ?: return inset
        if (inset <= 0 || decor.height <= 0) return inset.coerceAtLeast(0)
        val location = IntArray(2)
        decor.getLocationOnScreen(location)
        return (screen.top + inset - location[1]).coerceIn(0, inset)
    }

    private fun coveredBottom(activity: Activity, decor: View, inset: Int): Int {
        val screen = screenBounds(activity) ?: return inset
        if (inset <= 0 || decor.height <= 0) return inset.coerceAtLeast(0)
        val location = IntArray(2)
        decor.getLocationOnScreen(location)
        return (location[1] + decor.height - (screen.bottom - inset)).coerceIn(0, inset)
    }

    private fun screenBounds(activity: Activity): android.graphics.Rect? = runCatching {
        if (Build.VERSION.SDK_INT >= 30) activity.windowManager.maximumWindowMetrics.bounds else null
    }.getOrNull()

    private fun fitStrip(strip: View, height: Int) {
        if (strip.layoutParams.height != height) strip.layoutParams = strip.layoutParams.apply { this.height = height }
    }

    /** Transparent bars, light icons, strips hidden: the launch artwork shows under both bars. */
    private fun enterFullscreen(activity: Activity) {
        val window = activity.window
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        val decor = window.decorView as? ViewGroup
        decor?.findViewWithTag<View>(STRIP_TAG)?.visibility = View.GONE
        decor?.findViewWithTag<View>(NAV_STRIP_TAG)?.visibility = View.GONE
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    /** Back to the page colours, or [canvasColor] when JS has sent none yet. */
    private fun leaveFullscreen(activity: Activity) {
        val decor = activity.window.decorView as? ViewGroup
        decor?.findViewWithTag<View>(STRIP_TAG)?.visibility = View.VISIBLE
        decor?.findViewWithTag<View>(NAV_STRIP_TAG)?.visibility = View.VISIBLE
        val status = lastStatus ?: BarStyle(canvasColor, true)
        applyStatus(activity, status.color ?: canvasColor, status.darkIcons)
        val navigation = lastNavigation ?: BarStyle(canvasColor, true)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            @Suppress("DEPRECATION")
            activity.window.navigationBarColor = canvasColor
        }
        applyNavigation(activity, navigation.color ?: canvasColor, navigation.darkIcons)
    }
}
