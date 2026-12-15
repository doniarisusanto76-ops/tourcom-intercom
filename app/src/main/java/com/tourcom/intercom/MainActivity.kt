package com.tourcom.intercom

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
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

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as IntercomService.LocalBinder
            intercomService = binder.getService()
            isBound = true
            observeServiceState()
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
                    "Belum ada rider lain terdeteksi.\nPastikan semua HP di Wi-Fi/Hotspot & Kode Room yang sama."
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
