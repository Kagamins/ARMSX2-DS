package com.armsx2.dualscreen

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A decoded view of one state slot of the telemetry block (dsb::StateBlock in
 * pcsx2/DualScreen/DsbLayout.h): u32 frame, u32 program tag, u64 epoch, four u64 valid words, then the
 * 4096-byte payload the profile's channels index into.
 *
 * The HUD owns the slot it is handed until it asks for the next one, so reads here never race
 * the sampler.
 */
class DsState {
    private var source: ByteBuffer? = null
    private var buf: ByteBuffer? = null

    fun attach(slot: ByteBuffer?) {
        if (slot === source && (slot == null) == (buf == null)) return
        source = slot
        buf = slot?.duplicate()?.order(ByteOrder.LITTLE_ENDIAN)
    }

    val attached: Boolean get() = buf != null
    val frame: Long get() = buf?.let { it.getInt(0).toLong() and 0xFFFFFFFFL } ?: 0L

    /** The tag of the program that published this state. */
    val tag: Int get() = buf?.getInt(4) ?: 0
    val epoch: Long get() = buf?.getLong(8) ?: 0L

    fun valid(c: DsChannel): Boolean {
        val b = buf ?: return false
        return (b.getLong(VALID + (c.index / 64) * 8) ushr (c.index % 64)) and 1L != 0L
    }

    /** The channel as a number, or NaN when it is invalid, not a scalar, or outside its range. */
    fun num(c: DsChannel?): Double {
        if (c == null) return Double.NaN
        val b = buf ?: return Double.NaN
        if (!valid(c)) return Double.NaN
        val v = scalar(b, PAYLOAD + c.offset, c.type)
        if (v.isNaN() || v.isInfinite()) return Double.NaN
        if (c.hasRange && (v < c.rangeLo || v > c.rangeHi)) return Double.NaN
        return v
    }

    /** Integer value of a channel, or null when [num] would be NaN. */
    fun int(c: DsChannel?): Int? {
        val v = num(c)
        return if (v.isNaN()) null else v.toLong().toInt()
    }

    fun vec3(c: DsChannel?, out: FloatArray): Boolean {
        if (c == null || c.type != DsType.VEC3F) return false
        val b = buf ?: return false
        if (!valid(c)) return false
        for (i in 0 until 3) {
            val f = b.getFloat(PAYLOAD + c.offset + i * 4)
            if (f.isNaN() || f.isInfinite()) return false
            if (c.hasRange && (f < c.rangeLo || f > c.rangeHi)) return false
            out[i] = f
        }
        return true
    }

    /** One field of one element of a `bytes` channel with a layout, or NaN. */
    fun field(c: DsChannel?, element: Int, field: DsField?): Double {
        if (c == null || field == null) return Double.NaN
        val layout = c.layout ?: return Double.NaN
        val b = buf ?: return Double.NaN
        if (element < 0 || element >= layout.count || !valid(c)) return Double.NaN
        return scalar(b, PAYLOAD + c.offset + element * layout.stride + field.offset, field.type)
    }

    fun holds(condition: DsCondition?, channels: Map<String, DsChannel>): Boolean {
        if (condition == null) return true
        return int(channels[condition.channel]) == condition.eq
    }

    private fun scalar(b: ByteBuffer, at: Int, type: DsType): Double = when (type) {
        DsType.U8 -> (b.get(at).toInt() and 0xFF).toDouble()
        DsType.I8 -> b.get(at).toDouble()
        DsType.U16 -> (b.getShort(at).toInt() and 0xFFFF).toDouble()
        DsType.I16 -> b.getShort(at).toDouble()
        DsType.U32 -> (b.getInt(at).toLong() and 0xFFFFFFFFL).toDouble()
        DsType.I32 -> b.getInt(at).toDouble()
        DsType.F32 -> b.getFloat(at).toDouble()
        else -> Double.NaN
    }

    companion object {
        const val VALID = 16
        const val PAYLOAD = 48
        const val SLOT_BYTES = 4160
    }
}
