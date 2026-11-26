package io.github.zirize.screamdroid.net

/**
 * Which PC a button press goes to, decided from the answers to one query.
 *
 * 🔑 **Pure, so the rules are unit tests**: none, one, several, the remembered one, the long
 *    press, and two PCs with the same nickname. The socket work is ControlClient's.
 */
object PcChoice {

    /** One PC that answered. [address] is the answer's source, which is where *take* goes. */
    data class Pc(
        val address: String,
        val port: Int,
        val nickname: String,
        val sendingNow: Boolean,
        val mode: Control.Mode,
        val autoOutput: Control.AutoOutput,
    ) {
        /** Last octet, for telling two PCs with one nickname apart. */
        val lastOctet: String get() = address.substringAfterLast('.')
    }

    sealed interface Result {
        /** Nobody answered: broadcast blocked, PC off, or the feature not enabled there. */
        data object None : Result

        /** Go straight to this one. */
        data class Take(val pc: Pc) : Result

        /** Let the person pick; [pcs] is already in display order. */
        data class Ask(val pcs: List<Pc>) : Result
    }

    /**
     * @param remembered the nickname chosen last time, "" for none.
     * @param forceList the long press: always show the list, even for one PC.
     */
    fun choose(answers: List<Pc>, remembered: String, forceList: Boolean = false): Result {
        val pcs = answers.distinctBy { it.address }
        if (pcs.isEmpty()) return Result.None
        if (forceList) return Result.Ask(order(pcs))
        if (pcs.size == 1) return Result.Take(pcs[0])
        if (remembered.isNotEmpty()) {
            val same = pcs.filter { it.nickname == remembered }
            // 🔑 Two PCs answering with the remembered name is no answer: ask rather than guess.
            if (same.size == 1) return Result.Take(same[0])
        }
        return Result.Ask(order(pcs))
    }

    /** PCs that are sending sound right now first - that is almost always the one meant. */
    fun order(pcs: List<Pc>): List<Pc> =
        pcs.sortedWith(compareByDescending<Pc> { it.sendingNow }.thenBy { it.nickname }.thenBy { it.address })

    /**
     * The label a list shows. The last octet is added **only** when two PCs share a nickname, so
     * the ordinary case reads as names and nothing else.
     */
    fun label(pc: Pc, all: List<Pc>): String {
        val name = pc.nickname.ifEmpty { pc.address }
        val clash = all.count { it.nickname == pc.nickname } > 1
        return if (clash) "$name (.${pc.lastOctet})" else name
    }
}
