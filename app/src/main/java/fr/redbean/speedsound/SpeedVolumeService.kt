package fr.redbean.speedsound

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.IntentCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SpeedVolumeService : Service() {

    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private lateinit var locationCallback: LocationCallback
    private lateinit var audioManager: AudioManager
    private lateinit var settings: SettingsRepository
    private val volumeMapper = VolumeMapper()
    // Tracks current volume fraction for smooth ramping (-1 = not yet initialised)
    private var currentVolumeFraction = -1f

    // ── Armed-mode spike state (Bluetooth-triggered GPS diagnostics) ──────────
    private var armedMode = false
    private var gpsRunning = false
    private var fixCount = 0
    private var lastFixTime = ""
    private var lastBtText = ""
    private var armedError: String? = null
    private val connectedBtAddresses = mutableSetOf<String>()
    private val handler = Handler(Looper.getMainLooper())
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        settings = SettingsRepository(this)
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        createNotificationChannel()

        locationCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val location = result.lastLocation ?: return
                if (armedMode) {
                    // Spike: only count fixes, never touch the volume
                    fixCount++
                    lastFixTime = timeFormat.format(Date())
                    updateArmedNotification()
                    return
                }
                // Use speed=0 when GPS has no speed (e.g. fresh fix) → applies min volume
                val speedKmh = if (location.hasSpeed()) location.speed * 3.6f else 0f
                applyVolume(speedKmh)
                broadcastStatus(speedKmh)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CLOSE) {
            stopSelf()
            return START_NOT_STICKY
        }
        val arming = intent?.action == ACTION_ARM_TEST
        val notification = if (arming) buildArmedNotification()
                           else buildNotification(getString(R.string.notif_starting))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        if (arming) {
            enterArmedMode()
            // Not sticky: a system restart would be a background start, which is what the spike is testing
            return START_NOT_STICKY
        }
        leaveArmedMode()
        startLocationUpdates()
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        leaveArmedMode()
        fusedLocationClient.removeLocationUpdates(locationCallback)
        volumeMapper.reset()
        currentVolumeFraction = -1f
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ── Location ──────────────────────────────────────────────────────────────

    private fun buildLocationRequest(): LocationRequest =
        LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, LOCATION_INTERVAL_MS)
            .setMinUpdateIntervalMillis(LOCATION_INTERVAL_MS / 2)
            .build()

    private fun startLocationUpdates() {
        try {
            fusedLocationClient.requestLocationUpdates(buildLocationRequest(), locationCallback, Looper.getMainLooper())
        } catch (e: SecurityException) {
            // Permission was revoked while service was running → stop gracefully
            stopSelf()
        }
    }

    // ── Armed mode (spike) ──────────────────────────────────────────────────────────────
    // Question under test: does GPS still deliver fixes when it is requested from a
    // service that was started while the app was visible, but triggered later by a
    // Bluetooth connection while the app is in the background?

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = IntentCompat.getParcelableExtra(
                intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java
            ) ?: return
            val address = device.address
            // Reading the name needs BLUETOOTH_CONNECT; fall back to the address
            val name = try { device.name } catch (e: SecurityException) { null } ?: address
            when (intent.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    connectedBtAddresses.add(address)
                    lastBtText = getString(R.string.bt_connected, name)
                    handler.removeCallbacks(stopGpsRunnable)
                    startArmedGps()
                }
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    connectedBtAddresses.remove(address)
                    lastBtText = getString(R.string.bt_disconnected, name)
                    if (connectedBtAddresses.isEmpty()) {
                        handler.postDelayed(stopGpsRunnable, BT_DISCONNECT_GRACE_MS)
                    }
                }
            }
            updateArmedNotification()
        }
    }

    private val stopGpsRunnable = Runnable {
        stopArmedGps()
        updateArmedNotification()
    }

    private fun enterArmedMode() {
        if (armedMode) return
        // Make sure the normal speed/volume loop is not running
        fusedLocationClient.removeLocationUpdates(locationCallback)
        volumeMapper.reset()
        currentVolumeFraction = -1f
        gpsRunning = false
        fixCount = 0
        lastFixTime = ""
        lastBtText = ""
        armedError = null
        connectedBtAddresses.clear()
        // System-only broadcasts: no export flag is specified for these
        registerReceiver(
            bluetoothReceiver,
            IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            }
        )
        armedMode = true
        isArmed = true
        updateArmedNotification()
    }

    private fun leaveArmedMode() {
        if (!armedMode) return
        handler.removeCallbacks(stopGpsRunnable)
        unregisterReceiver(bluetoothReceiver)
        stopArmedGps()
        armedMode = false
        isArmed = false
    }

    private fun startArmedGps() {
        if (gpsRunning) return
        try {
            fusedLocationClient.requestLocationUpdates(buildLocationRequest(), locationCallback, Looper.getMainLooper())
            gpsRunning = true
            armedError = null
        } catch (e: SecurityException) {
            armedError = e.message ?: "SecurityException"
        }
    }

    private fun stopArmedGps() {
        if (!gpsRunning) return
        fusedLocationClient.removeLocationUpdates(locationCallback)
        gpsRunning = false
    }

    private fun armedStatusText(): String {
        armedError?.let { return getString(R.string.notif_armed_error, it) }
        val gps = getString(if (gpsRunning) R.string.notif_armed_gps_on else R.string.notif_armed_gps_off)
        val last = if (lastFixTime.isEmpty()) getString(R.string.notif_armed_never) else lastFixTime
        val bt = if (lastBtText.isEmpty()) getString(R.string.notif_armed_no_device) else lastBtText
        return getString(R.string.notif_armed_status, gps, fixCount, last, bt)
    }

    private fun buildArmedNotification(): Notification = buildNotification(armedStatusText(), armed = true)

    private fun updateArmedNotification() {
        notificationManager.notify(NOTIFICATION_ID, buildArmedNotification())
    }

    // ── Volume ────────────────────────────────────────────────────────────────

    private fun applyVolume(speedKmh: Float) {
        val maxIndex = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val targetFraction = volumeMapper.computeVolume(speedKmh, settings)

        // Initialise from actual device volume on the first call so there's no jump
        if (currentVolumeFraction < 0f) {
            currentVolumeFraction =
                if (maxIndex > 0) audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxIndex
                else targetFraction
        }

        // Smooth ramp: rise instantly when accelerating, fade smoothly when slowing down
        currentVolumeFraction = when {
            targetFraction > currentVolumeFraction + MAX_VOLUME_STEP_UP   -> currentVolumeFraction + MAX_VOLUME_STEP_UP
            targetFraction < currentVolumeFraction - MAX_VOLUME_STEP_DOWN -> currentVolumeFraction - MAX_VOLUME_STEP_DOWN
            else -> targetFraction
        }

        val targetIndex = (currentVolumeFraction * maxIndex).toInt().coerceIn(0, maxIndex)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetIndex, 0 /* no UI flash */)
    }

    // ── Broadcast to UI ───────────────────────────────────────────────────────

    private fun broadcastStatus(speedKmh: Float) {
        val currentVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val volPercent = if (maxVol > 0) currentVol * 100 / maxVol else 0

        sendBroadcast(Intent(ACTION_STATUS_UPDATE).apply {
            putExtra(EXTRA_SPEED_KMH, speedKmh)
            putExtra(EXTRA_VOLUME_PERCENT, volPercent)
        })
        updateNotification(speedKmh, volPercent)
    }

    // ── Notification ──────────────────────────────────────────────────────────

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "SpeedSound",
            NotificationManager.IMPORTANCE_LOW
        ).apply { description = getString(R.string.notif_channel_desc) }
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String, armed: Boolean = false): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(if (armed) R.string.notif_armed_title else R.string.notif_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
        if (armed) {
            // "Close" action: full stop of the service
            val closeIntent = PendingIntent.getService(
                this, 1,
                Intent(this, SpeedVolumeService::class.java).setAction(ACTION_CLOSE),
                PendingIntent.FLAG_IMMUTABLE
            )
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .addAction(0, getString(R.string.notif_close), closeIntent)
        }
        return builder.build()
    }

    private fun updateNotification(speedKmh: Float, volPercent: Int) {
        val text = getString(R.string.notif_status, speedKmh, volPercent)
        notificationManager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private val notificationManager: NotificationManager
        get() = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

    // ── Constants ─────────────────────────────────────────────────────────────

    companion object {
        const val ACTION_STATUS_UPDATE = "com.speedsound.STATUS_UPDATE"
        const val EXTRA_SPEED_KMH = "speed_kmh"
        const val EXTRA_VOLUME_PERCENT = "volume_percent"

        // Armed-mode spike: start in armed mode / stop completely
        const val ACTION_ARM_TEST = "fr.redbean.speedsound.ARM_TEST"
        const val ACTION_CLOSE = "fr.redbean.speedsound.CLOSE"

        // True while the service is running in armed mode (read by MainActivity to sync its switch)
        @Volatile
        var isArmed = false
            private set

        private const val CHANNEL_ID = "speedsound_channel"
        private const val NOTIFICATION_ID = 1
        private const val LOCATION_INTERVAL_MS = 500L
        // Armed mode: wait this long after the last Bluetooth disconnect before stopping GPS
        private const val BT_DISCONNECT_GRACE_MS = 5000L
        // Asymmetric ramp: volume rises quickly when accelerating, fades smoothly when slowing down
        private const val MAX_VOLUME_STEP_UP   = 1.00f  // no cap → instant increase
        private const val MAX_VOLUME_STEP_DOWN = 0.04f  // ~4% per 500ms → ~12s to fade full range
    }
}
