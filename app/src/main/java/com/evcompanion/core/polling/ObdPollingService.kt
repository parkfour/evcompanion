package com.evcompanion.core.polling

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.evcompanion.App
import com.evcompanion.core.debug.DebugFileLogger
import com.evcompanion.core.obd.ObdConnectionState
import com.evcompanion.core.obd.ReplayObdTransport
import com.evcompanion.phone.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Foreground service that keeps the process (and the Bluetooth connection [PollingEngine]
 * owns) alive while connected to an OBD adapter. All actual connect/poll/decode logic lives in
 * [PollingEngine] - this class only owns the required foreground notification and forwards
 * connect/disconnect calls to it.
 */
class ObdPollingService : Service() {

    private val serviceJob = Job()
    private val serviceScope = CoroutineScope(Dispatchers.Main + serviceJob)
    private val container get() = (application as App).container
    private var notificationJob: Job? = null
    private var waitForCarJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                val keys = intent.getStringArrayListExtra(EXTRA_ADAPTER_KEYS).orEmpty()
                if (keys.isEmpty()) return START_NOT_STICKY
                try {
                    startForegroundWithNotification()
                } catch (e: SecurityException) {
                    DebugFileLogger.e(TAG, "SecurityException starting foreground service: ${e.message}")
                    stopSelf()
                    return START_NOT_STICKY
                }
                container.pollingEngine.connectAsync(keys)
                waitForCarJob?.cancel()
                waitForCarJob = if (intent.getBooleanExtra(EXTRA_WAIT_FOR_CAR, false)) stopUnlessInCar() else null
                // Automatic starts never get here while paused, so this one was asked for.
                serviceScope.launch { container.adapterGarage.setPaused(false) }
                // A replay feeds recorded sensor packets itself - live sensors would clash with them.
                val sensorHub = container.sensorHub
                if (keys.first().startsWith(ReplayObdTransport.ADDRESS_PREFIX)) sensorHub.stop() else sensorHub.start()
            }
            ACTION_DISCONNECT -> {
                waitForCarJob?.cancel()
                serviceScope.launch {
                    if (intent.getBooleanExtra(EXTRA_PAUSE, true)) container.adapterGarage.setPaused(true)
                    shutDown()
                }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun shutDown() {
        notificationJob?.cancel()
        runCatching { container.pollingEngine.disconnect() }
        container.adapterGarage.sessionEnded()
        container.sensorHub.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Started on a hunch (a hands-free device linked): stop again if neither car nor adapter shows up. */
    private fun stopUnlessInCar() = serviceScope.launch {
        delay(WAIT_FOR_CAR_MILLIS)
        val engine = container.pollingEngine
        if (engine.carConnected || engine.connectionState.value is ObdConnectionState.Connected) return@launch
        DebugFileLogger.i(TAG, "No Android Auto and no adapter - stopping until the car is back")
        shutDown()
    }

    override fun onDestroy() {
        serviceJob.cancel()
        super.onDestroy()
    }

    private fun startForegroundWithNotification() {
        // minSdk is 26 (O), so notification channels always exist - no version check needed.
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "OBD connection", NotificationManager.IMPORTANCE_LOW)
        )

        val notification = buildNotification(container.pollingEngine.connectionState.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        notificationJob?.cancel()
        notificationJob = serviceScope.launch {
            container.pollingEngine.connectionState
                .distinctUntilChanged { a, b -> statusText(a) == statusText(b) }
                .collect { manager.notify(NOTIFICATION_ID, buildNotification(it)) }
        }
    }

    private fun buildNotification(state: ObdConnectionState): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Car Companion")
            .setContentText(statusText(state))
            .setOnlyAlertOnce(true)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "ObdPollingService"
        private const val CHANNEL_ID = "obd_connection"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_CONNECT = "com.evcompanion.action.CONNECT"
        private const val ACTION_DISCONNECT = "com.evcompanion.action.DISCONNECT"
        private const val EXTRA_ADAPTER_KEYS = "adapter_keys"
        private const val EXTRA_WAIT_FOR_CAR = "wait_for_car"
        private const val EXTRA_PAUSE = "pause"
        private const val WAIT_FOR_CAR_MILLIS = 2 * 60_000L

        private fun statusText(state: ObdConnectionState): String = when (state) {
            ObdConnectionState.Connected -> "Connected to OBD adapter"
            ObdConnectionState.Connecting, ObdConnectionState.Initializing -> "Connecting to OBD adapter"
            ObdConnectionState.Disconnected -> "Looking for OBD adapter"
            is ObdConnectionState.Error -> "OBD adapter not responding"
        }

        fun hasBluetoothPermission(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_CONNECT
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
        }

        /** [adapterKeys]: tried in turn, see [PollingEngine.connectAsync]. [waitForCar]: stop again after a couple of minutes unless Android Auto or the adapter turns up. */
        fun start(context: Context, adapterKeys: List<String>, waitForCar: Boolean = false) {
            if (!hasBluetoothPermission(context)) {
                DebugFileLogger.w(TAG, "Cannot start ObdPollingService: BLUETOOTH_CONNECT permission not granted yet")
                return
            }
            val intent = Intent(context, ObdPollingService::class.java)
                .setAction(ACTION_CONNECT)
                .putStringArrayListExtra(EXTRA_ADAPTER_KEYS, ArrayList(adapterKeys))
                .putExtra(EXTRA_WAIT_FOR_CAR, waitForCar)
            // The process can now be started by a background bind (EvTelemetryBroadcastService),
            // where Android 12+ refuses foreground-service starts - log instead of crashing.
            try {
                context.startForegroundService(intent)
            } catch (e: IllegalStateException) {
                DebugFileLogger.w(TAG, "Cannot start ObdPollingService from background: ${e.message}")
            }
        }

        /** [pause]: also no automatic reconnecting until the user connects again. */
        fun stop(context: Context, pause: Boolean = true) {
            val intent = Intent(context, ObdPollingService::class.java).setAction(ACTION_DISCONNECT).putExtra(EXTRA_PAUSE, pause)
            context.startService(intent)
        }
    }
}
