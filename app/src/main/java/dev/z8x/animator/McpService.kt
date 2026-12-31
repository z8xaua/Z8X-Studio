package dev.z8x.animator

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.BindException
import java.util.concurrent.Executors

/** This process hosts one opt-in listener. A restart never enables it silently. */
class McpService : Service() {
    enum class State { OFF, STARTING, RUNNING }

    companion object {
        const val ENDPOINT = "http://127.0.0.1:8765/mcp"
        const val CHANNEL = "z8x_server"
        private const val STOP = "dev.z8x.animator.STOP"
        private const val NOTIFICATION = 8765
        private val worker = Executors.newSingleThreadExecutor()
        var state = State.OFF
            private set
        internal var onStateChange: ((State, String?) -> Unit)? = null
        // Main-thread only. Keep the latest committed snapshot through picker trips and rotation.
        private var pending: McpChange? = null
        private var observer: ((McpChange) -> Unit)? = null

        internal fun observe(callback: (McpChange) -> Unit) {
            observer = callback
            val update = pending ?: return
            pending = null
            callback(update)
        }

        internal fun detach(callback: (McpChange) -> Unit) {
            if (observer === callback) observer = null
        }

        private fun present(update: McpChange) {
            val callback = observer
            if (callback == null) pending = update else callback(update)
        }
    }

    private var server: McpServer? = null
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?) = null

    private fun report(next: State, error: String? = null) {
        state = next
        onStateChange?.invoke(next, error)
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Z8X server", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, McpService::class.java)
            .setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_server)
            .setContentTitle("Z8X • Local MCP server")
            .setContentText(ENDPOINT)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_stop), "Stop", stop).build())
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (server != null) return START_NOT_STICKY
        try {
            val notification = notification()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else startForeground(NOTIFICATION, notification)
            report(State.STARTING)
            val app = applicationContext
            val listener = McpServer(filesDir.resolve("library"), app::preset, version = BuildConfig.VERSION_NAME)
            listener.onSaved = { update -> main.post { present(update) } }
            server = listener
            worker.execute {
                val result = runCatching { listener.start() }
                main.post {
                    if (server !== listener) return@post
                    val problem = result.exceptionOrNull()
                    if (problem == null) report(State.RUNNING) else {
                        report(State.OFF, if (problem is BindException) "Port 8765 is already in use."
                            else "Could not start Z8X server. " + problem.message.orEmpty())
                        stopSelf()
                    }
                }
            }
        } catch (e: Exception) {
            report(State.OFF, "Could not enable Z8X server. " + e.message.orEmpty())
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val previous = server
        server = null
        if (previous != null) worker.execute { previous.close() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        report(State.OFF)
        super.onDestroy()
    }
}
