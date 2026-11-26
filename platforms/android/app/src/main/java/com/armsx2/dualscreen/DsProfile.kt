package com.armsx2.dualscreen

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Game HUD profiles for the second screen.
 *
 * A profile is one JSON file per game. It names static addresses per disc build, derives
 * *channels* (player position, health, the current button prompt...) from them, and binds those
 * channels to widgets and actions. [DsProfileCompiler.compile] turns it into two things:
 *
 *  - a small binary program for the core's sampler (pcsx2/DualScreen/DsSampler.h), which reads
 *    the channels from game memory once per vsync on the CPU thread, and
 *  - the tables the HUD needs to decode what the sampler publishes and to draw it.
 *
 * Everything here is plain Kotlin with no Android classes, so it runs in a JVM unit test.
 * The format is documented in platforms/android/dualscreen/README.md.
 */
class DsProfileException(message: String) : Exception(message)

enum class DsType(val key: String, val size: Int, val integer: Boolean, val signed: Boolean) {
    U8("u8", 1, true, false),
    I8("i8", 1, true, true),
    U16("u16", 2, true, false),
    I16("i16", 2, true, true),
    U32("u32", 4, true, false),
    I32("i32", 4, true, true),
    F32("f32", 4, false, true),
    VEC3F("vec3f", 12, false, true),
    BYTES("bytes", 0, false, false);

    companion object {
        fun of(key: String): DsType =
            entries.firstOrNull { it.key == key } ?: throw DsProfileException("unknown type '$key'")
    }
}

/** One field of the struct a `bytes` channel repeats. */
class DsField(val name: String, val type: DsType, val offset: Int)

class DsLayout(val count: Int, val stride: Int, val fields: List<DsField>) {
    fun field(name: String): DsField? = fields.firstOrNull { it.name == name }
}

class DsChannel(
    val name: String,
    /** Index of the channel's valid bit. */
    val index: Int,
    val type: DsType,
    /** Offset and size inside the state payload. */
    val offset: Int,
    val size: Int,
    val hasRange: Boolean,
    val rangeLo: Double,
    val rangeHi: Double,
    val event: Boolean,
    val layout: DsLayout?,
)

class DsCondition(val channel: String, val eq: Int)

/** One step of a pad macro: hold [buttons] for [frames], or wait when [buttons] is empty. */
class DsPadStep(val buttons: IntArray, val frames: Int)

sealed class DsAction(val name: String, val condition: DsCondition?) {
    class Pad(name: String, condition: DsCondition?, val steps: List<DsPadStep>) : DsAction(name, condition)
    class Write(name: String, condition: DsCondition?, val id: Int, val min: Int, val max: Int) :
        DsAction(name, condition)
}

class DsWidget(
    val id: String,
    val type: String,
    /** x, y, width, height on the unit design canvas. */
    val rect: FloatArray,
    val showWhen: DsCondition?,
    /** The widget's own JSON, for the fields only its renderer reads. */
    val props: JSONObject,
)

class DsCompiled(
    val id: String,
    val title: String,
    val crc: Long,
    val program: ByteArray,
    val channels: Map<String, DsChannel>,
    val actions: Map<String, DsAction>,
    val widgets: List<DsWidget>,
    val enums: Map<String, Map<Int, String>>,
    val designAspect: Float,
)

object DsProfileCompiler {
    const val MAX_ANCHORS = 32
    const val MAX_CHANNELS = 256
    const val MAX_ACTIONS = 64
    const val MAX_PAYLOAD = 4096
    const val MAX_CHAIN_DEPTH = 6
    const val MAX_MACRO_FRAMES = 120
    private const val NO_ANCHOR = 0xFF
    private const val NO_CONDITION = 0xFFFF
    private const val PROGRAM_MAGIC = 0x31505344 // "DSP1"

    /** Android key codes as NativeApp.setPadButton takes them. */
    val PAD_BUTTONS: Map<String, Int> = mapOf(
        "up" to 19, "down" to 20, "left" to 21, "right" to 22,
        "cross" to 96, "circle" to 97, "square" to 99, "triangle" to 100,
        "l1" to 102, "r1" to 103, "l2" to 104, "r2" to 105, "l3" to 106, "r3" to 107,
        "start" to 108, "select" to 109,
    )

