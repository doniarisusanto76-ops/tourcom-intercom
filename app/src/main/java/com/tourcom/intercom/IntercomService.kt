package com.tourcom.intercom

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

class IntercomService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): IntercomService = this@IntercomService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _uiState = MutableStateFlow(IntercomUiState())
    val uiState: StateFlow<IntercomUiState> = _uiState.asStateFlow()

    private val nodeId: String = UUID.randomUUID().toString().replace("-", "").take(IntercomConstants.NODE_ID_LEN)
    private val peersMap = ConcurrentHashMap<String, PeerInfo>()
    private val audioTracks = ConcurrentHashMap<String, AudioTrack>()

    private var discoverySocket: DatagramSocket? = null
    private var audioSocket: DatagramSocket? = null
    private var audioRecord: AudioRecord? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var echoCanceler: AcousticEchoCanceler? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var runJob: Job? = null

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopIntercom()
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    fun startIntercom(riderName: String, roomCode: String, voxThreshold: Int) {
        if (_uiState.value.isRunning) return

        val cleanName = riderName.trim().ifEmpty { "Rider" }.take(16).replace("|", "")
        val cleanRoom = roomCode.trim().uppercase().ifEmpty { "TOUR01" }.take(12).replace("|", "")

        createNotificationChannel()
        val notification = buildNotification("Terhubung ke $cleanRoom ($cleanName)")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        acquireLocks()
        configureAudioRouting(true)

        _uiState.update {
            it.copy(
                isRunning = true,
                isMuted = false,
                riderName = cleanName,
                roomCode = cleanRoom,
                voxThreshold = voxThreshold,
                statusText = "Aktif di Room $cleanRoom • Mencari rider..."
            )
        }

        runJob = serviceScope.launch {
            launch { runDiscoverySender(cleanName, cleanRoom) }
            launch { runDiscoveryReceiver(cleanRoom) }
            launch { runAudioReceiver() }
            launch { runAudioSender() }
            launch { runPeerMonitor(cleanRoom) }
        }
    }

    fun stopIntercom() {
        runJob?.cancel()
        runJob = null

        try { discoverySocket?.close() } catch (_: Exception) {}
        try { audioSocket?.close() } catch (_: Exception) {}
        discoverySocket = null
        audioSocket = null

        try { noiseSuppressor?.release() } catch (_: Exception) {}
        try { echoCanceler?.release() } catch (_: Exception) {}
        noiseSuppressor = null
        echoCanceler = null

        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null

        audioTracks.values.forEach { track ->
            try {
                track.stop()
                track.release()
            } catch (_: Exception) {}
        }
        audioTracks.clear()
        peersMap.clear()

        configureAudioRouting(false)
        releaseLocks()

        _uiState.update {
            it.copy(
                isRunning = false,
                isSpeakingLocal = false,
                isBluetoothActive = false,
                statusText = "Terputus",
                peers = emptyList()
            )
        }

        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    fun toggleMute() {
        _uiState.update { state ->
            val nextMute = !state.isMuted
            state.copy(isMuted = nextMute, isSpeakingLocal = if (nextMute) false else state.isSpeakingLocal)
        }
    }

    fun setVoxThreshold(threshold: Int) {
        _uiState.update { it.copy(voxThreshold = threshold) }
    }

    private suspend fun runDiscoverySender(riderName: String, roomCode: String) {
        val payload = "${IntercomConstants.DISCOVERY_PREFIX}$nodeId|$roomCode|$riderName".toByteArray(Charsets.UTF_8)
        while (serviceScope.isActive && _uiState.value.isRunning) {
            try {
                val sock = discoverySocket ?: DatagramSocket().apply { broadcast = true }.also { discoverySocket = it }
                val targets = getBroadcastAddresses()
                for (addr in targets) {
                    try {
                        sock.send(DatagramPacket(payload, payload.size, addr, IntercomConstants.DISCOVERY_PORT))
                    } catch (_: Exception) {}
                }
            } catch (_: Exception) {}
            delay(IntercomConstants.DISCOVERY_INTERVAL_MS)
        }
    }

    private suspend fun runDiscoveryReceiver(roomCode: String) {
        try {
            val sock = DatagramSocket(IntercomConstants.DISCOVERY_PORT).apply {
                broadcast = true
                reuseAddress = true
            }
            discoverySocket = sock
            val buf = ByteArray(512)
            while (serviceScope.isActive && _uiState.value.isRunning) {
                val pkt = DatagramPacket(buf, buf.size)
                sock.receive(pkt)
                val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                if (!msg.startsWith(IntercomConstants.DISCOVERY_PREFIX)) continue

                val parts = msg.removePrefix(IntercomConstants.DISCOVERY_PREFIX).split("|")
                if (parts.size < 3) continue
                val remoteId = parts[0]
                val remoteRoom = parts[1]
                val remoteName = parts[2]

                if (remoteId == nodeId || remoteRoom != roomCode) continue

                val existing = peersMap[remoteId]
                peersMap[remoteId] = PeerInfo(
                    nodeId = remoteId,
                    name = remoteName,
                    address = pkt.address,
                    lastSeenMs = System.currentTimeMillis(),
                    lastSpeakingMs = existing?.lastSpeakingMs ?: 0L
                )
            }
        } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission")
    private suspend fun runAudioSender() {
        val minBuf = AudioRecord.getMinBufferSize(
            IntercomConstants.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(IntercomConstants.FRAME_BYTES * 4)

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            IntercomConstants.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf
        )

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            _uiState.update { it.copy(statusText = "Gagal akses mikrofon") }
            return
        }

        if (NoiseSuppressor.isAvailable()) {
            noiseSuppressor = NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
        }
        if (AcousticEchoCanceler.isAvailable()) {
            echoCanceler = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
        }

        audioRecord = recorder
        recorder.startRecording()

        val sendSock = DatagramSocket()
        val idBytes = nodeId.toByteArray(Charsets.UTF_8)
        val pcmBuf = ByteArray(IntercomConstants.FRAME_BYTES)
        val packetBuf = ByteArray(IntercomConstants.NODE_ID_LEN + IntercomConstants.FRAME_BYTES)
        System.arraycopy(idBytes, 0, packetBuf, 0, IntercomConstants.NODE_ID_LEN)

        var hangCounter = 0

        try {
            while (serviceScope.isActive && _uiState.value.isRunning) {
                val readBytes = recorder.read(pcmBuf, 0, pcmBuf.size)
                if (readBytes <= 0) continue

                val state = _uiState.value
                if (state.isMuted) {
                    if (state.isSpeakingLocal) _uiState.update { it.copy(isSpeakingLocal = false) }
                    continue
                }

                val peak = computePeakAmplitude(pcmBuf, readBytes)
                val speakingNow = if (peak >= state.voxThreshold) {
                    hangCounter = 12
                    true
                } else if (hangCounter > 0) {
                    hangCounter--
                    true
                } else {
                    false
                }

                if (speakingNow != state.isSpeakingLocal) {
                    _uiState.update { it.copy(isSpeakingLocal = speakingNow) }
                }

                if (!speakingNow) continue

                System.arraycopy(pcmBuf, 0, packetBuf, IntercomConstants.NODE_ID_LEN, readBytes)
                val totalLen = IntercomConstants.NODE_ID_LEN + readBytes
                val now = System.currentTimeMillis()

                for (peer in peersMap.values) {
                    if ((now - peer.lastSeenMs) <= IntercomConstants.PEER_TIMEOUT_MS) {
                        try {
                            sendSock.send(
                                DatagramPacket(packetBuf, totalLen, peer.address, IntercomConstants.AUDIO_PORT)
                            )
                        } catch (_: Exception) {}
                    }
                }
            }
        } finally {
            try { sendSock.close() } catch (_: Exception) {}
        }
    }

    private suspend fun runAudioReceiver() {
        try {
            val sock = DatagramSocket(IntercomConstants.AUDIO_PORT).apply { reuseAddress = true }
            audioSocket = sock
            val buf = ByteArray(IntercomConstants.NODE_ID_LEN + IntercomConstants.FRAME_BYTES + 128)

            while (serviceScope.isActive && _uiState.value.isRunning) {
                val pkt = DatagramPacket(buf, buf.size)
                sock.receive(pkt)
                if (pkt.length <= IntercomConstants.NODE_ID_LEN) continue

                val senderId = String(pkt.data, 0, IntercomConstants.NODE_ID_LEN, Charsets.UTF_8)
                if (senderId == nodeId) continue

                peersMap[senderId]?.let { existing ->
                    peersMap[senderId] = existing.copy(
                        lastSeenMs = System.currentTimeMillis(),
                        lastSpeakingMs = System.currentTimeMillis()
                    )
                }

                val track = audioTracks.getOrPut(senderId) { createPeerAudioTrack() }
                val audioLen = pkt.length - IntercomConstants.NODE_ID_LEN
                track.write(pkt.data, IntercomConstants.NODE_ID_LEN, audioLen)
            }
        } catch (_: Exception) {}
    }

    private suspend fun runPeerMonitor(roomCode: String) {
        while (serviceScope.isActive && _uiState.value.isRunning) {
            val list = peersMap.values.sortedBy { it.name }
            val onlineCount = list.count { it.isOnline }
            val status = if (onlineCount == 0) {
                "Room $roomCode • Menunggu rider lain..."
            } else {
                "Room $roomCode • $onlineCount rider terhubung"
            }

            _uiState.update {
                it.copy(
                    statusText = status,
                    peers = list
                )
            }
            delay(500L)
        }
    }

    private fun createPeerAudioTrack(): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(
            IntercomConstants.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(IntercomConstants.FRAME_BYTES * 4)

        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(IntercomConstants.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .apply { play() }
    }

    private fun computePeakAmplitude(buf: ByteArray, length: Int): Int {
        var maxAmp = 0
        var i = 0
        while (i + 1 < length) {
            val sample = (buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)
            val absVal = abs(sample)
            if (absVal > maxAmp) maxAmp = absVal
            i += 2
        }
        return maxAmp
    }

    private fun getBroadcastAddresses(): List<InetAddress> {
        val result = linkedSetOf<InetAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (iface.isLoopback || !iface.isUp) continue
                for (ifaceAddr in iface.interfaceAddresses) {
                    ifaceAddr.broadcast?.let { result.add(it) }
                }
            }
        } catch (_: Exception) {}
        try {
            result.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {}
        return result.toList()
    }

    @Suppress("DEPRECATION")
    private fun configureAudioRouting(enable: Boolean) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (enable) {
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            var btConnected = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val btDevice = am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                if (btDevice != null) {
                    btConnected = am.setCommunicationDevice(btDevice)
                }
            } else {
                am.startBluetoothSco()
                am.isBluetoothScoOn = true
                btConnected = am.isBluetoothScoOn
            }
            _uiState.update { it.copy(isBluetoothActive = btConnected) }
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            } else {
                am.stopBluetoothSco()
                am.isBluetoothScoOn = false
            }
            am.mode = AudioManager.MODE_NORMAL
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TourCom::IntercomWakeLock").apply {
            acquire(6 * 60 * 60 * 1000L)
        }

        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "TourCom::WifiLock").apply {
            acquire()
        }
    }

    private fun releaseLocks() {
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        try { wifiLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wakeLock = null
        wifiLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "TourCom Intercom",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingOpen = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, IntercomService::class.java).apply { action = ACTION_STOP }
        val pendingStop = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("TourCom Aktif")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingOpen)
            .addAction(android.R.drawable.ic_media_pause, "Keluar", pendingStop)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        stopIntercom()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "tourcom_intercom_channel"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "com.tourcom.intercom.STOP"
    }
}
