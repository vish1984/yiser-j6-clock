package com.vish.j6clock

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.abs

/**
 * J6 Clock — reads a JieLi Yiser-J6 BLE remote (paired as a normal HID device).
 *
 * DIAGNOSTIC mode exists to answer one question definitively: what does each
 * physical button emit? It captures EVERY input channel — keys, mouse movement,
 * scroll, mouse buttons, and raw pointer-capture motion — and shows a running
 * event counter so you can tell whether anything is arriving at all. If the
 * arrows are mouse movement (very likely on a "hid_mouse"), they only reach an
 * app through pointer capture, which this build turns on with one tap and a big
 * visible capture box.
 *
 * CLOCK mode: hour = 2 arrows, minute = 2 arrows (nearest 5), CENTER = reset.
 */
class MainActivity : Activity() {

    private val slots = listOf("UP", "DOWN", "LEFT", "RIGHT", "CENTER")
    private val arrows = setOf("UP", "DOWN", "LEFT", "RIGHT")

    private val moveTok = mapOf("UP" to -1001, "DOWN" to -1002, "LEFT" to -1003, "RIGHT" to -1004)
    private val scrollTok = mapOf("UP" to -2001, "DOWN" to -2002, "LEFT" to -2003, "RIGHT" to -2004)

    private lateinit var prefs: SharedPreferences
    private val mapping = HashMap<String, Int>()
    private var awaitingSlot: String? = null
    private var mode = "DIAG"
    private var capturing = false
    private var rawCount = 0

    private val presses = ArrayList<String>()
    private var hourVal: Int? = null
    private var minuteVal: Int? = null

    private lateinit var modeBtn: Button
    private lateinit var captureBtn: Button
    private lateinit var counterText: TextView
    private lateinit var captureBox: CaptureView
    private lateinit var diagPanel: LinearLayout
    private lateinit var clockPanel: LinearLayout
    private lateinit var lastEventText: TextView
    private lateinit var mapText: TextView
    private lateinit var logText: TextView
    private lateinit var timeText: TextView
    private lateinit var progressText: TextView
    private val assignButtons = HashMap<String, Button>()
    private val logLines = ArrayList<String>()

    private var lastDirTok = 0
    private var lastDirAt = 0L
    private var lastX = 0f
    private var lastY = 0f

    private val hourTable: Map<Pair<String, String>, Int> = mapOf(
        ("UP" to "UP") to 12, ("UP" to "RIGHT") to 1, ("RIGHT" to "UP") to 2,
        ("RIGHT" to "RIGHT") to 3, ("RIGHT" to "DOWN") to 4, ("DOWN" to "RIGHT") to 5,
        ("DOWN" to "DOWN") to 6, ("DOWN" to "LEFT") to 7, ("LEFT" to "DOWN") to 8,
        ("LEFT" to "LEFT") to 9, ("LEFT" to "UP") to 10, ("UP" to "LEFT") to 11
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("j6map", Context.MODE_PRIVATE)
        loadMapping()
        setContentView(buildUi())
        refreshMapText(); refreshAssignLabels(); showMode(); refreshCaptureUi()
    }