    /** Channel-valued keys a widget may carry; each must name a declared channel. */
    private val WIDGET_CHANNEL_KEYS = listOf("area", "position", "heading", "camera", "value", "max", "source", "selected")
    private val WIDGET_ACTION_KEYS = listOf("on_tap", "on_long_press")

    fun crcKey(crc: Long): String = String.format("%08X", crc and 0xFFFFFFFFL)

    /** The disc CRCs a profile has a build for ("*" = any game). Empty if the text is not a profile. */
    fun buildKeys(json: String): Set<String> = try {
        val builds = JSONObject(json).optJSONObject("builds")
        val out = HashSet<String>()
        if (builds != null) {
            val it = builds.keys()
            while (it.hasNext()) out.add(it.next().uppercase())
        }
        out
    } catch (e: Exception) {
        emptySet()
    }

    private class Chain(val base: Long, val offsets: MutableList<Long>)

    private class Anchor(val name: String, val index: Int, val chain: Chain, val guard: Triple<Long, Long, Boolean>)

    /** Where a channel or a write lives: an anchor index (or NO_ANCHOR) plus an offset or address. */
    private class Place(val anchor: Int, val offset: Long)

    /**
     * [tag] is stamped by the sampler on every state this program publishes, so the HUD can tell
     * its own program's states from one a previous profile left behind.
     */
    fun compile(json: String, crc: Long, tag: Int = 0): DsCompiled {
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            throw DsProfileException("not valid JSON: ${e.message}")
        }
        if (root.optInt("schema", 0) != 1) throw DsProfileException("unsupported schema (expected 1)")

