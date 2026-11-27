package com.vish.j6clock

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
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
 * J6 Clock — reads button presses from a JieLi Yiser-J6 BLE remote (paired as a
 * normal HID device) and turns a short sequence of arrow presses into a time.
 *
 * It does NOT connect over BLE itself or touch firmware: once the J6 is paired
 * to the phone in Android's Bluetooth settings, the OS delivers its button
 * presses to this app as ordinary input events while the app is in the
 * foreground. Nothing here writes to the device.
 *
 * Two modes:
 *   LEARN  — shows exactly what each physical button emits (key code or mouse
 *            move) and lets you bind UP / DOWN / LEFT / RIGHT / CENTER.
 *   CLOCK  — hour = 2 arrow presses, minute = 2 arrow presses (nearest 5),
 *            CENTER = reset.
 *
 * Clock code (arrows as clock directions, first press = nearer side):
 *   UP UP=12  UP RIGHT=1  RIGHT UP=2  RIGHT RIGHT=3  RIGHT DOWN=4  DOWN RIGHT=5
 *   DOWN DOWN=6  DOWN LEFT=7  LEFT DOWN=8  LEFT LEFT=9  LEFT UP=10  UP LEFT=11
 * For minutes the same 1..12 value maps to (value % 12) * 5  ->  :00 :05 ... :55
 */
class MainActivity : Activity() {

    private val slots = listOf("UP", "DOWN", "LEFT", "RIGHT", "CENTER")
    private val arrows = setOf("UP", "DOWN", "LEFT", "RIGHT")

    // Real Android key codes are >= 0; synthetic mouse-direction tokens are negative.
    private val mouseToken = mapOf(
        "UP" to -1001, "DOWN" to -1002, "LEFT" to -1003, "RIGHT" to -1004
    )

    private lateinit var prefs: SharedPreferences
    private val mapping = HashMap<String, Int>()   // slot -> token
    private var awaitingSlot: String? = null
    private var mode = "LEARN"

    // Clock state
    private val presses = ArrayList<String>()
    private var hourVal: Int? = null
    private var minuteVal: Int? = null

    // Views
    private lateinit var modeBtn: Button
    private lateinit var learnPanel: LinearLayout
    private lateinit var clockPanel: LinearLayout
    private lateinit var lastEventText: TextView
    private lateinit var mapText: TextView
    private lateinit var logText: TextView
    private lateinit var timeText: TextView
    private lateinit var progressText: TextView
    private val assignButtons = HashMap<String, Button>()
    private val logLines = ArrayList<String>()

