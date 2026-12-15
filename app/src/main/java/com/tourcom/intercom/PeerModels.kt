package com.tourcom.intercom

import java.net.InetAddress

object IntercomConstants {
    const val DISCOVERY_PORT = 45454
    const val AUDIO_PORT = 45455
    const val SAMPLE_RATE = 16000
    const val FRAME_SAMPLES = 320
    const val FRAME_BYTES = FRAME_SAMPLES * 2
    const val NODE_ID_LEN = 8
    const val DISCOVERY_INTERVAL_MS = 1500L
    const val PEER_TIMEOUT_MS = 6500L
    const val DISCOVERY_PREFIX = "TOURCOM|v1|"
}

data class PeerInfo(
    val nodeId: String,
    val name: String,
    val address: InetAddress,
    val lastSeenMs: Long,
    val lastSpeakingMs: Long = 0L
) {
    val isOnline: Boolean
        get() = (System.currentTimeMillis() - lastSeenMs) <= IntercomConstants.PEER_TIMEOUT_MS

    val isSpeaking: Boolean
        get() = (System.currentTimeMillis() - lastSpeakingMs) <= 450L
}

data class IntercomUiState(
    val isRunning: Boolean = false,
    val isMuted: Boolean = false,
    val isSpeakingLocal: Boolean = false,
    val isBluetoothActive: Boolean = false,
    val voxThreshold: Int = 600,
    val riderName: String = "Rider",
    val roomCode: String = "TOUR01",
    val statusText: String = "Siap bergabung",
    val peers: List<PeerInfo> = emptyList()
)
