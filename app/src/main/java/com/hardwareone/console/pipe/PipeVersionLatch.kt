package com.hardwareone.console.pipe

/**
 * The phone's version-mismatch streak (firmware-009 §5.4), mirroring the P4's own latch. Every
 * session that ends with [PipeEnd.versionMismatch] (the device's HELLO carried an inner version
 * other than 2, answered with the version signal) is a strike; [LIMIT] strikes in a row latch,
 * and while [latched] the phone stops advertising and the pipe page offers Retry. A session that
 * reached READY resets the streak; any other end (authentication, transport, a local failure)
 * neither adds to it nor resets it, as on the P4. A strike never charges the 30 s authentication
 * cooldown. The owner also clears it on Retry, Stop/Start and Forget; it is never persisted, so
 * an app process restart clears it too.
 *
 * Pure and unsynchronised: the owner calls it under its own lock.
 */
class PipeVersionLatch {
    /** Mismatch ends since the last READY session or clear, capped at [LIMIT]. */
    var strikes = 0
        private set

    val latched: Boolean get() = strikes >= LIMIT

    /** One finished session. true = this end latched the streak (advertising must stop). */
    fun onEnd(end: PipeEnd): Boolean {
        if (end.ready) {
            strikes = 0
            return false
        }
        if (!end.versionMismatch || latched) return false
        strikes++
        return latched
    }

    /** A session reached READY: the firmware and this app speak the same version. */
    fun onReady() {
        strikes = 0
    }

    /** Retry, Stop/Start or Forget. */
    fun clear() {
        strikes = 0
    }

    companion object {
        /** Consecutive mismatch ends that latch, as on the P4. */
        const val LIMIT = 3
    }
}
