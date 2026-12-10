package org.medianexus.music.playback

/*
 * B1r follower card, step 1c: the pure owner's vocabulary. Nothing here touches Android and
 * nothing in the app calls it yet. Times are elapsed-realtime milliseconds that the dispatcher
 * samples afresh on every call, receipts and wakes included.
 *
 * Inputs come in nine fact families (each the sole writer of one fact) plus the physical evidence
 * the dispatcher feeds back: numbered receipts, start deliveries, Media3 write offers, scoped
 * platform loss and clock wakes. Every effect carries an operation number; at most one is on the
 * stack at a time and only the receipt with that number settles it. Physical evidence names the
 * service instance it belongs to, and a receipt is read for the instance and choice that issued it.
 */
class Notice private constructor() {
    companion object {
        const val LOCAL_ID = 1001
        const val PAUSED_ID = 1003
        const val FIRST_START_MS = 7_000L // a provisional "here" and a transfer-away reservation
        const val REFUSAL_MS = 10_000L // a refused press stays readable this long
        const val RETRY_MS = 1_000L // the deferred retry of a failed stop, release, cancel or render
        const val EVALUATE_MS = 3_000L // a Media3 evaluation that never offered is asked for again
        const val TRIES = 3 // attempts before a failed disposal becomes a retained debt
    }

    enum class Block { UNKNOWN, OFFLINE, DRIVER, SERVER, LINK_OFF, DISMISSED }
    enum class Seen { PRESENT, ABSENT, UNKNOWN }
    enum class Play { PLAYING, PAUSED, END }
    enum class Action { PLAY, PAUSE, NEXT, PREVIOUS }
    enum class Role { NOTHING, LINE, BRIDGE, PLAYING, PAUSED }
    enum class Outcome { OK, FAILED, SUPERSEDED }
    enum class Write { PROMOTE, NOTIFY, DEMOTE, STOP }

    /** Everything a PC face shows: entry, captured aim, content revision, controls, refusal. */
    data class Look(
        val entry: Int,
        val aim: Int,
        val content: Int,
        val controls: Set<Action>,
        val refused: Boolean = false,
    )

    data class Want(val role: Role, val look: Look? = null)

    // ---- the nine facts --------------------------------------------------------------------

    /** Fact 1. [serial] counts rising edges of activity visibility. */
    data class Ctx(val instance: Int? = null, val visible: Boolean = false, val serial: Int = 0)

    /** Fact 2. Every set and clear advances [epoch]; sign-out and Offline also cancel. */
    data class Elig(
        val account: String? = null,
        val door: Int = 0,
        val blocks: Set<Block> = setOf(Block.UNKNOWN),
        val epoch: Int = 0,
        val accountRev: Int = 0,
        val offlineRev: Int = 0,
    )

    /** Fact 3. [gen] counts edges, [offGen] is the last disconnect edge, [change] counts changes of [seen]. */
    data class Car(
        val gen: Int = 0,
        val offGen: Int = 0,
        val query: Int = 0,
        val seen: Seen = Seen.UNKNOWN,
        val change: Int = 0,
        val evidence: Int = 0,
        val asking: Int? = null,
        val askGen: Int = 0,
    )

    /** What a link turn captured before its first input read. */
    data class Stamp(
        val instance: Int?,
        val account: String?,
        val door: Int,
        val epoch: Int,
        val allowed: Boolean,
        val carGen: Int,
        val carChange: Int,
    )

    data class Host(val seq: Int, val stamp: Stamp, val play: Play, val look: Look, val until: Long)

    /** Fact 4: the one host record plus the stamps of turns still running. */
    data class Turns(val begun: Map<Int, Stamp> = emptyMap(), val seq: Int = 0, val host: Host? = null)

    /**
     * Fact 5. [bridged] was stamped at arrival. [until] marks a provisional "here", stamped at its
     * first observation with its turn's [fence]; [here] is the last "here" transfer ticket seen.
     */
    data class Local(
        val gen: Int,
        val account: String?,
        val online: Boolean,
        val accountRev: Int,
        val offlineRev: Int,
        val bridged: Boolean,
        val until: Long? = null,
        val ended: Boolean = false,
        val fence: Stamp? = null,
        val here: Int = 0,
    )

    /** Fact 6. [rev] changes with every observation, so a pause withdraws an old qualification. */
    data class Player(val gen: Int, val playing: Boolean, val rev: Int)

    /** Fact 7. [dest] is the aim of the PC that must confirm the transfer. */
    data class Transfer(
        val ticket: Int,
        val source: Int,
        val seq: Int,
        val dest: Int,
        val stamp: Stamp,
        val until: Long,
        val relinquished: Boolean = false,
    )

    /** Fact 8. [instance] and [face] name the card the press was made on. */
    data class Press(
        val id: Int,
        val action: Action,
        val entry: Int,
        val aim: Int,
        val instance: Int,
        val face: Int,
        val at: Long,
        val ok: Boolean? = null,
    )

    /** Fact 9: a read-only projection of the owner's ledger of verified effects. */
    data class Standing(
        val fg: Role = Role.NOTHING,
        val lineGen: Int? = null,
        val floor: Int = 0,
        val refusedSerial: Int? = null,
        val lost: Int? = null,
    )

