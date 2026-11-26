package io.github.zirize.screamdroid.net

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Byte positions from docs/protocol.md 「Control protocol」 - the module is built from the same table. */
class ControlTest {

    private val magic = "SCRMDRD1".toByteArray(Charsets.US_ASCII)

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun `query is magic, type 1 and the request id little-endian`() {
        assertArrayEquals(magic + bytes(1, 0x78, 0x56, 0x34, 0x12), Control.query(0x12345678))
    }

    @Test
    fun `take carries the audio port and the device name`() {
        val p = Control.take(1, 4010, "A90")
        assertArrayEquals(magic + bytes(2, 1, 0, 0, 0, 0xAA, 0x0F, 3) + "A90".toByteArray(), p)
    }

    @Test
    fun `release, connect and disconnect`() {
        assertArrayEquals(magic + bytes(3, 2, 0, 0, 0), Control.release(2))
        assertArrayEquals(
            magic + bytes(6, 3, 0, 0, 0, 9, 0, 0, 0, 1) + "x".toByteArray(),
            Control.connect(3, 9, "x"),
        )
        assertArrayEquals(magic + bytes(7, 4, 0, 0, 0, 9, 0, 0, 0), Control.disconnect(4, 9))
    }

    @Test
    fun `an answer is read field by field`() {
        val name = "Café PC".toByteArray()
        val p = magic + bytes(4, 1, 0, 0, 0, 0xEF, 0xBE, 0xAD, 0xDE, 1, 1, 2, name.size) + name
        val a = Control.parseAnswer(p)!!
        assertEquals(1, a.requestId)
        assertEquals(0xDEADBEEF.toInt(), a.senderId)
        assertEquals(Control.Mode.UNICAST_TO_YOU, a.mode)
        assertEquals(true, a.sendingNow)
        assertEquals(Control.AutoOutput.ON_DEFAULT, a.autoOutput)
        assertEquals("Café PC", a.nickname)
    }

    @Test
    fun `a notice is read`() {
        val p = magic + bytes(5, 1, 0, 0, 0, 2, 2) + "hp".toByteArray()
        val n = Control.parseNotice(p)!!
        assertEquals(Control.NoticeReason.OUTPUT_MOVED, n.reason)
        assertEquals("hp", n.nickname)
    }

    @Test
    fun `junk, short and lying packets are ignored`() {
        assertNull(Control.parseAnswer(bytes(1, 2, 3)))
        assertNull(Control.parseAnswer("SCRMDRD2".toByteArray() + bytes(4)))
        // name length says 9, only 2 bytes follow
        assertNull(Control.parseAnswer(magic + bytes(4, 1, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 9, 65, 66)))
        // a notice is not an answer
        assertNull(Control.parseAnswer(magic + bytes(5, 1, 0, 0, 0, 1, 0)))
        // unknown mode
        assertNull(Control.parseAnswer(magic + bytes(4, 1, 0, 0, 0, 1, 0, 0, 0, 7, 0, 0, 0)))
    }

    @Test
    fun `the length argument wins over the buffer size`() {
        val p = magic + bytes(4, 1, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 1) + "a".toByteArray() + ByteArray(50)
        assertEquals("a", Control.parseAnswer(p, p.size - 50)!!.nickname)
    }

    @Test
    fun `a long name is cut at a character boundary`() {
        val cut = Control.utf8Cut("€".repeat(20))   // 60 bytes
        assertEquals(30, cut.size)                   // 10 whole characters, not 32 bytes
        assertEquals("€".repeat(10), String(cut, Charsets.UTF_8))
    }
}
