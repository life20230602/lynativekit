// Copyright 2025 The Lynx Authors. All rights reserved.
// Licensed under the Apache License Version 2.0 that can be found in the
// LICENSE file in the root directory of this source tree.
// Modified for lynativekit (package, names, host interface); see README.md and NOTICE of the @lynativekit/input package.
package io.lynativekit.input

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.Spanned
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.appcompat.widget.AppCompatEditText
import com.lynx.react.bridge.Callback
import com.lynx.react.bridge.Dynamic
import com.lynx.react.bridge.ReadableMap
import com.lynx.react.bridge.ReadableType
import com.lynx.tasm.behavior.LynxContext
import com.lynx.tasm.behavior.LynxProp
import com.lynx.tasm.behavior.LynxUIMethod
import com.lynx.tasm.behavior.LynxUIMethodConstants
import com.lynx.tasm.behavior.ui.LynxUI
import com.lynx.tasm.event.LynxCustomEvent


class HostInputView(context: LynxContext?) : LynxUI<AppCompatEditText>(context) {
  private var textColor: Int? = null
  private var caretColor: Int? = null
  private var hintColor: Int? = null
  private var fontSize = 0f
  private var fontWeight = 0
  private var inputKind = "text"
  // input-filter source and compiled form; inputFilterRegex is null for an invalid pattern (ignored, never crashes).
  private var inputFilterPattern: String? = null
  private var inputFilterRegex: Regex? = null
  // maxlength: null means no limit.
  private var maxLength: Int? = null
  private var confirmType: String? = null
  private var readOnly = false
  private var defaultValueApplied = false
  // Text the element writes itself (value / default-value / setValue / filter re-run) bypasses the readonly block.
  private var programmaticEdit = false
  // input-filter also applies to composing text: finishComposingText only removes spans and does not call TextWatcher,
  // so characters let through while composing could not be cleaned up afterwards; deleting matches right away is the safe choice.
  private val regexInputFilter = InputFilter { source, start, end, dest, dstart, dend ->
    val regex = inputFilterRegex ?: return@InputFilter null
    filterInsertion(regex, dest, dstart, dend, source.subSequence(start, end))
  }
  private val readOnlyInputFilter = InputFilter { _, _, _, dest, dstart, dend ->
    if (readOnly && !programmaticEdit) dest.subSequence(dstart, dend) else null
  }

  // Avoids reading LynxBaseUI's generic field mView directly (missing transitive supertype lookup, null during unmount).
  private val editText: EditText?
    get() = (mView as Any?) as? EditText