    private fun dp(v: Int) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun label(text: String, size: Float, bold: Boolean = false): TextView {
        val t = TextView(this)
        t.text = text
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD)
        return t
    }

    private fun space(h: Int): View {
        val v = View(this)
        v.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(h))
        return v
    }

    /** Large, visible surface that captures every pointer channel. */
    inner class CaptureView(ctx: Context) : View(ctx) {
        init { isFocusable = true; isFocusableInTouchMode = true }
        override fun onCapturedPointerEvent(e: MotionEvent): Boolean { bump(); handleMotion(e, "CAPTURED"); return true }
        override fun onGenericMotionEvent(e: MotionEvent): Boolean { bump(); if (handleMotion(e, "MOTION")) return true; return super.onGenericMotionEvent(e) }
        override fun onHoverEvent(e: MotionEvent): Boolean { bump(); handleMotion(e, "HOVER"); return super.onHoverEvent(e) }
    }

    private fun buildUi(): View {
        val scroll = ScrollView(this)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(16), dp(16), dp(16), dp(16))
        root.isFocusableInTouchMode = true
        scroll.addView(root)

        root.addView(label("J6 Clock", 24f, true))

        modeBtn = Button(this)
        modeBtn.setOnClickListener {
            mode = if (mode == "DIAG") "CLOCK" else "DIAG"
            resetClock(); awaitingSlot = null; refreshAssignLabels(); showMode()
        }
        root.addView(modeBtn)

        // ── DIAGNOSTIC ──
        diagPanel = LinearLayout(this)
        diagPanel.orientation = LinearLayout.VERTICAL

        diagPanel.addView(label("Pair the J6 first. Then press its buttons and watch the counter + log.", 13f))
        diagPanel.addView(label("Arrows that move the mouse only show up with capture ON. Tap START CAPTURE, then press the arrows (use a finger on the screen for app buttons; BACK exits capture).", 13f))
        diagPanel.addView(space(6))

        captureBtn = Button(this)
        captureBtn.setOnClickListener { toggleCapture() }
        diagPanel.addView(captureBtn)

        counterText = label("Events seen: 0", 16f, true)
        diagPanel.addView(counterText)

        captureBox = CaptureView(this)
        captureBox.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(110))
        diagPanel.addView(captureBox)

        lastEventText = label("Last event: —", 15f, true)
        lastEventText.setPadding(0, dp(6), 0, dp(6))
        diagPanel.addView(lastEventText)

        diagPanel.addView(label("Bind: tap a slot, then press that J6 button.", 13f, true))
        for (s in slots) {
            val b = Button(this)
            b.setOnClickListener {
                awaitingSlot = s; refreshAssignLabels()
                lastEventText.text = "Now press the J6 button for $s…"
            }
            assignButtons[s] = b
            diagPanel.addView(b)
        }

        val clearMap = Button(this)
        clearMap.text = "Clear all mappings"
        clearMap.setOnClickListener {
            mapping.clear(); prefs.edit().clear().apply()
            awaitingSlot = null; refreshAssignLabels(); refreshMapText()
        }
        diagPanel.addView(clearMap)
        val clearLog = Button(this)
        clearLog.text = "Clear log + counter"
        clearLog.setOnClickListener { logLines.clear(); logText.text = ""; rawCount = 0; refreshCaptureUi() }
        diagPanel.addView(clearLog)

        diagPanel.addView(space(6))
        mapText = label("", 13f); diagPanel.addView(mapText)
        diagPanel.addView(space(6))
        diagPanel.addView(label("Raw event log (newest first):", 13f, true))
        logText = label("", 11f); logText.setTypeface(Typeface.MONOSPACE)
        diagPanel.addView(logText)
        root.addView(diagPanel)

        // ── CLOCK ──
        clockPanel = LinearLayout(this)
        clockPanel.orientation = LinearLayout.VERTICAL
        clockPanel.gravity = Gravity.CENTER_HORIZONTAL
        clockPanel.addView(space(16))
        timeText = label("--:--", 72f, true); timeText.gravity = Gravity.CENTER
        clockPanel.addView(timeText)
        progressText = label("", 16f); progressText.gravity = Gravity.CENTER
        clockPanel.addView(progressText)
        clockPanel.addView(space(12))
        val capHint = label("If your arrows need capture, turn it ON in DIAGNOSTIC; it stays on here too.", 12f)
        clockPanel.addView(capHint)
        clockPanel.addView(label(
            "Hour = 2 arrows · Minute = 2 arrows (nearest 5) · CENTER = reset\n" +
            "↑↑=12 ↑→=1 →↑=2 →→=3 →↓=4 ↓→=5\n↓↓=6 ↓←=7 ←↓=8 ←←=9 ←↑=10 ↑←=11", 13f))
        root.addView(clockPanel)

        return scroll
    }

    private fun showMode() {
        val diag = mode == "DIAG"
        modeBtn.text = if (diag) "Mode: DIAGNOSTIC  (tap for CLOCK)" else "Mode: CLOCK  (tap for DIAGNOSTIC)"
        diagPanel.visibility = if (diag) View.VISIBLE else View.GONE
        clockPanel.visibility = if (diag) View.GONE else View.VISIBLE
        if (!diag) progressText.text =
            if (mappingComplete()) "Enter the hour (2 arrows)…" else "Bind all buttons in DIAGNOSTIC first."
    }

    private fun refreshCaptureUi() {
        if (::captureBtn.isInitialized)
            captureBtn.text = if (capturing) "STOP CAPTURE" else "START CAPTURE"
        if (::counterText.isInitialized)
            counterText.text = "Events seen: $rawCount   |   capture: ${if (capturing) "ON" else "OFF"}"
        if (::captureBox.isInitialized)
            captureBox.setBackgroundColor(if (capturing) Color.parseColor("#2E7D32") else Color.parseColor("#BDBDBD"))
    }

    private fun bump() { rawCount++; if (::counterText.isInitialized) counterText.text =
        "Events seen: $rawCount   |   capture: ${if (capturing) "ON" else "OFF"}" }

    private fun toggleCapture() {
        if (Build.VERSION.SDK_INT < 26) { lastEventText.text = "Pointer capture needs Android 8+."; return }
        capturing = !capturing
        if (capturing) { captureBox.requestFocus(); captureBox.requestPointerCapture() }
        else captureBox.releasePointerCapture()
        refreshCaptureUi()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && capturing && Build.VERSION.SDK_INT >= 26) {
            captureBox.requestFocus(); captureBox.requestPointerCapture()
        }
    }

    private fun refreshAssignLabels() {
        for (s in slots) {
            val b = assignButtons[s] ?: continue
            val bound = mapping[s]?.let { tokenName(it) } ?: "unset"
            val arrow = when (s) { "UP" -> "↑"; "DOWN" -> "↓"; "LEFT" -> "←"; "RIGHT" -> "→"; else -> "● CENTER" }
            b.text = if (awaitingSlot == s) "Assign $arrow — press it now…" else "Assign $arrow   [$bound]"
        }
    }

    private fun refreshMapText() {
        val sb = StringBuilder("Current mapping:\n")
        for (s in slots) sb.append("  $s = ${mapping[s]?.let { tokenName(it) } ?: "unset"}\n")
        mapText.text = sb.toString()
    }

    // ── capture at Activity level too (covers events not routed to the box) ──
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_BACK) {
            if (capturing && event.action == KeyEvent.ACTION_UP) { toggleCapture(); return true }
            return super.dispatchKeyEvent(event)
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            bump(); route(code, "KEY ${KeyEvent.keyCodeToString(code)} (code=$code) src=${srcName(event.source)}")
        }
        val interesting = mode == "DIAG" || awaitingSlot != null || slotForToken(code) != null
        return if (interesting) true else super.dispatchKeyEvent(event)
    }

    // ── TOUCH capture (the layer the old build was missing) ──
    // The J6's short-press "arrows" are digitizer TOUCHSCREEN swipes. They do NOT
    // arrive as key or generic-motion events — they come through touch dispatch,
    // and previously fell through to the ScrollView (which just scrolled). Log
    // them here with direction + source so we can finally see them.
    private var tDownX = 0f
    private var tDownY = 0f
    private var tDownSrc = 0

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tDownX = event.rawX; tDownY = event.rawY; tDownSrc = event.source
            }
            MotionEvent.ACTION_UP -> {
                bump()
                val dx = event.rawX - tDownX; val dy = event.rawY - tDownY
                val src = srcName(tDownSrc)
                if (abs(dx) < 24f && abs(dy) < 24f) {
                    logOnly("TOUCH TAP   src=$src at (${event.rawX.toInt()},${event.rawY.toInt()})")
                } else {
                    val dir = if (abs(dx) >= abs(dy)) { if (dx > 0) "RIGHT" else "LEFT" }
                              else { if (dy > 0) "DOWN" else "UP" }
                    logOnly("TOUCH SWIPE $dir  src=$src (dx=${dx.toInt()} dy=${dy.toInt()})")
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    private fun logOnly(desc: String) {
        logLines.add(0, desc)
        while (logLines.size > 40) logLines.removeAt(logLines.size - 1)
        if (mode == "DIAG") { lastEventText.text = "Last: $desc"; logText.text = logLines.joinToString("\n") }
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        bump()
        if (handleMotion(event, "MOTION")) return true
        return super.dispatchGenericMotionEvent(event)
    }

    private fun handleMotion(event: MotionEvent, tag: String): Boolean {
        val isPointer = event.source and InputDevice.SOURCE_CLASS_POINTER != 0 ||
                event.source and InputDevice.SOURCE_CLASS_TRACKBALL != 0 || tag == "CAPTURED"
        if (!isPointer) return false

        if (event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS) {
            val tok = when (event.actionButton) {
                MotionEvent.BUTTON_PRIMARY -> -3001
                MotionEvent.BUTTON_SECONDARY -> -3002
                MotionEvent.BUTTON_TERTIARY -> -3003
                MotionEvent.BUTTON_BACK -> -3004
                MotionEvent.BUTTON_FORWARD -> -3005
                else -> -3009
            }
            route(tok, "$tag BUTTON ${tokenName(tok)}")
            return true
        }

        val vs = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
        val hs = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
        if (abs(vs) > 0.01f || abs(hs) > 0.01f) {
            val dir = if (abs(vs) >= abs(hs)) { if (vs > 0) "UP" else "DOWN" } else { if (hs > 0) "RIGHT" else "LEFT" }
            routeDir(scrollTok[dir]!!, "$tag SCROLL $dir")
            return true
        }

        var dx = event.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
        var dy = event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
        if (dx == 0f && dy == 0f && tag == "CAPTURED") { dx = event.x; dy = event.y }
        if (dx == 0f && dy == 0f &&
            (event.actionMasked == MotionEvent.ACTION_HOVER_MOVE || event.actionMasked == MotionEvent.ACTION_MOVE)) {
            dx = event.x - lastX; dy = event.y - lastY
        }
        lastX = event.x; lastY = event.y
        if (abs(dx) < 1f && abs(dy) < 1f) return tag == "CAPTURED"
        val dir = if (abs(dx) >= abs(dy)) { if (dx > 0) "RIGHT" else "LEFT" } else { if (dy > 0) "DOWN" else "UP" }
        routeDir(moveTok[dir]!!, "$tag MOVE $dir (dx=${dx.toInt()} dy=${dy.toInt()})")
        return true
    }

    private fun routeDir(token: Int, desc: String) {
        val now = System.currentTimeMillis()
        if (token == lastDirTok && now - lastDirAt < 180) { lastDirAt = now; return }
        lastDirTok = token; lastDirAt = now
        route(token, desc)
    }

    private fun route(token: Int, desc: String) {
        logLines.add(0, desc)
        while (logLines.size > 40) logLines.removeAt(logLines.size - 1)
        if (mode == "DIAG") { lastEventText.text = "Last: $desc"; logText.text = logLines.joinToString("\n") }
        val slot = awaitingSlot
        if (slot != null) {
            mapping[slot] = token
            prefs.edit().putInt(slot, token).apply()
            awaitingSlot = null
            refreshAssignLabels(); refreshMapText()
            lastEventText.text = "Bound $slot = ${tokenName(token)}"
            return
        }
        if (mode == "CLOCK") slotForToken(token)?.let { onClockInput(it) }
    }

    private fun onClockInput(slot: String) {
        if (!mappingComplete()) { progressText.text = "Bind all buttons in DIAGNOSTIC first."; return }
        if (slot == "CENTER") { resetClock(); return }
        if (slot !in arrows) return
        if (hourVal == null) {
            presses.add(slot)
            if (presses.size == 2) {
                val h = hourTable[presses[0] to presses[1]]; presses.clear()
                if (h == null) progressText.text = "Not a valid hour pair — re-enter the hour."
                else { hourVal = h; timeText.text = String.format("%02d:--", h); progressText.text = "Hour = $h. Now the minute (2 arrows)…" }
            } else progressText.text = "Hour: 1st = ${presses[0]} … press the 2nd."
            return
        }
        if (minuteVal == null) {
            presses.add(slot)
            if (presses.size == 2) {
                val v = hourTable[presses[0] to presses[1]]; presses.clear()
                if (v == null) progressText.text = "Not a valid minute pair — re-enter the minute."
                else { val m = (v % 12) * 5; minuteVal = m; timeText.text = String.format("%02d:%02d", hourVal, m); progressText.text = "Done. CENTER to reset." }
            } else progressText.text = "Minute: 1st = ${presses[0]} … press the 2nd."
            return
        }
        resetClock(); onClockInput(slot)
    }

    private fun resetClock() {
        presses.clear(); hourVal = null; minuteVal = null
        if (::timeText.isInitialized) timeText.text = "--:--"
        if (::progressText.isInitialized && mode == "CLOCK")
            progressText.text = if (mappingComplete()) "Enter the hour (2 arrows)…" else "Bind all buttons in DIAGNOSTIC first."
    }

    private fun mappingComplete() = slots.all { mapping[it] != null }
    private fun slotForToken(token: Int): String? { for (s in slots) if (mapping[s] == token) return s; return null }

    private fun tokenName(t: Int) = when (t) {
        -1001 -> "MOVE_UP"; -1002 -> "MOVE_DOWN"; -1003 -> "MOVE_LEFT"; -1004 -> "MOVE_RIGHT"
        -2001 -> "SCROLL_UP"; -2002 -> "SCROLL_DOWN"; -2003 -> "SCROLL_LEFT"; -2004 -> "SCROLL_RIGHT"
        -3001 -> "BTN_PRIMARY"; -3002 -> "BTN_SECONDARY"; -3003 -> "BTN_TERTIARY"
        -3004 -> "BTN_BACK"; -3005 -> "BTN_FORWARD"; -3009 -> "BTN_OTHER"
        else -> "${KeyEvent.keyCodeToString(t)} ($t)"
    }

    private fun srcName(s: Int): String {
        val parts = ArrayList<String>()
        if (s and InputDevice.SOURCE_KEYBOARD != 0) parts.add("kbd")
        if (s and InputDevice.SOURCE_MOUSE != 0) parts.add("mouse")
        if (s and InputDevice.SOURCE_DPAD != 0) parts.add("dpad")
        if (s and InputDevice.SOURCE_GAMEPAD != 0) parts.add("gamepad")
        if (s and InputDevice.SOURCE_TOUCHSCREEN != 0) parts.add("touch")
        return if (parts.isEmpty()) "0x${Integer.toHexString(s)}" else parts.joinToString("+")
    }

    private fun loadMapping() { for (s in slots) if (prefs.contains(s)) mapping[s] = prefs.getInt(s, 0) }
}