        val builds = root.optJSONObject("builds") ?: throw DsProfileException("missing 'builds'")
        var wildcard = false
        var build: JSONObject? = null
        val keys = builds.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k.uppercase() == crcKey(crc)) build = builds.optJSONObject(k)
        }
        if (build == null) {
            build = builds.optJSONObject("*")
            wildcard = build != null
        }
        if (build == null) throw DsProfileException("no build for CRC ${crcKey(crc)}")

        val symbols = HashMap<String, Long>()
        build.optJSONObject("symbols")?.let { s ->
            val it = s.keys()
            while (it.hasNext()) {
                val name = it.next()
                symbols[name] = number(s.opt(name), "symbol '$name'")
            }
        }

        // ---- anchors ----
        val anchors = LinkedHashMap<String, Anchor>()
        root.optJSONObject("anchors")?.let { a ->
            val it = a.keys()
            while (it.hasNext()) {
                val name = it.next()
                val o = a.optJSONObject(name) ?: throw DsProfileException("anchor '$name' must be an object")
                if (symbols.containsKey(name)) throw DsProfileException("'$name' is both a symbol and an anchor")
                val chain = parsePath(o.optString("path", ""), symbols, "anchor '$name'")
                if (chain.offsets.size > MAX_CHAIN_DEPTH) throw DsProfileException("anchor '$name': more than $MAX_CHAIN_DEPTH dereferences")
                var guard = Triple(0L, 0L, false)
                o.optJSONObject("guard")?.let { g ->
                    if (g.optString("type", "u32") != "u32") throw DsProfileException("anchor '$name': a guard must be u32")
                    val at = g.optString("at", "+0x0").trim()
                    val off = parseSigned(if (at.startsWith("+")) at.substring(1) else at, "anchor '$name' guard offset")
                    val equals = g.opt("equals") ?: throw DsProfileException("anchor '$name': guard needs 'equals'")
                    val value = if (equals is String && symbols.containsKey(equals)) symbols.getValue(equals)
                    else number(equals, "anchor '$name' guard value")
                    guard = Triple(off, value, true)
                }
                anchors[name] = Anchor(name, anchors.size, chain, guard)
            }
        }
        if (anchors.size > MAX_ANCHORS) throw DsProfileException("more than $MAX_ANCHORS anchors")

        fun place(at: String, what: String): Place {
            val text = at.trim()
            if (text.isEmpty()) throw DsProfileException("$what: missing 'at'")
            if (text.startsWith("[")) throw DsProfileException("$what: put pointer paths in 'anchors' and use \"anchor+offset\" here")
            var cut = -1
            for (i in 1 until text.length) {
                if (text[i] == '+' || text[i] == '-') {
                    cut = i
                    break
                }
            }
            val head = (if (cut < 0) text else text.substring(0, cut)).trim()
            val tail = if (cut < 0) 0L else parseSigned(text.substring(cut).replace(" ", "").removePrefix("+"), "$what offset")
            anchors[head]?.let { return Place(it.index, tail) }
            symbols[head]?.let { return Place(NO_ANCHOR, it + tail) }
            if (looksNumeric(head)) return Place(NO_ANCHOR, parseSigned(head, what) + tail)
            throw DsProfileException("$what: '$head' is not an anchor or a symbol of this build")
        }

        // ---- channels ----
        val channels = LinkedHashMap<String, DsChannel>()
        val channelPlaces = ArrayList<Place>()
        var payload = 0
        val ch = root.optJSONObject("channels") ?: throw DsProfileException("missing 'channels'")
        val chKeys = ch.keys()
        while (chKeys.hasNext()) {
            val name = chKeys.next()
            val o = ch.optJSONObject(name) ?: throw DsProfileException("channel '$name' must be an object")
            val type = DsType.of(o.optString("type", ""))
            var layout: DsLayout? = null
            val size: Int
            if (type == DsType.BYTES) {
                val lay = o.optJSONObject("layout")
                if (lay != null) {
                    layout = parseLayout(lay, "channel '$name'")
                    size = layout.count * layout.stride
                    if (o.has("size") && o.optInt("size") != size)
                        throw DsProfileException("channel '$name': size ${o.optInt("size")} does not match its layout ($size)")
                } else {
                    size = o.optInt("size", 0)
                }
                if (size <= 0 || size > 1024) throw DsProfileException("channel '$name': bytes size must be 1..1024")
            } else {
                size = type.size
            }
            val align = if (size >= 4) 4 else if (size == 2) 2 else 1
            payload = (payload + align - 1) / align * align
            val range = o.optJSONArray("range")
            if (range != null && range.length() != 2) throw DsProfileException("channel '$name': range needs two numbers")
            if (channels.size >= MAX_CHANNELS) throw DsProfileException("more than $MAX_CHANNELS channels")
            if (payload + size > MAX_PAYLOAD) throw DsProfileException("channels need more than $MAX_PAYLOAD bytes")
            channels[name] = DsChannel(
                name = name,
                index = channels.size,
                type = type,
                offset = payload,
                size = size,
                hasRange = range != null,
                rangeLo = range?.optDouble(0, 0.0) ?: 0.0,
                rangeHi = range?.optDouble(1, 0.0) ?: 0.0,
                event = o.optBoolean("event", false),
                layout = layout,
            )
            channelPlaces.add(place(o.optString("at", ""), "channel '$name'"))
            payload += size
        }

        fun condition(o: JSONObject?, what: String): DsCondition? {
            if (o == null) return null
            val name = o.optString("channel", "")
            val c = channels[name] ?: throw DsProfileException("$what: condition names unknown channel '$name'")
            if (!c.type.integer) throw DsProfileException("$what: a condition needs an integer channel")
            if (!o.has("eq")) throw DsProfileException("$what: a condition needs 'eq'")
            return DsCondition(name, o.optInt("eq"))
        }

        // ---- actions ----
        val actions = LinkedHashMap<String, DsAction>()
        class WriteSpec(val place: Place, val size: Int, val min: Int, val max: Int, val perSec: Int, val cond: DsCondition?)
        val writes = ArrayList<WriteSpec>()
        root.optJSONObject("actions")?.let { a ->
            val it = a.keys()
            while (it.hasNext()) {
                val name = it.next()
                val o = a.optJSONObject(name) ?: throw DsProfileException("action '$name' must be an object")
                val what = "action '$name'"
                val cond = condition(o.optJSONObject("when"), what)
                when (o.optString("kind", "")) {
                    "pad" -> {
                        val steps = ArrayList<DsPadStep>()
                        val arr = o.optJSONArray("steps") ?: throw DsProfileException("$what: missing 'steps'")
                        var total = 0
                        for (i in 0 until arr.length()) {
                            val s = arr.optJSONObject(i) ?: throw DsProfileException("$what: step ${i + 1} must be an object")
                            val press = s.optJSONArray("press")
                            if (press != null) {
                                val codes = IntArray(press.length()) { k ->
                                    val b = press.optString(k, "").lowercase()
                                    PAD_BUTTONS[b] ?: throw DsProfileException("$what: unknown button '$b'")
                                }
                                if (codes.isEmpty()) throw DsProfileException("$what: step ${i + 1} presses nothing")
                                val frames = s.optInt("frames", 2).coerceAtLeast(1)
                                steps.add(DsPadStep(codes, frames))
                                total += frames
                            } else if (s.has("wait")) {
                                val frames = s.optInt("wait", 1).coerceAtLeast(1)
                                steps.add(DsPadStep(IntArray(0), frames))
                                total += frames
                            } else {
                                throw DsProfileException("$what: step ${i + 1} needs 'press' or 'wait'")
                            }
                        }
                        if (steps.isEmpty()) throw DsProfileException("$what: no steps")
                        if (total > MAX_MACRO_FRAMES) throw DsProfileException("$what: longer than $MAX_MACRO_FRAMES frames")
                        actions[name] = DsAction.Pad(name, cond, steps)
                    }
                    "write" -> {
                        val type = DsType.of(o.optString("type", ""))
                        if (!type.integer) throw DsProfileException("$what: a write needs an integer type")
                        val arg = o.optJSONObject("arg") ?: throw DsProfileException("$what: missing 'arg' bounds")
                        if (!arg.has("min") || !arg.has("max")) throw DsProfileException("$what: 'arg' needs min and max")
                        val min = arg.optInt("min")
                        val max = arg.optInt("max")
                        if (min > max) throw DsProfileException("$what: arg min is above max")
                        if (writes.size >= MAX_ACTIONS) throw DsProfileException("more than $MAX_ACTIONS write actions")
                        val perSec = o.optInt("max_per_second", 4).coerceIn(1, 60)
                        actions[name] = DsAction.Write(name, cond, writes.size, min, max)
                        writes.add(WriteSpec(place(o.optString("at", ""), what), type.size, min, max, perSec, cond))
                    }
                    else -> throw DsProfileException("$what: kind must be 'pad' or 'write'")
                }
            }
        }

        // ---- widgets ----
        val widgets = ArrayList<DsWidget>()
        val w = root.optJSONArray("widgets") ?: JSONArray()
        for (i in 0 until w.length()) {
            val o = w.optJSONObject(i) ?: throw DsProfileException("widget ${i + 1} must be an object")
            val id = o.optString("id", "widget${i + 1}")
            val what = "widget '$id'"
            val type = o.optString("type", "")
            if (type.isEmpty()) throw DsProfileException("$what: missing 'type'")
            val r = o.optJSONArray("rect")
            if (r == null || r.length() != 4) throw DsProfileException("$what: rect needs [x, y, width, height]")
            val rect = FloatArray(4) { k -> r.optDouble(k, 0.0).toFloat() }
            if (rect[2] <= 0f || rect[3] <= 0f) throw DsProfileException("$what: rect has no size")
            for (key in WIDGET_CHANNEL_KEYS) {
                if (o.has(key) && !channels.containsKey(o.optString(key)))
                    throw DsProfileException("$what: '$key' names unknown channel '${o.optString(key)}'")
            }
            for (key in WIDGET_ACTION_KEYS) {
                if (!o.has(key)) continue
                val v = o.opt(key)
                val action = if (v is JSONObject) v.optString("action", "") else v.toString()
                if (!actions.containsKey(action)) throw DsProfileException("$what: '$key' names unknown action '$action'")
            }
            widgets.add(DsWidget(id, type, rect, condition(o.optJSONObject("show_when"), what), o))
        }

        // ---- enums ----
        val enums = HashMap<String, Map<Int, String>>()
        root.optJSONObject("enums")?.let { e ->
            val it = e.keys()
            while (it.hasNext()) {
                val name = it.next()
                val o = e.optJSONObject(name) ?: continue
                val map = HashMap<Int, String>()
                val vk = o.keys()
                while (vk.hasNext()) {
                    val key = vk.next()
                    key.toIntOrNull()?.let { n -> map[n] = o.optString(key) }
                }
                enums[name] = map
            }
        }

        // ---- program ----
        val sample = root.optJSONObject("sample")
        val divider = (sample?.optInt("every_vblanks", 1) ?: 1).coerceIn(1, 60)
        val maxHz = (sample?.optInt("max_hz", 60) ?: 60).coerceIn(1, 240)
        val channelList = channels.values.toList()
        val buf = ByteBuffer.allocate(24 + anchors.size * 40 + channelList.size * 12 + writes.size * 28)
            .order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(PROGRAM_MAGIC)
        buf.putShort(1)
        buf.putShort(anchors.size.toShort())
        buf.putShort(channelList.size.toShort())
        buf.putShort(writes.size.toShort())
        buf.putShort(divider.toShort())
        buf.putShort(maxHz.toShort())
        buf.putInt(if (wildcard) 0 else crc.toInt())
        buf.putInt(tag)
        for (a in anchors.values) {
            buf.putInt(a.chain.base.toInt())
            buf.put(a.chain.offsets.size.toByte())
            buf.put((if (a.guard.third) 1 else 0).toByte())
            buf.putShort(0)
            for (k in 0 until MAX_CHAIN_DEPTH) buf.putInt(if (k < a.chain.offsets.size) a.chain.offsets[k].toInt() else 0)
            buf.putInt(a.guard.first.toInt())
            buf.putInt(a.guard.second.toInt())
        }
        for ((i, c) in channelList.withIndex()) {
            val p = channelPlaces[i]
            buf.put(p.anchor.toByte())
            buf.put((if (c.event) 1 else 0).toByte())
            buf.putShort(c.index.toShort())
            buf.putShort(c.offset.toShort())
            buf.putShort(c.size.toShort())
            buf.putInt(p.offset.toInt())
        }
        for ((i, s) in writes.withIndex()) {
            val cc = s.cond?.let { channels.getValue(it.channel) }
            buf.putShort(i.toShort())
            buf.put(s.place.anchor.toByte())
            buf.put(s.size.toByte())
            buf.putInt(s.place.offset.toInt())
            buf.putInt(s.min)
            buf.putInt(s.max)
            buf.putShort((cc?.offset ?: NO_CONDITION).toShort())
            buf.put((cc?.size ?: 0).toByte())
            buf.put(s.perSec.toByte())
            buf.putShort((cc?.index ?: 0).toShort())
            buf.putShort(0)
            buf.putInt(s.cond?.eq ?: 0)
        }

        val aspect = root.optJSONObject("canvas")?.optDouble("design_aspect", 4.0 / 3.0) ?: (4.0 / 3.0)
        return DsCompiled(
            id = root.optString("id", "profile"),
            title = root.optString("title", root.optString("id", "Game HUD")),
            crc = crc,
            program = buf.array(),
            channels = channels,
            actions = actions,
            widgets = widgets,
            enums = enums,
            designAspect = aspect.toFloat().coerceIn(0.5f, 3f),
        )
    }

    private fun parseLayout(lay: JSONObject, what: String): DsLayout {
        val count = lay.optInt("count", 0)
        if (count <= 0) throw DsProfileException("$what: layout needs a count")
        val fields = ArrayList<DsField>()
        var offset = 0
        fun add(name: String, typeKey: String) {
            val t = DsType.of(typeKey)
            if (t == DsType.BYTES || t == DsType.VEC3F) throw DsProfileException("$what: field '$name' must be a scalar")
            fields.add(DsField(name, t, offset))
            offset += t.size
        }
        // An array keeps its order everywhere; an object keeps it on Android but not on every JVM.
        val arr = lay.optJSONArray("fields")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val f = arr.optJSONObject(i) ?: throw DsProfileException("$what: field ${i + 1} must be {name, type}")
                add(f.optString("name", ""), f.optString("type", ""))
            }
        } else {
            val obj = lay.optJSONObject("fields") ?: throw DsProfileException("$what: layout needs fields")
            val it = obj.keys()
            while (it.hasNext()) {
                val name = it.next()
                add(name, obj.optString(name))
            }
        }
        if (fields.isEmpty()) throw DsProfileException("$what: layout has no fields")
        val stride = lay.optInt("stride", offset)
        if (stride < offset) throw DsProfileException("$what: stride is smaller than its fields")
        return DsLayout(count, stride, fields)
    }

    // ---- paths and numbers ----------------------------------------------------------------

    /**
     * A pointer path in Cheat Engine notation. `[[g_game]+0x18]` reads the pointer at `g_game`,
     * adds 0x18 and reads again; the result is the address of the object. A trailing `+n` after
     * the last bracket is added without another read.
     */
    private fun parsePath(text: String, symbols: Map<String, Long>, what: String): Chain {
        val s = text.replace(" ", "")
        if (s.isEmpty()) throw DsProfileException("$what: missing 'path'")
        val pos = intArrayOf(0)

        fun offset(): Long {
            if (pos[0] >= s.length || (s[pos[0]] != '+' && s[pos[0]] != '-')) return 0
            val start = pos[0]
            pos[0]++
            while (pos[0] < s.length && s[pos[0]] != ']' && s[pos[0]] != '[') pos[0]++
            return parseSigned(s.substring(start, pos[0]).removePrefix("+"), what)
        }

        fun expr(): Chain {
            if (pos[0] < s.length && s[pos[0]] == '[') {
                pos[0]++
                val inner = expr()
                if (pos[0] >= s.length || s[pos[0]] != ']') throw DsProfileException("$what: missing ']' in '$text'")
                pos[0]++
                inner.offsets.add(offset())
                return inner
            }
            val start = pos[0]
            while (pos[0] < s.length && s[pos[0]] != ']' && s[pos[0]] != '+' && s[pos[0]] != '-') pos[0]++
            val atom = s.substring(start, pos[0])
            if (atom.isEmpty()) throw DsProfileException("$what: cannot read '$text'")
            val base = symbols[atom]
                ?: if (looksNumeric(atom)) parseSigned(atom, what)
                else throw DsProfileException("$what: '$atom' is not a symbol of this build")
            return Chain(base + offset(), ArrayList())
        }

        val chain = expr()
        if (pos[0] != s.length) throw DsProfileException("$what: unexpected text after '${s.substring(0, pos[0])}'")
        return chain
    }

    private fun looksNumeric(s: String): Boolean = s.isNotEmpty() && (s[0].isDigit() || s[0] == '-')

    private fun parseSigned(text: String, what: String): Long {
        var s = text.trim()
        var negative = false
        if (s.startsWith("-")) {
            negative = true
            s = s.substring(1)
        } else if (s.startsWith("+")) {
            s = s.substring(1)
        }
        val v = (if (s.startsWith("0x") || s.startsWith("0X")) s.substring(2).toLongOrNull(16) else s.toLongOrNull())
            ?: throw DsProfileException("$what: '$text' is not a number")
        if (v > 0xFFFFFFFFL) throw DsProfileException("$what: '$text' does not fit 32 bits")
        return if (negative) -v else v
    }

    private fun number(value: Any?, what: String): Long = when (value) {
        is Number -> value.toLong()
        is String -> parseSigned(value, what)
        else -> throw DsProfileException("$what: expected a number or a \"0x...\" string")
    }
}