    data class Facts(
        val ctx: Ctx = Ctx(),
        val elig: Elig = Elig(),
        val car: Car = Car(),
        val turns: Turns = Turns(),
        val local: Local? = null,
        val player: Player? = null,
        val transfer: Transfer? = null,
        val press: Press? = null,
        val standing: Standing = Standing(),
    )

    // ---- inputs ----------------------------------------------------------------------------

    sealed interface Input

    sealed interface LifecycleObserved : Input
    data class Attached(val instance: Int, val residual: Set<Int> = emptySet()) : LifecycleObserved
    data class Destroyed(val instance: Int) : LifecycleObserved
    data class Visible(val visible: Boolean) : LifecycleObserved

    sealed interface EligibilityChanged : Input
    data class Account(val name: String?) : EligibilityChanged
    data class Door(val door: Int) : EligibilityChanged
    data class Blocked(val block: Block, val on: Boolean) : EligibilityChanged

    sealed interface CarObserved : Input
    data class CarEdge(val connected: Boolean) : CarObserved
    data class CarQuery(val serial: Int) : CarObserved
    data class CarRead(val gen: Int, val serial: Int, val present: Boolean?) : CarObserved
    data class CarConnect(val id: Int) : CarObserved

    sealed interface LinkTurn : Input
    data class TurnBegun(val seq: Int) : LinkTurn
    data class TurnDone(val seq: Int, val play: Play, val look: Look, val until: Long) : LinkTurn

    sealed interface LocalChoiceChanged : Input
    data class Ask(val gen: Int, val account: String?, val online: Boolean = false) : LocalChoiceChanged
    /** The PC reports, inside running turn [seq], that transfer [ticket] moved playback here. */
    data class Here(val seq: Int, val ticket: Int) : LocalChoiceChanged
    data class Ended(val gen: Int) : LocalChoiceChanged

    data class PlayerObserved(val gen: Int, val playing: Boolean) : Input

    sealed interface TransferObserved : Input
    data class Away(val ticket: Int, val source: Int, val seq: Int, val dest: Int) : TransferObserved
    data class Relinquished(val ticket: Int) : TransferObserved

    sealed interface PresentationObserved : Input
    data class Pressed(val id: Int, val action: Action, val entry: Int, val aim: Int, val instance: Int, val face: Int) : PresentationObserved
    data class PressAnswered(val id: Int, val ok: Boolean) : PresentationObserved

    /**
     * The numbered result of the call on the stack, with the issuing service's foreground sampled
     * after it and whether that row carries B1r's tag ([ours]). A caller reply (Permit, Admit,
     * CarReply, Control, Fail) is OK once it reached its caller; FAILED and SUPERSEDED mean it did not.
     */
    data class Receipt(val op: Int, val outcome: Outcome, val fg: Int?, val handle: Int? = null, val ours: Boolean? = null) : Input
    data class StartDelivered(val instance: Int, val startId: Int) : Input
    data class Offer(val id: Int, val instance: Int?, val era: Int, val ticket: Int?, val write: Write) : Input
    data class Lost(val instance: Int, val id: Int) : Input
    data object Wake : Input

    // ---- effects ---------------------------------------------------------------------------

    sealed interface Effect { val op: Int }
    data class Permit(override val op: Int, val stamp: Stamp, val evidence: Int, val following: Boolean, val port: Int?) : Effect
    data class Admit(override val op: Int, val gen: Int, val ok: Boolean) : Effect
    data class CarReply(override val op: Int, val id: Int, val ok: Boolean) : Effect
    data class Answer(override val op: Int, val offer: Int, val run: Boolean) : Effect
    data class StartSelf(override val op: Int) : Effect
    data class MakeToken(override val op: Int, val id: Int) : Effect
    /** [choice] is the local choice a bridge was issued for; its failure is charged to that choice. */
    data class Promote(override val op: Int, val id: Int, val role: Role, val look: Look?, val handle: Int?, val choice: Int? = null) : Effect
    data class Render(override val op: Int, val id: Int, val look: Look) : Effect
    data class Release(override val op: Int, val handle: Int) : Effect
    data class Revoke(override val op: Int, val handle: Int) : Effect
    data class Cancel(override val op: Int, val id: Int) : Effect
    data class StopFg(override val op: Int) : Effect
    data class StopSelf(override val op: Int, val startId: Int) : Effect
    data class Retire(override val op: Int, val instance: Int) : Effect
    data class Evaluate(override val op: Int, val gen: Int, val rev: Int) : Effect
    data class Control(override val op: Int, val press: Int, val action: Action, val entry: Int, val aim: Int) : Effect
    data class Fail(override val op: Int, val gen: Int) : Effect

    /** What one dispatch hands back: at most one effect, the next deadline, and the wanted face. */
    data class Step(val effect: Effect?, val wake: Long?, val want: Want)

    /** The stamp Media3 write offers carry from scheduling. */
    data class LineTicket(val instance: Int?, val era: Int)

    /** The durable playing-ID allocator: 1002 once per installation, then fresh IDs; null when spent. */
    fun interface PlayingIds { fun claim(): Int? }
}
