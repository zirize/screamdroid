package io.github.zirize.screamdroid.net

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * The phone's half of the control protocol (docs/protocol.md 「Control protocol」).
 *
 * 🔑 **One socket on an ephemeral port, for everything.** Queries, takes and connects go out of
 *    it and the answers and notices come back to it, so nothing has to be opened on the phone and
 *    the PC needs no address but the one it reads off the packet.
 *
 * 🔑 **Multicast stays joined in both modes** (the service keeps its MulticastLock): a PC that
 *    went back to multicast without this phone hearing about it is still heard, so a stale
 *    button never means silence.
 */
class ControlClient(
    private val scope: CoroutineScope,
    private val deviceName: String,
    /** Where the PC should send the audio when it unicasts: this phone's unicast port. */
    private val audioPort: () -> Int,
    /** A PC was chosen; remember its nickname for next time. */
    private val onChosen: (String) -> Unit,
    /** The 「make the PC play through this phone」 switch, read at the moment it matters. */
    private val autoOutput: () -> Boolean = { false },
    private val port: Int = Control.DEFAULT_PORT,
) {
    enum class Phase { IDLE, ASKING, CHOOSING, TAKING }

    enum class Message { NOT_FOUND, FAILED, TAKEN, OUTPUT_MOVED, LOST, UNICAST_OFF }

    data class State(
        val phase: Phase = Phase.IDLE,
        /** The PC unicasting to this phone, or null for multicast. */
        val unicastFrom: PcChoice.Pc? = null,
        /** Filled while [phase] is CHOOSING. */
        val choices: List<PcChoice.Pc> = emptyList(),
        /** The last thing worth telling the person, until the next press. */
        val message: Message? = null,
        /** Auto output: the PC this phone is connected to, if any. */
        val connectedTo: PcChoice.Pc? = null,
        /** Auto output: that PC's default output is this phone's sink. */
        val outputHere: Boolean = false,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val instanceId = Random.nextInt()
    private var socket: DatagramSocket? = null
    private var readJob: Job? = null
    private val pending = ConcurrentHashMap<Int, Channel<PcChoice.Pc>>()

    fun start() {
        if (socket != null) return
        socket = runCatching {
            DatagramSocket(null).apply {
                broadcast = true
                bind(InetSocketAddress(0))
            }
        }.onFailure { Log.w(TAG, "no control socket", it) }.getOrNull()
        val s = socket ?: return
        readJob = scope.launch(Dispatchers.IO) { readLoop(s) }
    }

    // ── what the button does ─────────────────────────────────────────────────

    /** A tap: back to multicast if unicast, otherwise find a PC and ask it to unicast. */
    fun press(remembered: String, unicastEnabled: Boolean) {
        val unicast = _state.value.unicastFrom
        if (unicast != null) {
            scope.launch { release(unicast) }
            return
        }
        find(remembered, unicastEnabled, forceList = false)
    }

    /** A long press: always show the list. */
    fun pressLong(remembered: String, unicastEnabled: Boolean) =
        find(remembered, unicastEnabled, forceList = true)

    /** The person picked [pc] from the list. */
    fun pick(pc: PcChoice.Pc) {
        scope.launch { take(pc) }
    }

    fun dismissChoices() {
        _state.update { if (it.phase == Phase.CHOOSING) it.copy(phase = Phase.IDLE, choices = emptyList()) else it }
    }

    /**
     * 🔑 **The status check, instead of a timer.** Called when the screen comes to the front: one
     *    query to the PC the button names, and the button is corrected from the answer. That heals
     *    a restarted PC module and a notice that got lost.
     */
    fun check() {
        val pc = _state.value.unicastFrom ?: return
        scope.launch {
            val a = request(pc, retry = false) { Control.query(it) }
            if (a?.mode != Control.Mode.UNICAST_TO_YOU) {
                Log.i(TAG, "status check: ${pc.nickname} is not unicasting to us any more")
                _state.update { it.copy(unicastFrom = null, message = Message.LOST) }
            }
        }
    }

    private fun find(remembered: String, unicastEnabled: Boolean, forceList: Boolean) {
        if (_state.value.phase != Phase.IDLE && _state.value.phase != Phase.CHOOSING) return
        if (!unicastEnabled) {
            // 🔴 The PC would send to a port this phone is not listening on.
            _state.update { it.copy(message = Message.UNICAST_OFF) }
            return
        }
        scope.launch {
            _state.update { it.copy(phase = Phase.ASKING, message = null, choices = emptyList()) }
            val answers = ask()
            when (val r = PcChoice.choose(answers, remembered, forceList)) {
                PcChoice.Result.None ->
                    _state.update { it.copy(phase = Phase.IDLE, message = Message.NOT_FOUND) }
                is PcChoice.Result.Take -> take(r.pc)
                is PcChoice.Result.Ask ->
                    _state.update { it.copy(phase = Phase.CHOOSING, choices = r.pcs) }
            }
        }
    }

    private suspend fun take(pc: PcChoice.Pc) {
        _state.update { it.copy(phase = Phase.TAKING, choices = emptyList(), message = null) }
        val a = request(pc) { Control.take(it, audioPort(), deviceName) }
        if (a?.mode == Control.Mode.UNICAST_TO_YOU) {
            Log.i(TAG, "unicast from ${pc.nickname} (${pc.address})")
            onChosen(pc.nickname)
            _state.update { it.copy(phase = Phase.IDLE, unicastFrom = pc.copy(mode = a.mode)) }
            // 🔑 **Choosing a PC with the switch on also makes it play through this phone.**
            //    Otherwise a PC left on HDMI agrees to unicast and still sends nothing: the sink
            //    only carries sound while it is the default output.
            if (autoOutput()) connectTo(pc)
        } else {
            _state.update { it.copy(phase = Phase.IDLE, message = Message.FAILED) }
        }
    }

    private suspend fun release(pc: PcChoice.Pc) {
        request(pc) { Control.release(it) }
        // 🔑 Multicast either way: an unanswered release most likely means the PC already went
        //    back by itself, and the group is joined regardless.
        _state.update { it.copy(unicastFrom = null, message = null) }
        // 🔑 **Leaving 「Just this phone」 also gives that PC its output back.** The press that
        //    took the PC connected it, so the press that lets go disconnects it; otherwise the
        //    PC stays on this phone's sink until the switch is turned off or the service stops.
        val connected = _state.value.connectedTo
        if (connected != null && connected.address == pc.address) {
            Log.i(TAG, "auto output: released ${pc.nickname}, disconnecting")
            _state.update { it.copy(connectedTo = null, outputHere = false) }
            sendDisconnect(connected)
        }
    }

    // ── auto output ──────────────────────────────────────────────────────────

    // 🔴 **Only the 「Just this phone」 press connects - never the receiver starting.** Starting
    //    would switch a PC whose old setup still sends elsewhere, and a phone with no headphones
    //    in could suddenly play out loud (user, 2026-11-10). Stopping still disconnects.

    /**
     * Connect to [pc] for auto output, first giving any other PC its output back.
     *
     * 🔑 One PC at a time: two PCs both switched to this phone would both send to it, and the
     *    phone can play only one stream (SourceGate).
     */
    private suspend fun connectTo(pc: PcChoice.Pc) {
        val previous = _state.value.connectedTo
        if (previous != null && previous.address != pc.address) {
            Log.i(TAG, "auto output: leaving ${previous.nickname} for ${pc.nickname}")
            sendDisconnect(previous)
            _state.update { it.copy(connectedTo = null, outputHere = false) }
        }
        val a = request(pc) { Control.connect(it, instanceId, deviceName) }
        if (a != null) {
            Log.i(TAG, "auto output: connected to ${pc.nickname}, ${a.autoOutput}")
            _state.update {
                it.copy(connectedTo = pc, outputHere = a.autoOutput == Control.AutoOutput.ON_DEFAULT)
            }
        }
    }

    /** *disconnect* three times, 100 ms apart - a lost one costs the PC its output. */
    private suspend fun sendDisconnect(pc: PcChoice.Pc) = withContext(Dispatchers.IO) {
        val s = socket ?: return@withContext
        val req = Random.nextInt()
        repeat(3) {
            runCatching { send(s, pc.address, pc.port, Control.disconnect(req, instanceId)) }
            delay(100)
        }
    }

    /** The switch was turned off while connected: give the PC its output back now. */
    fun autoDisconnect() {
        val pc = _state.value.connectedTo ?: return
        _state.update { it.copy(connectedTo = null, outputHere = false) }
        scope.launch { sendDisconnect(pc) }
    }

    /**
     * Release and disconnect, then close. Called as the service stops.
     *
     * 🔴 **On a thread of its own, not the scope**: the scope is being cancelled at this moment,
     *    and onDestroy runs on the main thread, where Android forbids network I/O.
     *    *disconnect* goes three times, 100 ms apart - a lost one costs the PC its output.
     */
    fun stop() {
        val s = socket ?: return
        socket = null
        readJob?.cancel()
        val st = _state.value
        Thread({
            runCatching {
                st.unicastFrom?.let { send(s, it.address, it.port, Control.release(Random.nextInt())) }
                st.connectedTo?.let { pc ->
                    val req = Random.nextInt()
                    repeat(3) {
                        send(s, pc.address, pc.port, Control.disconnect(req, instanceId))
                        Thread.sleep(100)
                    }
                }
            }
            s.close()
        }, "control-stop").start()
        _state.value = State()
    }

    // ── sockets ──────────────────────────────────────────────────────────────

    /** Broadcast one query and gather the answers for [windowMs]. */
    private suspend fun ask(windowMs: Long = ASK_WINDOW_MS): List<PcChoice.Pc> {
        val s = socket ?: return emptyList()
        val req = Random.nextInt()
        val ch = Channel<PcChoice.Pc>(Channel.UNLIMITED)
        pending[req] = ch
        try {
            val packet = Control.query(req)
            withContext(Dispatchers.IO) {
                for (target in broadcastTargets()) {
                    runCatching { send(s, target, port, packet) }
                        .onFailure { Log.w(TAG, "query to $target failed: $it") }
                }
            }
            val out = mutableListOf<PcChoice.Pc>()
            withTimeoutOrNull(windowMs) {
                while (isActive) out += ch.receive()
            }
            return out.distinctBy { it.address }
        } finally {
            pending.remove(req)
        }
    }

    /** Send one request to [pc] and wait for its answer; one retry by default. */
    private suspend fun request(
        pc: PcChoice.Pc,
        retry: Boolean = true,
        build: (Int) -> ByteArray,
    ): Control.Answer? {
        val s = socket ?: return null
        repeat(if (retry) 2 else 1) {
            val req = Random.nextInt()
            val ch = Channel<PcChoice.Pc>(Channel.UNLIMITED)
            pending[req] = ch
            try {
                withContext(Dispatchers.IO) { runCatching { send(s, pc.address, pc.port, build(req)) } }
                val got = withTimeoutOrNull(ANSWER_TIMEOUT_MS) { ch.receive() }
                if (got != null) return lastAnswer[req]
            } finally {
                pending.remove(req)
                lastAnswer.remove(req)
            }
        }
        return null
    }

    private val lastAnswer = ConcurrentHashMap<Int, Control.Answer>()

    private suspend fun readLoop(s: DatagramSocket) {
        val buf = ByteArray(256)
        while (scope.isActive && !s.isClosed) {
            val p = DatagramPacket(buf, buf.size)
            if (runCatching { s.receive(p) }.isFailure) {
                delay(50)
                continue
            }
            val from = p.address?.hostAddress ?: continue
            Control.parseAnswer(buf, p.length)?.let { a ->
                val ch = pending[a.requestId] ?: return@let
                lastAnswer[a.requestId] = a
                ch.trySend(
                    PcChoice.Pc(from, p.port, a.nickname, a.sendingNow, a.mode, a.autoOutput),
                )
            }
            Control.parseNotice(buf, p.length)?.let { n -> onNotice(from, n) }
        }
    }

    private fun onNotice(from: String, n: Control.Notice) {
        Log.i(TAG, "notice from $from: ${n.reason}")
        _state.update { st ->
            var next = st
            if (st.unicastFrom?.address == from) {
                val msg = if (n.reason == Control.NoticeReason.TAKEN) Message.TAKEN else Message.OUTPUT_MOVED
                next = next.copy(unicastFrom = null, message = msg)
            }
            // 🔑 The output moving away also means it is no longer this phone's.
            if (n.reason == Control.NoticeReason.OUTPUT_MOVED && st.connectedTo?.address == from) {
                next = next.copy(outputHere = false)
            }
            next
        }
    }

    private fun send(s: DatagramSocket, address: String, port: Int, data: ByteArray) {
        s.send(DatagramPacket(data, data.size, InetAddress.getByName(address), port))
    }

    /**
     * 🔑 **Both broadcasts.** Some access points drop the limited one (255.255.255.255) and pass
     *    the subnet's own, others the other way round; sending both costs one packet.
     */
    private fun broadcastTargets(): List<String> {
        val directed = runCatching {
            LocalAddress.ipv4Interface()?.interfaceAddresses
                ?.firstOrNull { it.address is Inet4Address }?.broadcast?.hostAddress
        }.getOrNull()
        return listOfNotNull(LIMITED_BROADCAST, directed).distinct()
    }

    companion object {
        private const val TAG = "ControlClient"
        private const val LIMITED_BROADCAST = "255.255.255.255"
        const val ASK_WINDOW_MS = 500L
        const val ANSWER_TIMEOUT_MS = 1_000L
    }
}
