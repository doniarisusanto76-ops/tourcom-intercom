package com.tourcom.intercom

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.tourcom.intercom.databinding.ActivityMainBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val uiScope = MainScope()
    private var collectJob: Job? = null

    private var intercomService: IntercomService? = null
    private var isBound = false
    private var pendingAutoJoin = false
    private var wifiNetworkCallback: ConnectivityManager.NetworkCallback? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true || hasMicPermission()
        if (micGranted) {
            startIntercomFromUi()
        } else {
            Toast.makeText(this, "Izin mikrofon wajib diaktifkan untuk intercom", Toast.LENGTH_LONG).show()
        }
    }

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents
        if (!raw.isNullOrBlank()) {
            handleJoinPayload(raw, autoStart = true)
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as IntercomService.LocalBinder
            intercomService = binder.getService()
            isBound = true
            observeServiceState()
            if (pendingAutoJoin) {
                pendingAutoJoin = false
                ensurePermissionsAndStart()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isBound = false
            intercomService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val prefs = getSharedPreferences("tourcom_prefs", Context.MODE_PRIVATE)
        binding.etRiderName.setText(prefs.getString("rider_name", "Rider"))
        binding.etRoomCode.setText(prefs.getString("room_code", "TOUR01"))
        val savedVox = prefs.getInt("vox_threshold", 600)
        binding.seekVox.progress = savedVox
        binding.tvVoxLabel.text = "Filter Angin / VOX Threshold: $savedVox"

        binding.btnConnect.setOnClickListener {
            val svc = intercomService
            if (svc != null && svc.uiState.value.isRunning) {
                svc.stopIntercom()
            } else {
                ensurePermissionsAndStart()
            }
        }

        binding.btnMute.setOnClickListener {
            intercomService?.toggleMute()
        }

        binding.btnScanQr.setOnClickListener {
            val options = ScanOptions().apply {
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("Arahkan kamera ke QR Grup TourCom")
                setBeepEnabled(true)
                setOrientationLocked(true)
            }
            qrScanLauncher.launch(options)
        }

        binding.btnShareGroup.setOnClickListener {
            showShareGroupDialog()
        }

        binding.seekVox.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val threshold = progress.coerceAtLeast(100)
                binding.tvVoxLabel.text = "Filter Angin / VOX Threshold: $threshold"
                intercomService?.setVoxThreshold(threshold)
                prefs.edit().putInt("vox_threshold", threshold).apply()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        intent?.data?.let { uri ->
            handleJoinPayload(uri.toString(), autoStart = true)
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.data?.let { uri ->
            handleJoinPayload(uri.toString(), autoStart = true)
        }
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, IntercomService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        collectJob?.cancel()
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun showShareGroupDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_share_group, null)
        val etSsid = dialogView.findViewById<EditText>(R.id.etWifiSsid)
        val etPass = dialogView.findViewById<EditText>(R.id.etWifiPass)
        val btnGen = dialogView.findViewById<Button>(R.id.btnGenerateQr)
        val ivQr = dialogView.findViewById<ImageView>(R.id.ivQrCode)
        val tvLink = dialogView.findViewById<TextView>(R.id.tvShareLink)
        val btnCopy = dialogView.findViewById<Button>(R.id.btnCopyLink)
        val btnShare = dialogView.findViewById<Button>(R.id.btnShareIntent)

        val prefs = getSharedPreferences("tourcom_prefs", Context.MODE_PRIVATE)
        etSsid.setText(prefs.getString("last_ssid", ""))
        etPass.setText(prefs.getString("last_pass", ""))

        fun refreshQrAndLink(): String {
            val room = binding.etRoomCode.text?.toString()?.trim()?.uppercase().orEmpty().ifEmpty { "TOUR01" }
            val ssid = etSsid.text.toString().trim()
            val pass = etPass.text.toString().trim()

            prefs.edit()
                .putString("last_ssid", ssid)
                .putString("last_pass", pass)
                .apply()

            val uriBuilder = Uri.Builder()
                .scheme("tourcom")
                .authority("join")
                .appendQueryParameter("room", room)
            if (ssid.isNotEmpty()) {
                uriBuilder.appendQueryParameter("ssid", ssid)
                if (pass.isNotEmpty()) {
                    uriBuilder.appendQueryParameter("pass", pass)
                }
            }
            val link = uriBuilder.build().toString()
            tvLink.text = link
            try {
                val bitmap = BarcodeEncoder().encodeBitmap(link, BarcodeFormat.QR_CODE, 600, 600)
                ivQr.setImageBitmap(bitmap)
            } catch (_: Exception) {}
            return link
        }

        var currentLink = refreshQrAndLink()

        btnGen.setOnClickListener {
            currentLink = refreshQrAndLink()
        }

        btnCopy.setOnClickListener {
            currentLink = refreshQrAndLink()
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("TourCom Group Link", currentLink))
            Toast.makeText(this, "Link grup disalin!", Toast.LENGTH_SHORT).show()
        }

        btnShare.setOnClickListener {
            currentLink = refreshQrAndLink()
            val room = binding.etRoomCode.text?.toString()?.trim()?.uppercase().orEmpty().ifEmpty { "TOUR01" }
            val shareText = "Gabung Intercom Touring TourCom!\nKode Grup: $room\nKlik link ini di HP (jika sudah install TourCom):\n$currentLink"
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, shareText)
            }
            startActivity(Intent.createChooser(sendIntent, "Bagikan Undangan Grup"))
        }

        AlertDialog.Builder(this)
            .setView(dialogView)
            .setPositiveButton("Tutup", null)
            .show()
    }

    private fun handleJoinPayload(raw: String, autoStart: Boolean) {
        val trimmed = raw.trim()
        var roomCode = ""
        var ssid = ""
        var pass = ""

        if (trimmed.startsWith("tourcom://", ignoreCase = true)) {
            val uri = Uri.parse(trimmed)
            roomCode = uri.getQueryParameter("room")?.trim()?.uppercase().orEmpty()
            ssid = uri.getQueryParameter("ssid")?.trim().orEmpty()
            pass = uri.getQueryParameter("pass")?.trim().orEmpty()
        } else {
            roomCode = trimmed.uppercase().take(12)
        }

        if (roomCode.isNotEmpty()) {
            binding.etRoomCode.setText(roomCode)
            Toast.makeText(this, "Grup ditemukan: $roomCode", Toast.LENGTH_SHORT).show()
        }

        if (ssid.isNotEmpty()) {
            connectToWifiIfPossible(ssid, pass)
        }

        if (autoStart && roomCode.isNotEmpty()) {
            if (isBound && intercomService != null) {
                if (intercomService?.uiState?.value?.isRunning == true) {
                    intercomService?.stopIntercom()
                }
                ensurePermissionsAndStart()
            } else {
                pendingAutoJoin = true
            }
        }
    }

    private fun connectToWifiIfPossible(ssid: String, pass: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val specBuilder = WifiNetworkSpecifier.Builder().setSsid(ssid)
                if (pass.isNotEmpty()) {
                    specBuilder.setWpa2Passphrase(pass)
                }
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(specBuilder.build())
                    .build()

                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                wifiNetworkCallback?.let {
                    try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {}
                }
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        cm.bindProcessToNetwork(network)
                        runOnUiThread {
                            Toast.makeText(this@MainActivity, "Tersambung ke Wi-Fi $ssid", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                wifiNetworkCallback = cb
                cm.requestNetwork(request, cb)
            } catch (_: Exception) {
                Toast.makeText(this, "Hubungkan manual ke Wi-Fi: $ssid", Toast.LENGTH_LONG).show()
            }
        } else {
            Toast.makeText(this, "Hubungkan manual ke Wi-Fi: $ssid", Toast.LENGTH_LONG).show()
        }
    }

    private fun ensurePermissionsAndStart() {
        val needed = mutableListOf<String>()
        if (!hasMicPermission()) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (needed.isEmpty()) {
            startIntercomFromUi()
        } else {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun startIntercomFromUi() {
        val riderName = binding.etRiderName.text?.toString()?.trim().orEmpty().ifEmpty { "Rider" }
        val roomCode = binding.etRoomCode.text?.toString()?.trim()?.uppercase().orEmpty().ifEmpty { "TOUR01" }
        val vox = binding.seekVox.progress.coerceAtLeast(100)

        getSharedPreferences("tourcom_prefs", Context.MODE_PRIVATE).edit()
            .putString("rider_name", riderName)
            .putString("room_code", roomCode)
            .apply()

        val intent = Intent(this, IntercomService::class.java)
        ContextCompat.startForegroundService(this, intent)
        intercomService?.startIntercom(riderName, roomCode, vox)
    }

    private fun observeServiceState() {
        val svc = intercomService ?: return
        collectJob?.cancel()
        collectJob = uiScope.launch {
            svc.uiState.collectLatest { state ->
                binding.tvStatus.text = state.statusText
                binding.tvBtStatus.text = if (state.isBluetoothActive) {
                    "Audio: Bluetooth Helm / Headset Aktif"
                } else {
                    "Audio: Speaker / Headset Kabel"
                }

                binding.etRiderName.isEnabled = !state.isRunning
                binding.etRoomCode.isEnabled = !state.isRunning

                if (state.isRunning) {
                    binding.btnConnect.text = "PUTUSKAN INTERCOM"
                    binding.btnConnect.setBackgroundColor(0xFFC62828.toInt())
                    binding.btnMute.isEnabled = true
                    when {
                        state.isMuted -> {
                            binding.btnMute.text = "MIC DI-MUTE (TAP UNTUK BUKA)"
                            binding.btnMute.setBackgroundColor(0xFF424242.toInt())
                        }
                        state.isSpeakingLocal -> {
                            binding.btnMute.text = "SEDANG BICARA..."
                            binding.btnMute.setBackgroundColor(0xFFEF6C00.toInt())
                        }
                        else -> {
                            binding.btnMute.text = "MIC AKTIF (ALWAYS-ON)"
                            binding.btnMute.setBackgroundColor(0xFF2E7D32.toInt())
                        }
                    }
                } else {
                    binding.btnConnect.text = "GABUNG INTERCOM"
                    binding.btnConnect.setBackgroundColor(0xFFFF6D00.toInt())
                    binding.btnMute.isEnabled = false
                    binding.btnMute.text = "MIC AKTIF (ALWAYS-ON)"
                    binding.btnMute.setBackgroundColor(0xFF2E7D32.toInt())
                }

                binding.tvPeers.text = if (state.peers.isEmpty()) {
                    "Belum ada rider lain terdeteksi.\nPastikan semua HP di Wi-Fi/Hotspot & Kode Grup yang sama."
                } else {
                    state.peers.joinToString("\n") { peer ->
                        val icon = when {
                            !peer.isOnline -> "[Jauh / Putus]"
                            peer.isSpeaking -> "[Bicara]"
                            else -> "[Aktif]"
                        }
                        "• ${peer.name}  $icon"
                    }
                }
            }
        }
    }
}
