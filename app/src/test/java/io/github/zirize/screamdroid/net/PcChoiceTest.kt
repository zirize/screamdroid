package io.github.zirize.screamdroid.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PcChoiceTest {

    private fun pc(addr: String, name: String, sending: Boolean = false) = PcChoice.Pc(
        address = addr, port = 4009, nickname = name, sendingNow = sending,
        mode = Control.Mode.CONFIGURED, autoOutput = Control.AutoOutput.OFF,
    )

    @Test
    fun `nobody answered`() {
        assertEquals(PcChoice.Result.None, PcChoice.choose(emptyList(), ""))
    }

    @Test
    fun `one PC is taken without a list`() {
        val a = pc("192.168.1.10", "study")
        assertEquals(PcChoice.Result.Take(a), PcChoice.choose(listOf(a), ""))
    }

    @Test
    fun `the same PC answering both broadcasts counts once`() {
        val a = pc("192.168.1.10", "study")
        assertEquals(PcChoice.Result.Take(a), PcChoice.choose(listOf(a, a.copy()), ""))
    }

    @Test
    fun `several PCs and nothing remembered ask, playing first`() {
        val a = pc("192.168.1.10", "b-study")
        val b = pc("192.168.1.11", "a-living", sending = true)
        val c = pc("192.168.1.12", "a-attic")
        val r = PcChoice.choose(listOf(a, b, c), "") as PcChoice.Result.Ask
        assertEquals(listOf(b, c, a), r.pcs)
    }

    @Test
    fun `the remembered PC is taken without a list`() {
        val a = pc("192.168.1.10", "study")
        val b = pc("192.168.1.11", "living")
        assertEquals(PcChoice.Result.Take(b), PcChoice.choose(listOf(a, b), "living"))
    }

    @Test
    fun `a remembered name that two PCs share is no answer`() {
        val a = pc("192.168.1.10", "pc")
        val b = pc("192.168.1.11", "pc")
        assertTrue(PcChoice.choose(listOf(a, b), "pc") is PcChoice.Result.Ask)
    }

    @Test
    fun `long press lists even one PC`() {
        val a = pc("192.168.1.10", "study")
        assertEquals(PcChoice.Result.Ask(listOf(a)), PcChoice.choose(listOf(a), "study", forceList = true))
    }

    @Test
    fun `labels add the last octet only on a clash`() {
        val a = pc("192.168.1.10", "pc")
        val b = pc("192.168.1.11", "pc")
        val c = pc("192.168.1.12", "study")
        val all = listOf(a, b, c)
        assertEquals("pc (.10)", PcChoice.label(a, all))
        assertEquals("pc (.11)", PcChoice.label(b, all))
        assertEquals("study", PcChoice.label(c, all))
    }
}
