package io.github.thatsfguy.meshcore.protocol

/**
 * What to do when a repeater you are signed into stops answering.
 *
 * ## There is no session to expire
 *
 * Verified against the firmware 2026-08-09. A login writes an entry
 * into the repeater's ACL keyed by your public key (`ClientACL.h`) and
 * nothing ever expires it: no TTL is compared against `last_activity`,
 * admin entries are exempt from the LRU eviction that trims the table
 * (`ClientACL.cpp:102` only considers `!clients[i].isAdmin()`), and
 * non-guest entries are written to flash so they outlive a reboot.
 *
 * So "the session went stale" is never the diagnosis, and signing in
 * again is never the repair.
 *
 * ## What breaks is the route, in two halves
 *
 * Each direction is learned once, from the first copy of a flood to
 * arrive — the fastest copy, not the most reliable one:
 *
 * - **Our way there.** The repeater answers a flooded packet with a
 *   flooded PATH return carrying the path that packet took
 *   (`simple_repeater/MyMesh.cpp:683-687`), and our radio stores it as
 *   the contact's `out_path`.
 * - **Its way back.** Our radio then sends the repeater ONE direct
 *   packet describing the way back (`src/Mesh.cpp:174-177`) — no ACK,
 *   no retry — and the repeater stores that (`MyMesh.cpp:776`).
 *
 * A request over a dead route arrives nowhere, or arrives and is
 * answered down a dead route back. From the app those look the same.
 *
 * ## The repair is the request itself, flooded
 *
 * Clear our stored path (`CMD_RESET_PATH`, which sets `out_path_len =
 * OUT_PATH_UNKNOWN`, `companion_radio/MyMesh.cpp:1321`) and send the
 * same request again. With no path the radio floods it
 * (`BaseChatMesh::sendRequest`, `BaseChatMesh.cpp:677` and `:704`), and
 * a flooded request is answered by flood whatever route the repeater
 * had cached (`MyMesh.cpp:683`) — so one round trip both gets the
 * answer and re-learns both halves of the route.
 *
 * ## Why the ladder no longer signs in
 *
 * Until 2026-11-29 the repair was a blank-password login by flood and
 * then a full login with the saved password, asking again after each.
 * A diagnostics log from a distant node showed what that bought: the
 * probe answered, the request went back out DIRECT over the route the
 * probe had just learned, and failed again; then the password login
 * went direct over that same route — it cannot change a route — and
 * "worked", and the request failed a third time. Eighty seconds, and
 * the password on the air, to re-use one route three times.
 *
 * The case lost is a guest whose ACL entry was evicted (only non-admin
 * entries are). That node answers nothing until you sign in, and the
 * exhausted message sends you to the sign-in, where the password is
 * typed on purpose rather than spent by a background retry.
 */
object PathRecovery {

    /**
     * How far the recovery has escalated. Each stage is entered at most
     * once and only ever forwards, so a caller that loops on
     * [escalate] terminates.
     */
    enum class Stage {
        /** Nothing tried yet — the plain request. */
        Initial,

        /** Cleared our stored path and asked again, which floods. */
        Flooded,

        /** Out of repairs. */
        Exhausted,
    }

    /**
     * The next stage after the request at [from] went unanswered.
     *
     * [sentAsFlood] is how the radio reported sending it. A request that
     * already went out as a flood — no stored route, for instance right
     * after a ladder that gave up — has had the only repair there is;
     * repeating it is the same flood twice, which a captured log showed
     * costing twenty seconds to learn nothing.
     */
    fun escalate(from: Stage, sentAsFlood: Boolean = false): Stage = when (from) {
        Stage.Initial -> if (sentAsFlood) Stage.Exhausted else Stage.Flooded
        Stage.Flooded, Stage.Exhausted -> Stage.Exhausted
    }

    /** How many times the request itself is sent, worst case (sent direct first). */
    const val REQUEST_ATTEMPTS: Int = 2

    /**
     * What to tell the user while a repair is running, or null for
     * stages that are not worth narrating.
     *
     * Says what is actually being done — finding a new route — rather
     * than "signing in again", which would be the wrong story about a
     * session that never lapsed.
     */
    fun progressLabel(stage: Stage): String? = when (stage) {
        Stage.Flooded -> "No answer — asking again by flood to find a new route…"
        Stage.Initial, Stage.Exhausted -> null
    }

    /**
     * What to tell the user when every repair has been spent.
     *
     * Names the remaining explanations rather than blaming the login,
     * and offers the one thing a re-route cannot do for a guest whose
     * entry was evicted.
     */
    const val EXHAUSTED_MESSAGE: String =
        "No answer, even by flood. The node is out of reach or off — " +
            "or, if you are a guest there, it may have dropped you: sign in again."

    /**
     * Whether recovery is worth attempting at all.
     *
     * ## A pinned route makes the repair impossible, not merely rude
     *
     * The repair is a flooded request, and the radio floods only when
     * the contact has no stored path. A pinned contact has one, and the
     * repair works by clearing it — so with a pin in place the ladder
     * can only overwrite the pin on the way past, which is the one thing
     * the user asked it not to do.
     *
     * Driven on hardware 2026-08-09 and that is exactly what happened:
     * both repairs reported success, the pin was re-applied before each
     * retry, and ninety seconds and one cleartext password later the
     * screen said "The node has not answered yet."
     *
     * So for a pinned contact this reports the pin and stops. It fails
     * in a third of the time, never spends the credential on a problem
     * the credential cannot fix, and names the one thing the user can
     * actually change.
     *
     * **[pinned] must mean the user chose it.** It cannot be derived
     * from the contact record: `routingMode()` calls any stored path
     * "Manual", which is equally true of a route the radio learned by
     * itself. Deriving it there would switch recovery off for every
     * contact that has a working route — that is, for the population
     * this feature exists to serve.
     */
    fun shouldAttempt(pinned: Boolean): Boolean = !pinned

    /** Said instead of recovering, when the route was pinned by hand. */
    const val PINNED_MESSAGE: String =
        "No answer, and this contact has a pinned route. " +
            "Set routing back to Auto to let it re-route."
}
