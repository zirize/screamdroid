package io.github.zirize.screamdroid.net

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The control protocol spoken with the PC sender: unicast button and auto output.
 *
 * 🔑 **Pure functions over byte arrays**, so every field position is a unit test rather than a
 *    guess checked on a phone. The format is written down in docs/protocol.md
 *    「Control protocol」; this file and the sender module are both built from that table.
 *
 * 🔴 **Separate from the audio packets and on a separate port.** Nothing here touches the Scream
 *    wire format; a sender without the feature simply never answers.
 */
object Control {
    const val DEFAULT_PORT = 4009
    private val MAGIC = "SCRMDRD1".toByteArray(Charsets.US_ASCII)
    const val NAME_MAX = 32

    const val QUERY = 1
    const val TAKE = 2
    const val RELEASE = 3
    const val ANSWER = 4
    const val NOTICE = 5
    const val CONNECT = 6
    const val DISCONNECT = 7

    /** What the sender is doing with its stream, from where the asking phone stands. */
    enum class Mode { CONFIGURED, UNICAST_TO_YOU, UNICAST_TO_OTHER }

    /** Auto output as the sender reports it. */
    enum class AutoOutput { OFF, ON_NOT_DEFAULT, ON_DEFAULT }

    enum class NoticeReason { TAKEN, OUTPUT_MOVED, UNKNOWN }

    data class Answer(
        val requestId: Int,
        val senderId: Int,
        val mode: Mode,
        val sendingNow: Boolean,
        val autoOutput: AutoOutput,
        val nickname: String,
    )

    data class Notice(val senderId: Int, val reason: NoticeReason, val nickname: String)

    fun query(requestId: Int): ByteArray = packet(QUERY) { putInt(requestId) }

    fun take(requestId: Int, audioPort: Int, deviceName: String): ByteArray = packet(TAKE) {
        putInt(requestId)
        putShort(audioPort.toShort())
        putName(deviceName)
    }

    fun release(requestId: Int): ByteArray = packet(RELEASE) { putInt(requestId) }

    fun connect(requestId: Int, instanceId: Int, deviceName: String): ByteArray = packet(CONNECT) {
        putInt(requestId)
        putInt(instanceId)
        putName(deviceName)
    }

    fun disconnect(requestId: Int, instanceId: Int): ByteArray = packet(DISCONNECT) {
        putInt(requestId)
        putInt(instanceId)
    }

    /** An answer, or null for anything else - including a malformed one, which is ignored. */
    fun parseAnswer(data: ByteArray, length: Int = data.size): Answer? {
        val b = body(data, length, ANSWER) ?: return null
        if (b.remaining() < 4 + 4 + 3 + 1) return null
        val req = b.int
        val sender = b.int
        val mode = when (b.get().toInt()) {
            0 -> Mode.CONFIGURED
            1 -> Mode.UNICAST_TO_YOU
            2 -> Mode.UNICAST_TO_OTHER
            else -> return null
        }
        val sending = b.get().toInt() != 0
        val auto = when (b.get().toInt()) {
            0 -> AutoOutput.OFF
            1 -> AutoOutput.ON_NOT_DEFAULT
            2 -> AutoOutput.ON_DEFAULT
            else -> return null
        }
        val name = name(b) ?: return null
        return Answer(req, sender, mode, sending, auto, name)
    }

    fun parseNotice(data: ByteArray, length: Int = data.size): Notice? {
        val b = body(data, length, NOTICE) ?: return null
        if (b.remaining() < 4 + 1 + 1) return null
        val sender = b.int
        val reason = when (b.get().toInt()) {
            1 -> NoticeReason.TAKEN
            2 -> NoticeReason.OUTPUT_MOVED
            else -> NoticeReason.UNKNOWN
        }
        val name = name(b) ?: return null
        return Notice(sender, reason, name)
    }

    /**
     * Cut to [NAME_MAX] bytes without splitting a character.
     *
     * 🔑 A device name in Korean or Japanese is more than 32 bytes in UTF-8 long before it is 32
     *    characters, and half a character on the wire is a broken name in the PC's log.
     */
    fun utf8Cut(text: String, max: Int = NAME_MAX): ByteArray {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size <= max) return bytes
        var n = max
        while (n > 0 && (bytes[n].toInt() and 0xC0) == 0x80) n--
        return bytes.copyOf(n)
    }

    private fun packet(type: Int, fill: ByteBuffer.() -> Unit): ByteArray {
        val b = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        b.put(MAGIC)
        b.put(type.toByte())
        b.fill()
        return b.array().copyOf(b.position())
    }

    private fun ByteBuffer.putName(name: String) {
        val bytes = utf8Cut(name)
        put(bytes.size.toByte())
        put(bytes)
    }

    private fun body(data: ByteArray, length: Int, type: Int): ByteBuffer? {
        if (length < MAGIC.size + 1 || length > data.size) return null
        for (i in MAGIC.indices) if (data[i] != MAGIC[i]) return null
        if (data[MAGIC.size].toInt() != type) return null
        return ByteBuffer.wrap(data, MAGIC.size + 1, length - MAGIC.size - 1)
            .order(ByteOrder.LITTLE_ENDIAN)
    }

    private fun name(b: ByteBuffer): String? {
        if (!b.hasRemaining()) return null
        val n = b.get().toInt() and 0xFF
        if (n > NAME_MAX || n > b.remaining()) return null
        val bytes = ByteArray(n)
        b.get(bytes)
        return String(bytes, Charsets.UTF_8)
    }
}
