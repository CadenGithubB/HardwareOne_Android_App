package com.hardwareone.console.pipe

/**
 * Where an admitted stream goes, by its OPEN's address type (phone-link design §7): type 4
 * (LOCAL) to the in-memory console endpoint, types 1–3 to the relay's single TCP connect through
 * [relay] (the VPN-bound connector in the app). Neither path accepts the other's type, so with the
 * session's admission checks a console OPEN can never become a socket and a relay OPEN can never
 * reach the console: two independent checks.
 *
 * The engine wraps any plain [PipeConnector] in one of these, so every engine dispatches the same way.
 */
class DispatchingConnector(private val relay: PipeConnector) : PipeConnector {

    /** A relay stream's one connect. Only address types 1–3; anything else is refused before any DNS or TCP. */
    override fun connect(target: PipeTarget, timeoutMs: Long): PipeSocket {
        if (!isRelay(target.type)) throw PipeConnectException(PipeError.TARGET_DENIED)
        return relay.connect(target, timeoutMs)
    }

    /**
     * The console endpoint for stream [id] of session [session], only for an OPEN of address type
     * [PipeWire.CONSOLE_TYPE] on [PipeWire.CONSOLE_PORT]; null for anything else (a relay type
     * never reaches the console).
     */
    fun console(type: Int, port: Int, session: Long, id: Int, link: ConsoleEndpoint.Link): ConsoleEndpoint? {
        if (type != PipeWire.CONSOLE_TYPE || port != PipeWire.CONSOLE_PORT || id == 0) return null
        return ConsoleEndpoint(session, id, link)
    }

    companion object {
        fun isRelay(type: Int): Boolean = type == PipeTarget.IPV4 || type == PipeTarget.IPV6 || type == PipeTarget.DNS
    }
}
