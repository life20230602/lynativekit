package io.lynativekit.input

import com.lynx.tasm.behavior.Behavior
import com.lynx.tasm.behavior.LynxContext
import com.lynx.tasm.behavior.ui.LynxUI

/**
 * A native `<input>` element ([HostInputView]) that adds what the pages need on top of the official one:
 * - UI methods `focus`, `blur` (also hides the keyboard), `setValue` (official contract), `setSelectionRange`;
 * - `type="password"` (masked), `number`, `digit`, `tel`, `email`; `input-filter`, `maxlength`, `readonly`;
 * - a transparent `caret-color` (`transparent`, `rgba(…,0)`, `#RRGGBBAA` ending in 00, or no caret colour with fully
 *   transparent text) turns the native cursor off, for input layers that draw their own cursor;
 * - a non-focusable instance (`focusable={false}`) is the keyboard closer: calling `blur` on it hides the keyboard for
 *   the whole window. JS finds it by the id in host-names `node.imeCloser` (default `host-ime-closer`).
 */
object InputPlugin {
    /** Registers the element under [elementName]; add the result to the host's Lynx behaviors. */
    @JvmStatic
    @JvmOverloads
    fun behaviors(elementName: String = "input"): List<Behavior> = listOf(
        object : Behavior(elementName, false) {
            override fun createUI(context: LynxContext?): LynxUI<*> = HostInputView(context)
        },
    )
}
