package net.asksakis.massdroidv2.data.sendspin

/** Protocol-derived stream/start classification. Decided by SendspinManager, not the engine. */
enum class ProtocolStartType {
    NEW_STREAM,
    CONTINUATION
}

/** Runtime correction mode. SYNC = multi-device beat sync. DIRECT = solo playback. */
enum class CorrectionMode {
    SYNC,
    DIRECT
}
