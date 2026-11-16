package com.hardwareone.console.pipe

/**
 * One value per pipe session, published when the session is ready and cleared when it ends: the
 * app console's view of the pipe's link ([PhonePipe.consoleLink]). Sessions only increase
 * ([PhonePipe.nextSessionToken]), but their stage reports run off the engine lock on whichever
 * thread made the change, so a session's "ready" can arrive after its own "ending". Once a session
 * is cleared (or a later one is), it can never publish again, and a clear for an older session
 * never removes a newer one's value. Pure and synchronized; no Android.
 */
internal class LinkGate<T : Any> {
    private var session = 0L
    private var value: T? = null
    /** Every session up to this one is over: a publish for any of them is refused. */
    private var clearedThrough = 0L

    /** Publishes [value] for [session] unless that session (or a later one) was already cleared. */
    @Synchronized
    fun publish(session: Long, value: T): Boolean {
        if (session <= clearedThrough) return false
        // Older than the value shown: that session is over too.
        if (this.value != null && session < this.session) return false
        this.session = session
        this.value = value
        return true
    }

    /**
     * Clears the published value when [session] is null or matches/is newer; remembers [session] so
     * a late publish of it is rejected. Returns the value that was cleared (or null).
     */
    @Synchronized
    fun clear(session: Long?): T? {
        val through = session ?: this.session
        if (through > clearedThrough) clearedThrough = through
        val v = value ?: return null
        if (through < this.session) return null
        value = null
        return v
    }

    @Synchronized
    fun current(): Pair<Long, T>? = value?.let { session to it }
}
