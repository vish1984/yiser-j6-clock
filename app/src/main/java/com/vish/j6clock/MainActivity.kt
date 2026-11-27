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
 * J6 Clock — reads a JieLi Yiser-J6 BLE remote (paired as a normal HID device)
 * and turns arrow presses into a time. No firmware interaction: once paired, the
 * OS delivers the remote's input to this app while it is in the foreground.
 *
 * DIAGNOSTIC mode captures EVERY input channel and logs it verbatim, because a
 * "hid_mouse" remote may send its arrows as key codes, mouse movement, scroll,
 * or mouse-button clicks. It can also grab raw mouse input via pointer capture
 * (the reliable way to read an air-mouse). Bind UP/DOWN/LEFT/RIGHT/CENTER to
 * whatever each button actually emits.
 *
 * CLOCK mode: hour = 2 arrows, minute = 2 arrows (nearest 5), CENTER = reset.
 *   UP UP=12 UP RIGHT=1 RIGHT UP=2 RIGHT RIGHT=3 RIGHT DOWN=4 DOWN RIGHT=5
 *   DOWN DOWN=6 DOWN LEFT=7 LEFT DOWN=8 LEFT LEFT=9 LEFT UP=10 UP LEFT=11
 *   minute = (value % 12) * 5
 */
class MainActivity : Activity() {

    private val slots = listOf("UP", "DOWN", "LEFT", "RIGHT", "CENTER")
    private val arrows = setOf("UP", "DOWN", "LEFT", "RIGHT")

    // Token space: real key codes are >= 0. Synthetic tokens are negative:
    //   -10xx mouse/captured MOVE direction   -20xx SCROLL direction   -30xx mouse BUTTON
    private val moveTok = mapOf("UP" to -1001, "DOWN" to -1002, "LEFT" to -1003, "RIGHT" to -1004)
    private val scrollTok = mapOf("UP" to -2001, "DOWN" to -2002, "LEFT" to -2003, "RIGHT" to -2004)

    private lateinit var prefs: SharedPreferences
    private val mapping = HashMap<String, Int>()
    private var awaitingSlot: String? = null
    private var mode = "DIAG"
    private var capturing = false

    // Clock state
    private val presses = ArrayList<String>()
    private var hourVal: Int? = null
    private var minuteVal: Int? = null

    // Views
    private lateinit var modeBtn: Button
    private lateinit var captureBtn: Button
    private lateinit var statusText: TextView
    private lateinit var diagPanel: LinearLayout
    private lateinit var clockPanel: LinearLayout
    private lateinit var lastEventText: TextView
    private lateinit var mapText: TextView
    private lateinit var logText: TextView
    private lateinit var timeText: TextView
    private lateinit var progressText: TextView
    private lateinit var captureView: CaptureView
    private val assignButtons = HashMap<String, Button>()
    private val logLines = ArrayList<String>()

    // debounce for directional motion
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