  override fun createView(context: Context): AppCompatEditText {
    return AppCompatEditText(context).apply {
      setLines(1)
      setSingleLine()
      gravity = Gravity.CENTER_VERTICAL
      background = null
      imeOptions = imeOptionsFor(null)
      setHorizontallyScrolling(true)
      setPadding(0, 0, 0, 0)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        defaultFocusHighlightEnabled = false
      }
      // Note: createView runs inside the superclass constructor, before this class's fields (filters included) exist,
      // so filters are only set by applyFilters() once maxlength / input-filter / readonly arrive.
      // Enter and IME action keys always dispatch confirm and are consumed: JS bindconfirm decides whether to submit or
      // close the keyboard, so the default IME_ACTION_NEXT / single-line Enter never moves focus to a hidden input elsewhere.
      setOnEditorActionListener { view, _, event ->
        if (event != null) {
          val isEnter = event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
          // Hardware or synthetic Enter reports key down and key up; dispatch on key down only, so confirm fires once.
          if (!isEnter || event.action != KeyEvent.ACTION_DOWN) return@setOnEditorActionListener true
        }
        emitEvent("confirm", mapOf("value" to (view.text?.toString() ?: "")))
        true
      }
      addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
          emitEvent("input", mapOf("value" to (s?.toString() ?: "")))
        }
      })
      onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus ->
        if (hasFocus) {
          applyCaretStyle()
        } else {
          emitEvent("blur", null)
        }
      }
    }
  }

  override fun onLayoutUpdated() {
    super.onLayoutUpdated()
    val view = editText ?: return
    val paddingTop = mPaddingTop + mBorderTopWidth
    val paddingBottom = mPaddingBottom + mBorderBottomWidth
    val paddingLeft = mPaddingLeft + mBorderLeftWidth
    val paddingRight = mPaddingRight + mBorderRightWidth
    view.setPadding(paddingLeft, paddingTop, paddingRight, paddingBottom)
    if (shouldHideNativeCursor(caretColor, textColor)) {
      applyCaretStyle()
    }
  }

  @LynxProp(name = "value")
  fun setValue(value: String?) {
    val view = editText ?: return
    val next = value ?: ""
    if (next != (view.text?.toString() ?: "")) {
      setTextProgrammatically(view, next)
    }
    if (next.isEmpty()) {
      view.scrollTo(0, 0)
    }
  }

  // Lynx 4.0 default-value: written once, only while the input is empty; never overwrites typed text or a value already set.
  @LynxProp(name = "default-value")
  fun setDefaultValue(value: String?) {
    val view = editText ?: return
    if (defaultValueApplied) return
    val next = value ?: ""
    if (next.isEmpty()) return
    defaultValueApplied = true
    if ((view.text?.length ?: 0) == 0) {
      setTextProgrammatically(view, next)
      view.setSelection(view.text?.length ?: 0)
    }
  }

  // Lynx input types: text / number / digit / tel / email / password.
  // Combined with input-filter for the keyboard: password + "[^0-9]" gives the numeric password keyboard.
  @LynxProp(name = "type")
  fun setType(value: String?) {
    inputKind = normalizeInputKind(value)
    applyInputType()
  }

  @LynxProp(name = "input-filter")
  fun setInputFilter(value: String?) {
    val next = value?.takeIf { it.isNotEmpty() }
    if (next == inputFilterPattern) return
    inputFilterPattern = next
    inputFilterRegex = compileInputFilter(next)
    applyFilters()
    // input-filter takes part in choosing the password keyboard (numeric password), so refresh inputType.
    applyInputType()
  }

  @LynxProp(name = "maxlength")
  fun setMaxLength(value: Dynamic?) {
    val raw: Double? = value?.let { dyn ->
      when (dyn.type) {
        ReadableType.Int, ReadableType.Number, ReadableType.Long ->
          runCatching { dyn.asDouble() }.recoverCatching { dyn.asInt().toDouble() }.getOrNull()
        ReadableType.String -> dyn.asString()?.trim()?.toDoubleOrNull()
        else -> null
      }
    }
    val next = normalizeMaxLength(raw)
    if (next == maxLength) return
    maxLength = next
    applyFilters()
  }

  @LynxProp(name = "confirm-type")
  fun setConfirmType(value: String?) {
    confirmType = value
    val view = editText ?: return
    val next = imeOptionsFor(confirmType, inputKind)
    if (view.imeOptions == next) return
    view.imeOptions = next
    if (view.hasFocus()) restartInput(view)
  }

  // disabled only changes isEnabled, never isFocusable: the hidden keyboard closer (focusable={false}) is recognized by !view.isFocusable.
  @LynxProp(name = "disabled")
  fun setDisabled(value: Boolean) {
    val view = editText ?: return
    if (view.isEnabled == !value) return
    view.isEnabled = !value
  }

  // readonly: stays focusable and selectable; only user edits are blocked by an InputFilter, writes from the element still go through.
  @LynxProp(name = "readonly")
  fun setReadOnly(value: Boolean) {
    if (readOnly == value) return
    readOnly = value
    applyFilters()
  }

  /**
   * Rebuilds the keyboard in the order inputType -> imeOptions -> transformationMethod -> filters -> font/color/caret -> selection.
   * Changing inputType resets the typeface (monospace for password types) and transformationMethod, so the style is restored afterwards.
   */
  private fun applyInputType() {
    val view = editText ?: return
    val nextType = inputTypeFor(inputKind, inputFilterPattern)
    val mask = usesPasswordMask(inputKind)
    val masked = view.transformationMethod is PasswordTransformationMethod
    val nextIme = imeOptionsFor(confirmType, inputKind)
    val typeChanged = view.inputType != nextType || masked != mask
    if (!typeChanged) {
      if (view.imeOptions != nextIme) {
        view.imeOptions = nextIme
        if (view.hasFocus()) restartInput(view)
      }
      return
    }
    val length = view.text?.length ?: 0
    val selStart = view.selectionStart.coerceIn(0, length)
    val selEnd = view.selectionEnd.coerceIn(0, length)
    view.inputType = nextType
    view.imeOptions = nextIme
    view.transformationMethod = if (mask) PasswordTransformationMethod.getInstance() else null
    applyFilters()
    applyFieldStyle()
    val len = view.text?.length ?: 0
    val start = selStart.coerceAtMost(len)
    val end = selEnd.coerceAtMost(len)
    view.setSelection(minOf(start, end), maxOf(start, end))
    // Switching type while focused (for example showing / hiding a password) refreshes the keyboard without closing it.
    if (view.hasFocus()) restartInput(view)
  }

  private fun buildFilters(): Array<InputFilter> {
    val list = ArrayList<InputFilter>(3)
    if (readOnly) list.add(readOnlyInputFilter)
    if (inputFilterRegex != null) list.add(regexInputFilter)
    // LengthFilter goes after the regex so only kept characters count; it already avoids cutting a UTF-16 surrogate pair.
    maxLength?.let { list.add(InputFilter.LengthFilter(it)) }
    return list.toTypedArray()
  }

  private fun applyFilters() {
    val view = editText ?: return
    view.filters = buildFilters()
    // Existing text (an earlier value / default-value) is re-run through the new rules; not while composing, so the IME is not interrupted.
    val editable = view.text ?: return
    if (hasComposingSpan(editable)) return
    val current = editable.toString()
    val sanitized = sanitizeText(current, inputFilterRegex, maxLength)
    if (sanitized != current) {
      val caret = view.selectionEnd.coerceIn(0, sanitized.length)
      setTextProgrammatically(view, sanitized)
      view.setSelection(caret.coerceAtMost(view.text?.length ?: 0))
    }
  }

  private fun setTextProgrammatically(view: EditText, text: String) {
    programmaticEdit = true
    try {
      view.setText(text)
    } finally {
      programmaticEdit = false
    }
  }

  private fun restartInput(view: EditText) {
    val imm = lynxContext.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
    imm.restartInput(view)
  }

  // Lynx setSelectionRange: reads selectionStart / selectionEnd and clamps them to [0, text length].
  @LynxUIMethod
  fun setSelectionRange(params: ReadableMap, callback: Callback) {
    val view = editText ?: run {
      callback.invoke(LynxUIMethodConstants.UNKNOWN, "view unavailable")
      return
    }
    val len = view.text?.length ?: 0
    fun readIndex(key: String, fallback: Int): Int =
      if (params.hasKey(key) && !params.isNull(key)) runCatching { params.getInt(key) }.getOrDefault(fallback) else fallback
    val start = readIndex("selectionStart", view.selectionStart).coerceIn(0, len)
    val end = readIndex("selectionEnd", start).coerceIn(0, len)
    view.setSelection(minOf(start, end), maxOf(start, end))
    callback.invoke(LynxUIMethodConstants.SUCCESS)
  }

  @LynxUIMethod
  fun focus(params: ReadableMap, callback: Callback) {
    val view = editText ?: run {
      callback.invoke(LynxUIMethodConstants.UNKNOWN, "view unavailable")
      return
    }
    if (view.requestFocus()) {
      if (showSoftInput(view)) {
        callback.invoke(LynxUIMethodConstants.SUCCESS)
      } else {
        callback.invoke(LynxUIMethodConstants.UNKNOWN, "fail to show keyboard")
      }
    } else {
      callback.invoke(LynxUIMethodConstants.UNKNOWN, "fail to focus")
    }
  }

  // Same contract as the official Lynx input: replace the text, caret at requested cursor or end, then answer.
  @LynxUIMethod
  fun setValue(params: ReadableMap, callback: Callback) {
    val view = editText ?: run {
      callback.invoke(LynxUIMethodConstants.UNKNOWN, "view unavailable")
      return
    }
    val value = if (params.hasKey("value") && !params.isNull("value")) params.getString("value") ?: "" else ""
    if (value != (view.text?.toString() ?: "")) {
      setTextProgrammatically(view, value)
    }
    val len = view.text?.length ?: 0
    val caret = if (params.hasKey("cursor") && !params.isNull("cursor")) {
      runCatching { params.getInt("cursor") }.getOrDefault(len).coerceIn(0, len)
    } else {
      len
    }
    view.setSelection(caret)
    if (value.isEmpty()) {
      view.scrollTo(0, 0)
    }
    callback.invoke(LynxUIMethodConstants.SUCCESS)
  }

  @LynxUIMethod
  fun blur(params: ReadableMap, callback: Callback) {
    val view = editText ?: run {
      callback.invoke(LynxUIMethodConstants.SUCCESS)
      return
    }
    val imm = lynxContext.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
    // A hidden, non-focusable input (host-names node.imeCloser, default #host-ime-closer) closes the keyboard window-wide, for example on navigation.
    if (!view.isFocusable) {
      imm?.hideSoftInputFromWindow(view.windowToken, 0)
      callback.invoke(LynxUIMethodConstants.SUCCESS)
      return
    }
    // A normal input releases focus only while it holds it, and closes the keyboard on the main thread only after checking focus did not move to
    // another input, so a hidden page losing focus or switching between inputs never closes the active input's keyboard.
    if (view.hasFocus()) {
      view.clearFocus()
      view.post {
        val currentFocus = view.rootView?.findFocus()
        if (currentFocus !is EditText || !currentFocus.isFocusable) {
          imm?.hideSoftInputFromWindow(view.windowToken, 0)
        }
      }
    }
    callback.invoke(LynxUIMethodConstants.SUCCESS)
  }

  private fun showSoftInput(view: EditText): Boolean {
    val imm = lynxContext.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return false
    return imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT, null)
  }

  @LynxProp(name = "placeholder")
  fun setPlaceHolder(value: String?) {
    val view = editText ?: return
    view.hint = value ?: ""
    applyFieldStyle()
  }

  @LynxProp(name = "text-color")
  fun setTextColor(value: String?) {
    if (value.isNullOrBlank()) {
      textColor = null
      applyFieldStyle()
      return
    }
    val parsed = parseCssColor(value) ?: return
    textColor = parsed
    applyFieldStyle()
  }

  @LynxProp(name = "color")
  fun setCssColor(value: Int) {
    textColor = value
    applyFieldStyle()
  }

  @LynxProp(name = "-x-placeholder-color")
  fun setXPlaceholderColor(value: Int) {
    hintColor = value
    applyFieldStyle()
  }

  @LynxProp(name = "placeholder-color")
  fun setPlaceholderColor(value: Int) {
    hintColor = value
    applyFieldStyle()
  }

  override fun setFontSize(value: Float) {
    super.setFontSize(value)
    fontSize = value
    applyFieldStyle()
  }

  override fun setCaretColor(color: String?) {
    super.setCaretColor(color)
    if (isCaretResetValue(color)) {
      caretColor = null
      applyCaretStyle()
      return
    }
    val parsed = parseCssColor(color) ?: return
    caretColor = parsed
    applyCaretStyle()
  }

  @LynxProp(name = "font-weight")
  fun setFontWeight(value: Int) {
    fontWeight = value
    applyFieldStyle()
  }

  private fun applyCaretStyle() {
    val view = editText ?: return
    if (shouldHideNativeCursor(caretColor, textColor)) {
      view.isCursorVisible = false
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        view.textCursorDrawable?.mutate()?.setTint(Color.TRANSPARENT)
      }
    } else {
      view.isCursorVisible = true
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val parsed = caretColor
        if (parsed != null) {
          view.textCursorDrawable?.mutate()?.setTint(parsed)
        } else {
          view.textCursorDrawable?.mutate()?.setTintList(null)
        }
      }
    }
  }

  private fun applyFieldStyle() {
    val view = editText ?: return
    // Lynx passes font-size already scaled to device px; the unset default is 14 CSS px (dip).
    if (fontSize > 0f) view.setTextSize(TypedValue.COMPLEX_UNIT_PX, fontSize)
    else view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
    view.typeface = typefaceFor(fontWeight)
    applyCaretStyle()
    val color = textColor ?: return
    view.setTextColor(color)
    val hint = hintColor ?: if (colorAlpha(color) > 2) (color and 0x00FFFFFF) or (0x9E shl 24) else return
    view.setHintTextColor(hint)
  }

  private fun typefaceFor(weight: Int): Typeface {
    val css = when (weight) {
      1, 8 -> 700
      2 -> 100
      3 -> 200
      4 -> 300
      6 -> 500
      7 -> 600
      9 -> 800
      10 -> 900
      else -> 400
    }
    return if (Build.VERSION.SDK_INT >= 28) Typeface.create(Typeface.DEFAULT, css, false)
    else Typeface.create(Typeface.DEFAULT, if (css >= 600) Typeface.BOLD else Typeface.NORMAL)
  }

  private fun emitEvent(name: String, value: Map<String, Any>?) {
    val detail = LynxCustomEvent(sign, name)
    value?.forEach { (key, v) -> detail.addDetail(key, v) }
    lynxContext.eventEmitter.sendCustomEvent(detail)
  }

  companion object {
    /** input-filter that marks a digits-only password (numeric password keyboard). */
    const val DIGITS_ONLY_FILTER = "[^0-9]"

    fun normalizeInputKind(raw: String?): String = when (raw?.trim()?.lowercase(java.util.Locale.ROOT)) {
      "password" -> "password"
      "number" -> "number"
      "digit" -> "digit"
      "tel" -> "tel"
      "email" -> "email"
      else -> "text"
    }

    /** Maps type and input-filter to an Android InputType (pure function, asserted directly in JVM tests). */
    fun inputTypeFor(type: String?, inputFilter: String?): Int = when (normalizeInputKind(type)) {
      "password" ->
        if (inputFilter == DIGITS_ONLY_FILTER) InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
      "number" -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_NORMAL
      "digit" -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
      "tel" -> InputType.TYPE_CLASS_PHONE
      // Like TextInputType.visiblePassword: plain text (transformationMethod = null) that makes IMEs such as Gboard switch to
      // an ASCII QWERTY layout with a number row and no composition candidates, laid out like the password keyboard.
      "email" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
      else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_NORMAL
    }

    /** Only password uses PasswordTransformationMethod (masked); every other type has transformationMethod = null. */
    fun usesPasswordMask(type: String?): Boolean = normalizeInputKind(type) == "password"

    /**
     * Maps confirm-type and type to imeOptions:
     * NONE when unset, DONE for unknown values, always with NO_EXTRACT_UI; email / password also add IME_FLAG_FORCE_ASCII.
     */
    fun imeOptionsFor(confirmType: String?, type: String? = null): Int {
      val action = when (confirmType?.trim()?.lowercase(java.util.Locale.ROOT)) {
        null, "" -> EditorInfo.IME_ACTION_NONE
        "send" -> EditorInfo.IME_ACTION_SEND
        "search" -> EditorInfo.IME_ACTION_SEARCH
        "go" -> EditorInfo.IME_ACTION_GO
        "next" -> EditorInfo.IME_ACTION_NEXT
        else -> EditorInfo.IME_ACTION_DONE
      }
      val asciiFlag = when (normalizeInputKind(type)) {
        "email", "password" -> EditorInfo.IME_FLAG_FORCE_ASCII
        else -> 0
      }
      return action or EditorInfo.IME_FLAG_NO_EXTRACT_UI or asciiFlag
    }

    /** maxlength: a positive integer below Int.MAX_VALUE limits the length; anything else (non-numeric, 0, negative, reset) gives null, no limit. */
    fun normalizeMaxLength(raw: Double?): Int? {
      if (raw == null || raw.isNaN() || raw < 1.0 || raw >= Int.MAX_VALUE.toDouble()) return null
      return raw.toInt()
    }

    /** Compiles the input-filter pattern; an empty or invalid pattern gives null (ignored, never throws). */
    fun compileInputFilter(pattern: String?): Regex? {
      if (pattern.isNullOrEmpty()) return null
      return runCatching { Regex(pattern) }.getOrNull()
    }

    /**
     * input-filter semantics: every character matching the pattern is deleted (for example "[^0-9]" keeps digits only).
     * The whole text after the insertion is evaluated so anchored rules such as "^\\s" work; if a match would touch existing
     * text outside the insertion, only the inserted part is filtered and existing text is never changed. null means accept as is (spans kept).
     */
    fun filterInsertion(regex: Regex, dest: CharSequence, dstart: Int, dend: Int, source: CharSequence): CharSequence? {
      if (source.isEmpty()) return null
      val insert = source.toString()
      val safeStart = dstart.coerceIn(0, dest.length)
      val safeEnd = dend.coerceIn(safeStart, dest.length)
      val prefix = dest.subSequence(0, safeStart).toString()
      val suffix = dest.subSequence(safeEnd, dest.length).toString()
      val full = prefix + insert + suffix
      val cleaned = runCatching { full.replace(regex, "") }.getOrDefault(full)
      if (cleaned == full) return null
      if (cleaned.length >= prefix.length + suffix.length && cleaned.startsWith(prefix) && cleaned.endsWith(suffix)) {
        val kept = cleaned.substring(prefix.length, cleaned.length - suffix.length)
        return if (kept == insert) null else kept
      }
      val segment = runCatching { insert.replace(regex, "") }.getOrDefault(insert)
      return if (segment == insert) null else segment
    }

    /** Truncates to a UTF-16 length without splitting a surrogate pair (same as iOS LNKTruncateToMaxLength). */
    fun truncateToMaxLength(text: String, maxLength: Int?): String {
      if (maxLength == null || maxLength <= 0 || text.length <= maxLength) return text
      var limit = maxLength
      if (Character.isHighSurrogate(text[limit - 1]) && Character.isLowSurrogate(text[limit])) limit -= 1
      return text.substring(0, limit)
    }

    /** Applies input-filter and maxlength to the whole existing text. */
    fun sanitizeText(text: String, regex: Regex?, maxLength: Int?): String {
      val filtered = if (regex != null) runCatching { text.replace(regex, "") }.getOrDefault(text) else text
      return truncateToMaxLength(filtered, maxLength)
    }

    fun hasComposingSpan(text: CharSequence): Boolean {
      val spanned = text as? Spanned ?: return false
      return spanned.getSpans(0, spanned.length, Any::class.java).any {
        (spanned.getSpanFlags(it) and Spanned.SPAN_COMPOSING) != 0
      }
    }

    fun colorAlpha(color: Int): Int = (color ushr 24) and 0xFF

    fun isCaretResetValue(raw: String?): Boolean {
      val trimmed = raw?.trim() ?: return true
      return trimmed.isEmpty() ||
        trimmed.equals("auto", ignoreCase = true) ||
        trimmed.equals("initial", ignoreCase = true) ||
        trimmed.equals("unset", ignoreCase = true) ||
        trimmed.equals("inherit", ignoreCase = true)
    }

    /**
     * When caret-color is explicitly transparent (alpha 0), or no opaque caret-color is set and the text color is fully
     * transparent, EditText.isCursorVisible is turned off, so no native caret leaks (some ROMs draw it before the first layout).
     */
    fun shouldHideNativeCursor(caretColor: Int?, textColor: Int?): Boolean {
      if (caretColor != null) {
        return colorAlpha(caretColor) == 0
      }
      return textColor != null && colorAlpha(textColor) == 0
    }

    fun parseCssColor(raw: String?): Int? {
      val trimmed = raw?.trim() ?: return null
      if (trimmed.isEmpty()) return null
      val lower = trimmed.lowercase(java.util.Locale.ROOT)
      when (lower) {
        "transparent" -> return 0x00000000
        "black" -> return 0xFF000000.toInt()
        "white" -> return 0xFFFFFFFF.toInt()
        "red" -> return 0xFFFF0000.toInt()
        "green" -> return 0xFF008000.toInt()
        "blue" -> return 0xFF0000FF.toInt()
      }
      if ((lower.startsWith("rgb(") || lower.startsWith("rgba(")) && lower.endsWith(")")) {
        return parseRgbFunctionalColor(lower.substring(lower.indexOf('(') + 1, lower.length - 1))
      }
      val hex = if (lower.startsWith("#")) lower.substring(1) else lower
      if (hex.length != 3 && hex.length != 4 && hex.length != 6 && hex.length != 8) {
        return null
      }
      for (ch in hex) {
        val valid = (ch in '0'..'9') || (ch in 'a'..'f')
        if (!valid) return null
      }
      return when (hex.length) {
        // CSS #RGB -> #FFRRGGBB
        3 -> {
          val r = hexNibble(hex[0]) * 17
          val g = hexNibble(hex[1]) * 17
          val b = hexNibble(hex[2]) * 17
          (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        // CSS #RGBA -> Android #AARRGGBB (the 4th digit is alpha, unlike the first byte in Android Color.parseColor)
        4 -> {
          val r = hexNibble(hex[0]) * 17
          val g = hexNibble(hex[1]) * 17
          val b = hexNibble(hex[2]) * 17
          val a = hexNibble(hex[3]) * 17
          (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        // CSS #RRGGBB -> #FFRRGGBB
        6 -> {
          val rgb = hex.toLong(16).toInt()
          (0xFF shl 24) or (rgb and 0x00FFFFFF)
        }
        // CSS #RRGGBBAA -> Android #AARRGGBB (the last two digits are alpha)
        8 -> {
          val rgba = hex.toLong(16)
          val r = ((rgba ushr 24) and 0xFFL).toInt()
          val g = ((rgba ushr 16) and 0xFFL).toInt()
          val b = ((rgba ushr 8) and 0xFFL).toInt()
          val a = (rgba and 0xFFL).toInt()
          (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        else -> null
      }
    }

    private fun hexNibble(ch: Char): Int = when (ch) {
      in '0'..'9' -> ch - '0'
      in 'a'..'f' -> ch - 'a' + 10
      else -> 0
    }

    private fun parseRgbFunctionalColor(inner: String): Int? {
      val rgbTokens: List<String>
      val alphaToken: String?
      if (inner.contains(',')) {
        val parts = inner.split(',')
        if (parts.size != 3 && parts.size != 4) return null
        rgbTokens = parts.subList(0, 3)
        alphaToken = if (parts.size == 4) parts[3] else null
      } else {
        val slashParts = inner.split('/')
        if (slashParts.size > 2) return null
        val spaceTokens = slashParts[0].trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (spaceTokens.size == 3) {
          rgbTokens = spaceTokens
          alphaToken = if (slashParts.size == 2) slashParts[1] else null
        } else if (spaceTokens.size == 4 && slashParts.size == 1) {
          rgbTokens = spaceTokens.subList(0, 3)
          alphaToken = spaceTokens[3]
        } else {
          return null
        }
      }
      val r = parseRgbChannel(rgbTokens[0]) ?: return null
      val g = parseRgbChannel(rgbTokens[1]) ?: return null
      val b = parseRgbChannel(rgbTokens[2]) ?: return null
      val a = if (alphaToken != null) parseAlphaChannel(alphaToken) ?: return null else 255
      return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun parseRgbChannel(raw: String): Int? {
      val token = raw.trim()
      if (token.isEmpty()) return null
      return if (token.endsWith("%")) {
        val pct = token.dropLast(1).trim().toDoubleOrNull() ?: return null
        ((pct.coerceIn(0.0, 100.0) / 100.0) * 255.0 + 0.5).toInt().coerceIn(0, 255)
      } else {
        val num = token.toDoubleOrNull() ?: return null
        (num.coerceIn(0.0, 255.0) + 0.5).toInt().coerceIn(0, 255)
      }
    }

    private fun parseAlphaChannel(raw: String): Int? {
      val token = raw.trim()
      if (token.isEmpty()) return null
      val ratio = if (token.endsWith("%")) {
        val pct = token.dropLast(1).trim().toDoubleOrNull() ?: return null
        (pct / 100.0).coerceIn(0.0, 1.0)
      } else {
        val num = token.toDoubleOrNull() ?: return null
        num.coerceIn(0.0, 1.0)
      }
      return (ratio * 255.0 + 0.5).toInt().coerceIn(0, 255)
    }
  }
}
