package com.armsx2.dualscreen

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.runtime.mutableStateOf
import com.armsx2.EmuState
import com.armsx2.runtime.MainActivityRuntime
import kr.co.iefriends.pcsx2.NativeApp
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The game-aware half of the second screen: when the running game has a HUD profile, the
 * second-screen panel shows that profile's widgets (minimap, bars, prompts, inventory) fed by
 * live game memory, instead of its tile grid. A corner button switches between the two.
 *
 * How it fits together
 *  - [DsProfileCompiler] turns the profile JSON into a program for the core's sampler
 *    (pcsx2/DualScreen), which copies the named values out of game memory once per vsync.
 *  - This object installs that program when the game starts, pumps the newest state into
 *    [GameHudView] about 30 times a second, and carries taps back as pad presses or, when the
 *    user has allowed them, as guarded memory writes.
 *
 * Everything here runs on the main thread. The panel that hosts it is SecondScreen's, so the
 * display picking, foreground handling and theming there apply to the HUD unchanged.
 *
 * Profiles live in <data folder>/dualscreen/ as *.json, with any map images beside them.
 */
object GameHud : GameHudView.Host {

    private const val PREF_ENABLED = "dualscreen.hud.enabled"
    private const val PREF_WRITES = "dualscreen.hud.allowWrites"
    private const val PREF_SHOW = "dualscreen.hud.show"
    private const val PUMP_MS = 33L
    private const val FOLDER = "dualscreen"

    /** Show a game's HUD profile on the second screen when it has one. */
    val enabled = mutableStateOf(true)

    /** Let profile actions write game memory. Off unless the user turns it on. */
    val allowWrites = mutableStateOf(false)

    /** One line for the settings screen: the active profile, or why there is none. */
    val status = mutableStateOf("")

    private val handler = Handler(Looper.getMainLooper())
    private var view: GameHudView? = null
    private var tiles: View? = null
    private var toggle: TextView? = null
    private var showHud = true
    private var panelStarted = false

    private var current: DsCompiled? = null
    private var currentKey = ""
    /** The game has a profile but it does not compile; the HUD shows why. */
    private var broken = false
    private var folderStamp = 0L
    private val slots = arrayOfNulls<ByteBuffer>(3)
    private var events: ByteBuffer? = null
    private var nonce = 1
    /** Stamped on every state the installed program publishes; states with another tag are stale. */
    private var tag = 0

    private var macroToken = 0
    private var macroRunning = false
    private val macroHeld = HashSet<Int>()
    private val touchHeld = HashSet<Int>()

    fun load() {
        runCatching {
            val p = MainActivityRuntime.prefs
            enabled.value = p.getBoolean(PREF_ENABLED, true)
            allowWrites.value = p.getBoolean(PREF_WRITES, false)
            showHud = p.getBoolean(PREF_SHOW, true)
        }
        runCatching { NativeApp.dsSetWritesEnabled(allowWrites.value) }
    }

    fun setEnabled(value: Boolean) {
        enabled.value = value
        runCatching { MainActivityRuntime.prefs.edit().putBoolean(PREF_ENABLED, value).apply() }
        currentKey = "?" // force the next tick to look again
    }

    fun setAllowWrites(value: Boolean) {
        allowWrites.value = value
        runCatching { MainActivityRuntime.prefs.edit().putBoolean(PREF_WRITES, value).apply() }
        runCatching { NativeApp.dsSetWritesEnabled(value) }
    }

    /** Where profiles are read from. Created on first use so it can be found with a file manager. */
    fun profilesDir(context: Context): File {
        val dir = File(MainActivityRuntime.assetCopyRoot(context), FOLDER)
        runCatching { dir.mkdirs() }
        return dir
    }

    /**
     * Copy a picked profile into the profiles folder. Returns a line to show the user. The file
     * is only checked for being a profile at all; it is compiled when its game runs.
     */
    fun importProfile(context: Context, uri: Uri): String {
        return try {
            val text = context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
                ?: return "Could not read that file."
            if (text.length > 512 * 1024) return "That file is too large to be a HUD profile."
            val keys = DsProfileCompiler.buildKeys(text)
            if (keys.isEmpty()) return "That file is not a HUD profile (no \"builds\")."
            val id = runCatching { JSONObject(text).optString("id", "") }.getOrDefault("")
            val name = id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(48).ifEmpty { "profile-" + keys.first() }
            File(profilesDir(context), "$name.json").writeText(text)
            currentKey = "?"
            "Imported $name for ${keys.joinToString(", ")}."
        } catch (e: Exception) {
            "Import failed: ${e.message}"
        }
    }

    // ---- panel integration (called by SecondScreen.Panel) ------------------------------------