    // ───────────────────────── lifecycle ─────────────────────────
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("j6map", Context.MODE_PRIVATE)
        loadMapping()
        setContentView(buildUi())
        refreshMapText(); refreshAssignLabels(); showMode()
    }

    // ───────────────────────── UI ─────────────────────────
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

    inner class CaptureView(ctx: Context) : View(ctx) {
        init { isFocusable = true; isFocusableInTouchMode = true }
        override fun onCapturedPointerEvent(event: MotionEvent): Boolean {
            handleMotion(event, "CAPTURED"); return true
        }
    }

    private fun buildUi(): View {
        val scroll = ScrollView(this)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(16), dp(16), dp(16), dp(16))
        root.isFocusableInTouchMode = true
        scroll.addView(root)

        root.addView(label("J6 Clock", 24f, true))

        statusText = label("", 13f)
        root.addView(statusText)

        modeBtn = Button(this)
        modeBtn.setOnClickListener {
            mode = if (mode == "DIAG") "CLOCK" else "DIAG"
            resetClock(); awaitingSlot = null; refreshAssignLabels(); showMode()
        }
        root.addView(modeBtn)

        captureBtn = Button(this)
        captureBtn.setOnClickListener { toggleCapture() }
        root.addView(captureBtn)

        captureView = CaptureView(this)
        captureView.layoutParams = LinearLayout.LayoutParams(dp(1), dp(1))
        root.addView(captureView)

        // ── DIAGNOSTIC panel ──
        diagPanel = LinearLayout(this)
        diagPanel.orientation = LinearLayout.VERTICAL
        diagPanel.addView(space(6))
        diagPanel.addView(label("1) Pair the J6 in Android Bluetooth settings. 2) Press its buttons and watch the log below — it shows EVERY event (key, mouse move, scroll, click).", 13f))
        diagPanel.addView(label("If the arrows only move the mouse cursor, tap \"Pointer capture: OFF\" first, then press them.", 13f))
        diagPanel.addView(space(6))
        diagPanel.addView(label("To bind: tap a slot, then press that J6 button.", 13f, true))

        lastEventText = label("Last event: —", 15f, true)
        lastEventText.setPadding(0, dp(6), 0, dp(6))
        diagPanel.addView(lastEventText)

        for (s in slots) {
            val b = Button(this)
            b.setOnClickListener {
                awaitingSlot = s
                refreshAssignLabels()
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
        clearLog.text = "Clear log"
        clearLog.setOnClickListener { logLines.clear(); logText.text = "" }
        diagPanel.addView(clearLog)

        diagPanel.addView(space(6))
        mapText = label("", 13f)
        diagPanel.addView(mapText)

        diagPanel.addView(space(6))
        diagPanel.addView(label("Raw event log (newest first):", 13f, true))
        logText = label("", 11f)
        logText.setTypeface(Typeface.MONOSPACE)
        diagPanel.addView(logText)

        root.addView(diagPanel)

        // ── CLOCK panel ──
        clockPanel = LinearLayout(this)
        clockPanel.orientation = LinearLayout.VERTICAL
        clockPanel.gravity = Gravity.CENTER_HORIZONTAL
        clockPanel.addView(space(16))
        timeText = label("--:--", 72f, true); timeText.gravity = Gravity.CENTER
        clockPanel.addView(timeText)
        progressText = label("", 16f); progressText.gravity = Gravity.CENTER
        clockPanel.addView(progressText)
        clockPanel.addView(space(16))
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
        refreshCaptureBtn()
        if (!diag) progressText.text =
            if (mappingComplete()) "Enter the hour (2 arrows)…" else "Bind all buttons in DIAGNOSTIC first."
    }

    private fun refreshCaptureBtn() {
        captureBtn.text = "Pointer capture: " + if (capturing) "ON  (tap to stop)" else "OFF  (tap to start)"
        statusText.text = if (capturing)
            "Capturing raw mouse input. Cursor is hidden; press J6 buttons. Touch the screen to use the UI."
            else "Tip: if arrows move the mouse cursor, turn pointer capture ON."
    }

    private fun toggleCapture() {
        if (Build.VERSION.SDK_INT < 26) {
            statusText.text = "Pointer capture needs Android 8+. Watch the log without it."
            return
        }
        capturing = !capturing
        if (capturing) {
            captureView.requestFocus()
            captureView.requestPointerCapture()
        } else {
            captureView.releasePointerCapture()
        }
        refreshCaptureBtn()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && capturing && Build.VERSION.SDK_INT >= 26) {
            captureView.requestFocus(); captureView.requestPointerCapture()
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

    // ───────────────────────── event capture ─────────────────────────
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_BACK) {   // keep BACK usable; also release capture
            if (capturing && event.action == KeyEvent.ACTION_UP) { toggleCapture(); return true }
            return super.dispatchKeyEvent(event)
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            route(code, "KEY ${KeyEvent.keyCodeToString(code)} (code=$code) src=${srcName(event.source)}")
        }
        val interesting = mode == "DIAG" || awaitingSlot != null || slotForToken(code) != null
        return if (interesting) true else super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (handleMotion(event, "MOTION")) return true
        return super.dispatchGenericMotionEvent(event)
    }

    private fun handleMotion(event: MotionEvent, tag: String): Boolean {
        val isPointer = event.source and InputDevice.SOURCE_CLASS_POINTER != 0 ||
                event.source and InputDevice.SOURCE_CLASS_TRACKBALL != 0 || tag == "CAPTURED"
        if (!isPointer) return false

        // mouse button press?
        if (event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS) {
            val tok = when (event.actionButton) {
                MotionEvent.BUTTON_PRIMARY -> -3001
                MotionEvent.BUTTON_SECONDARY -> -3002
                MotionEvent.BUTTON_TERTIARY -> -3003
                MotionEvent.BUTTON_BACK -> -3004
                MotionEvent.BUTTON_FORWARD -> -3005
                else -> -3009
            }
            route(tok, "$tag BUTTON ${tokenName(tok)} src=${srcName(event.source)}")
            return true
        }

        // scroll wheel?
        val vs = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
        val hs = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
        if (abs(vs) > 0.01f || abs(hs) > 0.01f) {
            val dir = if (abs(vs) >= abs(hs)) { if (vs > 0) "UP" else "DOWN" } else { if (hs > 0) "RIGHT" else "LEFT" }
            routeDir(scrollTok[dir]!!, "$tag SCROLL $dir (v=$vs h=$hs)")
            return true
        }

        // movement (relative axes, or captured x/y, or hover delta)
        var dx = event.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
        var dy = event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
        if (dx == 0f && dy == 0f && tag == "CAPTURED") { dx = event.x; dy = event.y }
        if (dx == 0f && dy == 0f && event.actionMasked == MotionEvent.ACTION_HOVER_MOVE) {
            dx = event.x - lastX; dy = event.y - lastY
        }
        lastX = event.x; lastY = event.y
        if (abs(dx) < 1f && abs(dy) < 1f) return tag == "CAPTURED"
        val dir = if (abs(dx) >= abs(dy)) { if (dx > 0) "RIGHT" else "LEFT" } else { if (dy > 0) "DOWN" else "UP" }
        routeDir(moveTok[dir]!!, "$tag MOVE $dir (dx=${dx.toInt()} dy=${dy.toInt()})")
        return true
    }

    /** Directional events fire continuously; debounce so one physical press = one token. */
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

    // ───────────────────────── clock logic ─────────────────────────
    private fun onClockInput(slot: String) {
        if (!mappingComplete()) { progressText.text = "Bind all buttons in DIAGNOSTIC first."; return }
        if (slot == "CENTER") { resetClock(); return }
        if (slot !in arrows) return
        if (hourVal == null) {
            presses.add(slot)
            if (presses.size == 2) {
                val h = hourTable[presses[0] to presses[1]]
                presses.clear()
                if (h == null) progressText.text = "Not a valid hour pair — re-enter the hour."
                else { hourVal = h; timeText.text = String.format("%02d:--", h); progressText.text = "Hour = $h. Now the minute (2 arrows)…" }
            } else progressText.text = "Hour: 1st = ${presses[0]} … press the 2nd."
            return
        }
        if (minuteVal == null) {
            presses.add(slot)
            if (presses.size == 2) {
                val v = hourTable[presses[0] to presses[1]]
                presses.clear()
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

    // ───────────────────────── helpers ─────────────────────────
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
