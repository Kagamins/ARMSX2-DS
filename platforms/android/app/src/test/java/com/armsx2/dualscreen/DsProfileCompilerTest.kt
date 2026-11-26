package com.armsx2.dualscreen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DsProfileCompilerTest {

    private fun example(): String =
        javaClass.classLoader!!.getResourceAsStream("dualscreen/example-profile.json")!!.use { it.readBytes().toString(Charsets.UTF_8) }

    private fun expectFailure(json: String, crc: Long, needle: String) {
        try {
            DsProfileCompiler.compile(json, crc)
            fail("expected a DsProfileException containing '$needle'")
        } catch (e: DsProfileException) {
            assertTrue("got: ${e.message}", e.message!!.contains(needle))
        }
    }

    @Test
    fun compilesTheExampleProfile() {
        val json = example()
        assertEquals(setOf("A1B2C3D4", "5E6F7A8B"), DsProfileCompiler.buildKeys(json))
        val c = DsProfileCompiler.compile(json, 0xA1B2C3D4L)
        assertEquals(12, c.channels.size)
        assertEquals(5, c.widgets.size)
        assertEquals(3, c.actions.size)
        // header + 2 anchors + 12 watches + 1 write action
        assertEquals(24 + 2 * 40 + 12 * 12 + 28, c.program.size)

        val header = ByteBuffer.wrap(c.program).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x31505344, header.getInt(0))
        assertEquals(2, header.getShort(6).toInt())
        assertEquals(12, header.getShort(8).toInt())
        assertEquals(1, header.getShort(10).toInt())
        assertEquals(0xA1B2C3D4.toInt(), header.getInt(16))
        // The player anchor, [[g_game]+0x18] with a guard on vt_Player. A JSON object has no
        // promised key order, so find it by its first offset instead of assuming it comes first.
        val player = (0 until 2).map { 24 + it * 40 }.first { header.getInt(it + 8) == 0x18 }
        assertEquals(0x004A7F20, header.getInt(player))
        assertEquals(2, header.get(player + 4).toInt())
        assertEquals(1, header.get(player + 5).toInt())
        assertEquals(0x0045A2C0, header.getInt(player + 36))

        val write = c.actions.getValue("set_quick") as DsAction.Write
        assertEquals(0, write.min)
        assertEquals(23, write.max)
        val pad = c.actions.getValue("open_map") as DsAction.Pad
        assertEquals(3, pad.steps.size)
        assertEquals(109, pad.steps[0].buttons[0])
        assertTrue(pad.steps[1].buttons.isEmpty())

        val bag = c.channels.getValue("bag.slots")
        assertEquals(96, bag.size)
        val layout = bag.layout!!
        assertEquals(4, layout.stride)
        assertEquals(2, layout.field("qty")!!.offset)
    }

    @Test
    fun eachBuildResolvesItsOwnSymbols() {
        val json = example()
        val ntsc = DsProfileCompiler.compile(json, 0xA1B2C3D4L)
        val pal = DsProfileCompiler.compile(json, 0x5E6F7A8BL)
        assertFalse(ntsc.program.contentEquals(pal.program))
        expectFailure(json, 0x12345678L, "no build for CRC 12345678")
    }

    @Test
    fun aWildcardBuildCompilesForAnyGame() {
        val json = example().replace("\"5E6F7A8B\"", "\"*\"")
        val c = DsProfileCompiler.compile(json, 0x99999999L)
        assertEquals(0, ByteBuffer.wrap(c.program).order(ByteOrder.LITTLE_ENDIAN).getInt(16))
    }

    @Test
    fun mistakesAreNamed() {
        val json = example()
        val crc = 0xA1B2C3D4L
        expectFailure("{", crc, "not valid JSON")
        expectFailure(json.replace("[[g_game]+0x18]", "[[g_gmae]+0x18]"), crc, "'g_gmae' is not a symbol")
        expectFailure(json.replace("[[g_game]+0x18]", "[[g_game]+0x18"), crc, "missing ']'")
        expectFailure(json.replace("\"value\": \"player.hp\"", "\"value\": \"player.hpp\""), crc, "unknown channel 'player.hpp'")
        expectFailure(json.replace("\"on_tap\": \"confirm\"", "\"on_tap\": \"confirn\""), crc, "unknown action 'confirn'")
        expectFailure(json.replace("[\"cross\"]", "[\"crosss\"]"), crc, "unknown button")
        expectFailure(json.replace("\"at\": \"player+0x30\"", "\"at\": \"plyer+0x30\""), crc, "not an anchor or a symbol")
    }

    @Test
    fun stateDecodesWhatTheSamplerPublishes() {
        val c = DsProfileCompiler.compile(example(), 0xA1B2C3D4L)
        val slot = ByteBuffer.allocate(DsState.SLOT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        slot.putInt(0, 42)
        slot.putLong(8, 7L)
        val hp = c.channels.getValue("player.hp")
        val pos = c.channels.getValue("player.pos")
        val state = DsState()
        state.attach(slot)
        assertTrue(state.num(hp).isNaN()) // the valid bit is clear

        fun markValid(ch: DsChannel) {
            val at = DsState.VALID + (ch.index / 64) * 8
            slot.putLong(at, slot.getLong(at) or (1L shl (ch.index % 64)))
        }
        markValid(hp)
        markValid(pos)
        slot.putShort(DsState.PAYLOAD + hp.offset, 87)
        slot.putFloat(DsState.PAYLOAD + pos.offset, 10f)
        slot.putFloat(DsState.PAYLOAD + pos.offset + 4, 20f)
        slot.putFloat(DsState.PAYLOAD + pos.offset + 8, -30f)
        assertEquals(87, state.int(hp))
        val v = FloatArray(3)
        assertTrue(state.vec3(pos, v))
        assertEquals(-30f, v[2], 0f)
        assertEquals(42L, state.frame)
        assertEquals(7L, state.epoch)

        slot.putShort(DsState.PAYLOAD + hp.offset, 20000) // outside the declared range
        assertTrue(state.num(hp).isNaN())
        slot.putFloat(DsState.PAYLOAD + pos.offset, Float.NaN)
        assertFalse(state.vec3(pos, v))
    }
}