    /** Put the HUD and its switch over the panel's own content and return the view to show. */
    fun wrap(context: Context, panelContent: View): View {
        val dp = context.resources.displayMetrics.density
        val hud = GameHudView(context).apply {
            host = this@GameHud
            visibility = View.GONE
        }
        val button = TextView(context).apply {
            textSize = 13f
            setTextColor(0xFFE6EAF0.toInt())
            gravity = Gravity.CENTER
            val pad = (dp * 10).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
            background = GradientDrawable().apply {
                cornerRadius = dp * 14
                setColor(0xCC10151D.toInt())
                setStroke((dp * 1).toInt().coerceAtLeast(1), 0xFF2A3445.toInt())
            }
            visibility = View.GONE
            setOnClickListener {
                showHud = !showHud
                runCatching { MainActivityRuntime.prefs.edit().putBoolean(PREF_SHOW, showHud).apply() }
                applyVisibility()
            }
        }
        view = hud
        tiles = panelContent
        toggle = button
        current?.let { hud.setProfile(it, profilesDirOrNull(context)) }
        applyVisibility()
        return FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            addView(panelContent, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(hud, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(
                button,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    gravity = Gravity.TOP or Gravity.END
                    val m = (dp * 8).toInt()
                    setMargins(m, m, m, m)
                },
            )
        }
    }

    fun onPanelStart() {
        panelStarted = true
        handler.removeCallbacks(pump)
        handler.post(pump)
    }

    fun onPanelStop() {
        panelStarted = false
        handler.removeCallbacks(pump)
        cancelMacro()
        releaseTouchHeld()
        view?.releaseTouch()
        view = null
        tiles = null
        toggle = null
        // Nothing is watching, so stop sampling until a panel comes back.
        unload()
        currentKey = ""
    }

    /** The panel's own half-second tick: notice the game starting, stopping or changing. */
    fun onPanelTick(context: Context) {
        if (!panelStarted) return
        val inGame = MainActivityRuntime.eState.value == EmuState.RUNNING ||
            MainActivityRuntime.eState.value == EmuState.PAUSED
        var key = ""
        if (enabled.value && inGame) {
            val crc = runCatching { NativeApp.getGameCRC() }.getOrNull().orEmpty().uppercase()
            if (crc.isNotEmpty() && crc != "00000000") key = crc
        }
        val stamp = if (key.isEmpty()) 0L else folderStamp(context)
        if (key == currentKey && stamp == folderStamp) return
        currentKey = key
        folderStamp = stamp
        reload(context, key)
    }

    // ---- profile lifecycle ---------------------------------------------------------------------

    private fun profilesDirOrNull(context: Context): File? = runCatching { profilesDir(context) }.getOrNull()