    // mouse debounce
    private var lastMouseTok = 0
    private var lastMouseAt = 0L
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
        refreshMapText()
        refreshAssignLabels()
        showMode()
    }

    // ───────────────────────── UI ─────────────────────────
    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun label(text: String, size: Float, bold: Boolean = false): TextView {
        val t = TextView(this)
        t.text = text
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD)
        return t
    }

    private fun buildUi(): View {
        val scroll = ScrollView(this)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(16), dp(16), dp(16), dp(16))
        scroll.addView(root)

        root.addView(label("J6 Clock", 24f, true))

        modeBtn = Button(this)
        modeBtn.setOnClickListener {
            mode = if (mode == "LEARN") "CLOCK" else "LEARN"
            resetClock()
            awaitingSlot = null
            refreshAssignLabels()
            showMode()
        }
        root.addView(modeBtn)

        // ── LEARN panel ──
        learnPanel = LinearLayout(this)
        learnPanel.orientation = LinearLayout.VERTICAL
        learnPanel.addView(space(8))
        learnPanel.addView(label("Pair the J6 in Android Bluetooth settings first, then keep this app open.", 13f))
        learnPanel.addView(label("Tap a button below, then press that physical button on the J6 to bind it.", 13f))
        learnPanel.addView(space(8))

        lastEventText = label("Last event: —", 15f, true)
        lastEventText.setPadding(0, dp(6), 0, dp(6))
        learnPanel.addView(lastEventText)

        for (s in slots) {
            val b = Button(this)
            b.setOnClickListener {
                awaitingSlot = s
                refreshAssignLabels()
                lastEventText.text = "Press the J6 button for $s now…"
            }
            assignButtons[s] = b
            learnPanel.addView(b)
        }

        val clearBtn = Button(this)
        clearBtn.text = "Clear all mappings"
        clearBtn.setOnClickListener {
            mapping.clear(); prefs.edit().clear().apply()
            awaitingSlot = null; refreshAssignLabels(); refreshMapText()
        }
        learnPanel.addView(clearBtn)

        learnPanel.addView(space(8))
        mapText = label("", 13f)
        learnPanel.addView(mapText)

        learnPanel.addView(space(8))
        learnPanel.addView(label("Raw event log (newest first):", 13f, true))
        logText = label("", 12f)
        logText.setTypeface(Typeface.MONOSPACE)
        learnPanel.addView(logText)

        root.addView(learnPanel)

        // ── CLOCK panel ──
        clockPanel = LinearLayout(this)
        clockPanel.orientation = LinearLayout.VERTICAL
        clockPanel.gravity = Gravity.CENTER_HORIZONTAL
        clockPanel.addView(space(16))

        timeText = label("--:--", 72f, true)
        timeText.gravity = Gravity.CENTER
        clockPanel.addView(timeText)

        progressText = label("", 16f)
        progressText.gravity = Gravity.CENTER
        clockPanel.addView(progressText)

        clockPanel.addView(space(16))
        clockPanel.addView(label(
            "Hour = 2 arrows · Minute = 2 arrows (nearest 5) · CENTER = reset\n" +
            "↑↑=12  ↑→=1  →↑=2  →→=3  →↓=4  ↓→=5\n" +
            "↓↓=6  ↓←=7  ←↓=8  ←←=9  ←↑=10  ↑←=11", 13f))

        root.addView(clockPanel)
        return scroll
    }

    private fun space(h: Int): View {
        val v = View(this)
        v.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(h))
        return v
    }

    private fun showMode() {
        val learn = mode == "LEARN"
        modeBtn.text = if (learn) "Mode: LEARN  (tap for CLOCK)" else "Mode: CLOCK  (tap for LEARN)"
        learnPanel.visibility = if (learn) View.VISIBLE else View.GONE
        clockPanel.visibility = if (learn) View.GONE else View.VISIBLE
        if (!learn) {
            if (!mappingComplete()) {
                progressText.text = "Set UP/DOWN/LEFT/RIGHT/CENTER in LEARN first."
            } else {
                progressText.text = "Enter the hour (2 arrows)…"
            }
        }
    }

    private fun refreshAssignLabels() {
        for (s in slots) {
            val b = assignButtons[s] ?: continue
            val tok = mapping[s]
            val bound = if (tok == null) "unset" else tokenName(tok)
            val arrow = when (s) {
                "UP" -> "↑"; "DOWN" -> "↓"; "LEFT" -> "←"; "RIGHT" -> "→"; else -> "● CENTER"
            }
            b.text = if (awaitingSlot == s) "Assign $arrow  — press it now…"
                     else "Assign $arrow   [$bound]"
        }
    }

    private fun refreshMapText() {
        val sb = StringBuilder("Current mapping:\n")
        for (s in slots) sb.append("  $s = ${mapping[s]?.let { tokenName(it) } ?: "unset"}\n")
        mapText.text = sb.toString()
    }

    // ───────────────────────── event handling ─────────────────────────
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            handleEvent(code, "KEY ${KeyEvent.keyCodeToString(code)} (code=$code)")
        }
        // Consume keys we care about so they don't drive focus/navigation.
        val interesting = mode == "LEARN" || awaitingSlot != null || slotForToken(code) != null
        return if (interesting) true else super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (handleMotion(event)) return true
        return super.dispatchGenericMotionEvent(event)
    }

    private fun handleMotion(event: MotionEvent): Boolean {
        if (event.source and InputDevice.SOURCE_CLASS_POINTER == 0) return false
        var dx = event.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
        var dy = event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
        if (dx == 0f && dy == 0f && event.action == MotionEvent.ACTION_HOVER_MOVE) {
            dx = event.x - lastX; dy = event.y - lastY
        }
        lastX = event.x; lastY = event.y
        val adx = abs(dx); val ady = abs(dy)
        if (adx < 2f && ady < 2f) return false
        val dir = if (adx >= ady) { if (dx > 0) "RIGHT" else "LEFT" } else { if (dy > 0) "DOWN" else "UP" }
        val tok = mouseToken[dir]!!
        val now = System.currentTimeMillis()
        if (tok == lastMouseTok && now - lastMouseAt < 150) return true
        lastMouseTok = tok; lastMouseAt = now
        handleEvent(tok, "MOUSE $dir (dx=${dx.toInt()} dy=${dy.toInt()})")
        return true
    }

    private fun handleEvent(token: Int, desc: String) {
        // log
        logLines.add(0, desc)
        while (logLines.size > 20) logLines.removeAt(logLines.size - 1)
        if (mode == "LEARN") {
            lastEventText.text = "Last event: $desc"
            logText.text = logLines.joinToString("\n")
        }
        // learn-mode binding
        val slot = awaitingSlot
        if (slot != null) {
            mapping[slot] = token
            prefs.edit().putInt(slot, token).apply()
            awaitingSlot = null
            refreshAssignLabels(); refreshMapText()
            lastEventText.text = "Bound $slot = ${tokenName(token)}"
            return
        }
        // clock-mode consumption
        if (mode == "CLOCK") {
            val s = slotForToken(token) ?: return
            onClockInput(s)
        }
    }

    // ───────────────────────── clock logic ─────────────────────────
    private fun onClockInput(slot: String) {
        if (!mappingComplete()) { progressText.text = "Set all buttons in LEARN first."; return }
        if (slot == "CENTER") { resetClock(); return }
        if (slot !in arrows) return

        if (hourVal == null) {
            presses.add(slot)
            if (presses.size == 2) {
                val h = hourTable[presses[0] to presses[1]]
                if (h == null) {
                    presses.clear()
                    progressText.text = "Not a valid hour pair — re-enter the hour."
                } else {
                    hourVal = h; presses.clear()
                    timeText.text = String.format("%02d:--", h)
                    progressText.text = "Hour = $h. Now the minute (2 arrows)…"
                }
            } else {
                progressText.text = "Hour: 1st arrow = ${presses[0]} … press the 2nd."
            }
            return
        }

        if (minuteVal == null) {
            presses.add(slot)
            if (presses.size == 2) {
                val v = hourTable[presses[0] to presses[1]]
                if (v == null) {
                    presses.clear()
                    progressText.text = "Not a valid minute pair — re-enter the minute."
                } else {
                    val m = (v % 12) * 5
                    minuteVal = m; presses.clear()
                    timeText.text = String.format("%02d:%02d", hourVal, m)
                    progressText.text = "Done. CENTER to reset, or press an arrow to start over."
                }
            } else {
                progressText.text = "Minute: 1st arrow = ${presses[0]} … press the 2nd."
            }
            return
        }

        // both set already → a fresh arrow starts a new reading
        resetClock()
        onClockInput(slot)
    }

    private fun resetClock() {
        presses.clear(); hourVal = null; minuteVal = null
        if (::timeText.isInitialized) timeText.text = "--:--"
        if (::progressText.isInitialized && mode == "CLOCK") {
            progressText.text = if (mappingComplete()) "Enter the hour (2 arrows)…"
                                else "Set all buttons in LEARN first."
        }
    }

    // ───────────────────────── helpers ─────────────────────────
    private fun mappingComplete(): Boolean = slots.all { mapping[it] != null }

    private fun slotForToken(token: Int): String? {
        for (s in slots) if (mapping[s] == token) return s
        return null
    }

    private fun tokenName(token: Int): String = when (token) {
        -1001 -> "MOUSE_UP"; -1002 -> "MOUSE_DOWN"; -1003 -> "MOUSE_LEFT"; -1004 -> "MOUSE_RIGHT"
        else -> "${KeyEvent.keyCodeToString(token)} ($token)"
    }

    private fun loadMapping() {
        for (s in slots) if (prefs.contains(s)) mapping[s] = prefs.getInt(s, 0)
    }
}
