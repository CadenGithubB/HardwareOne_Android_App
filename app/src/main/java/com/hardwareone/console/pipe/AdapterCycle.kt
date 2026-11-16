package com.hardwareone.console.pipe

/**
 * Whether the GATT server open when Bluetooth reports STATE_ON is stale or fresh. A server that
 * outlived a stack restart whose OFF never reached us is stale and must be dropped before opening
 * again (it would otherwise never advertise). After an OFF we did see, the server was closed then,
 * and the tick may already have opened a fresh one as the adapter came up: keep that one, since
 * closing it would drop a P4 connect in flight. Not thread-safe: the runtime's thread only.
 */
internal class AdapterCycle {
    private var offSeen = false

    /** TURNING_OFF or OFF reached us (the server was closed). */
    fun off() {
        offSeen = true
    }

    /** STATE_ON: true when the current server must be dropped before opening; starts a new cycle. */
    fun onNeedsReset(): Boolean = (!offSeen).also { offSeen = false }
}