    /** Changes whenever a profile file is added, removed or edited, so edits show without a restart. */
    private fun folderStamp(context: Context): Long {
        val dir = profilesDirOrNull(context) ?: return 0L
        var stamp = dir.lastModified()
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".json", ignoreCase = true)) stamp = stamp * 31 + f.lastModified() + f.length()
        }
        return stamp
    }

    private fun unload() {
        if (current != null) runCatching { NativeApp.dsUninstall() }
        current = null
        broken = false
        view?.setProfile(null, null)
        applyVisibility()
    }

    private fun reload(context: Context, key: String) {
        cancelMacro()
        unload()
        if (key.isEmpty()) {
            status.value = ""
            return
        }
        val dir = profilesDirOrNull(context)
        val crc = key.toLongOrNull(16) ?: 0L
        var found: File? = null
        var text = ""
        var wildcard: Pair<File, String>? = null
        dir?.listFiles()?.sortedBy { it.name }?.forEach { f ->
            if (found != null || !f.isFile || !f.name.endsWith(".json", ignoreCase = true) || f.length() > 512 * 1024) return@forEach
            val body = runCatching { f.readText() }.getOrNull() ?: return@forEach
            val keys = DsProfileCompiler.buildKeys(body)
            if (key in keys) {
                found = f
                text = body
            } else if ("*" in keys && wildcard == null) {
                wildcard = Pair(f, body)
            }
        }
        if (found == null) wildcard?.let {
            found = it.first
            text = it.second
        }
        val file = found
        if (file == null) {
            status.value = "No HUD profile for $key"
            return
        }
        try {
            tag = (System.nanoTime().toInt() xor (tag * 31 + 1)) or 1
            val compiled = DsProfileCompiler.compile(text, crc, tag)
            val error = NativeApp.dsInstallProgram(compiled.program)
            if (error != null) throw DsProfileException(error)
            NativeApp.dsSetWritesEnabled(allowWrites.value)
            current = compiled
            status.value = "${compiled.title} (${file.name})"
            view?.setProfile(compiled, dir)
            view?.setMessage("Waiting for the game...")
        } catch (e: Exception) {
            current = null
            broken = true
            status.value = "${file.name}: ${e.message}"
            // A broken profile is the one case worth interrupting the tiles for: say what is wrong.
            view?.setProfile(null, null)
            view?.setMessage("HUD profile ${file.name}\n${e.message}")
        } catch (e: UnsatisfiedLinkError) {
            current = null
            status.value = "This build has no HUD support in its core."
        }
        applyVisibility()
    }

    private fun applyVisibility() {
        val has = current != null
        val hud = (has || broken) && showHud
        view?.visibility = if (hud) View.VISIBLE else View.GONE
        tiles?.visibility = if (hud) View.INVISIBLE else View.VISIBLE
        toggle?.visibility = if (has || broken) View.VISIBLE else View.GONE
        toggle?.text = if (hud) "☰" else "HUD"
    }

    // ---- state pump ----------------------------------------------------------------------------

    private val pump = object : Runnable {
        override fun run() {
            if (!panelStarted) return
            runCatching { pumpOnce() }
            handler.postDelayed(this, PUMP_MS)
        }
    }

    private fun pumpOnce() {
        val v = view ?: return
        if (current == null || v.visibility != View.VISIBLE) return
        val index = NativeApp.dsLatest()
        if (index in 0..2) {
            val slot = slots[index] ?: NativeApp.dsSlot(index)?.order(ByteOrder.LITTLE_ENDIAN)?.also { slots[index] = it }
            // A state left over from the previous profile would be decoded with the wrong tables.
            if (slot != null && slot.getInt(4) == tag) v.setSlot(slot)
        }
        val buf = events ?: ByteBuffer.allocateDirect(64 * 16).order(ByteOrder.LITTLE_ENDIAN).also { events = it }
        val n = NativeApp.dsPollEvents(buf)
        for (i in 0 until n) {
            val kind = buf.getShort(i * 16 + 2).toInt() and 0xFFFF
            if (kind == EVENT_EPOCH) cancelMacro()
            if (kind == EVENT_COMMAND_RESULT) {
                val result = buf.getInt(i * 16 + 12)
                if (result != 0) v.flash(writeResultText(result))
            }
        }
    }

    private fun writeResultText(code: Int): String = when (code) {
        1 -> "Memory writes are off (or hardcore mode is on)"
        3 -> "The game state changed; try again"
        4 -> "Not available right now"
        5, 6 -> "The game is not ready for that"
        9 -> "Too fast"
        else -> "Write refused ($code)"
    }

    // ---- actions (GameHudView.Host) ------------------------------------------------------------

    override fun fire(action: String, arg: Int) {
        val p = current ?: return
        val v = view ?: return
        val a = p.actions[action] ?: return
        if (!v.state.holds(a.condition, p.channels)) {
            v.flash("Not available right now")
            return
        }
        when (a) {
            is DsAction.Pad -> runMacro(a.steps)
            is DsAction.Write -> {
                if (!allowWrites.value) {
                    v.flash("Memory writes are off in settings")
                    return
                }
                if (arg < a.min || arg > a.max) return
                val ok = runCatching { NativeApp.dsPushWrite(a.id, arg, nonce++, v.state.epoch.toInt()) }.getOrDefault(false)
                if (!ok) v.flash("Busy; try again")
            }
        }
    }

    override fun padButton(code: Int, down: Boolean) {
        runCatching { NativeApp.setPadButton(code, 0, down) }
        if (down) touchHeld.add(code) else touchHeld.remove(code)
    }

    private fun releaseTouchHeld() {
        for (code in touchHeld) runCatching { NativeApp.setPadButton(code, 0, false) }
        touchHeld.clear()
    }

    /**
     * Pad macros go through the same call the on-screen buttons use, so the game sees them as
     * ordinary presses. One runs at a time; a second request while one runs is dropped.
     */
    private fun runMacro(steps: List<DsPadStep>) {
        if (macroRunning) return
        macroRunning = true
        val fps = runCatching { NativeApp.getNominalFrameRate() }.getOrDefault(60f).let { if (it > 1f) it else 60f }
        step(steps, 0, ++macroToken, 1000f / fps)
    }

    private fun step(steps: List<DsPadStep>, i: Int, token: Int, frameMs: Float) {
        if (token != macroToken) return
        releaseMacroHeld()
        if (i >= steps.size) {
            macroRunning = false
            return
        }
        val s = steps[i]
        for (code in s.buttons) {
            runCatching { NativeApp.setPadButton(code, 0, true) }
            macroHeld.add(code)
        }
        handler.postDelayed({ step(steps, i + 1, token, frameMs) }, (s.frames * frameMs).toLong().coerceAtLeast(16L))
    }

    private fun releaseMacroHeld() {
        for (code in macroHeld) runCatching { NativeApp.setPadButton(code, 0, false) }
        macroHeld.clear()
    }

    private fun cancelMacro() {
        macroToken++
        macroRunning = false
        releaseMacroHeld()
    }

    private const val EVENT_EPOCH = 1
    private const val EVENT_COMMAND_RESULT = 2
}
