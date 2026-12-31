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
import java.io.File
import java.net.BindException
import kotlin.concurrent.thread
import java.util.concurrent.Executors

/** This process hosts one opt-in listener. A restart never enables it silently. */
class McpService : Service() {
    enum class State { OFF, STARTING, RUNNING }

    companion object {
        const val ENDPOINT = "http://127.0.0.1:8765/mcp"
        const val PUBLIC = "dev.z8x.animator.PUBLIC"
        internal var tunnel: QuickTunnel? = null
            private set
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
            .setContentTitle(if (tunnel == null) "Z8X • Local MCP server" else "Z8X • Public MCP server")
            .setContentText(if (tunnel == null) ENDPOINT else "Cloudflare Quick Tunnel • Bearer token required")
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
            val session = if (intent.action == PUBLIC) QuickTunnel() else null
            tunnel = session
            val notification = notification()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else startForeground(NOTIFICATION, notification)
            report(State.STARTING)
            val app = applicationContext
            val listener = McpServer(filesDir.resolve("library"), app::preset, version = BuildConfig.VERSION_NAME, tunnel = session)
            listener.onSaved = { update -> main.post { present(update) } }
            server = listener
            worker.execute {
                val result = runCatching { listener.start() }
                main.post {
                    if (server !== listener) return@post
                    val problem = result.exceptionOrNull()
                    if (problem == null) {
                        if (session == null) report(State.RUNNING) else launchTunnel(session)
                    } else {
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

    private fun launchTunnel(session: QuickTunnel) {
        val binary = File(applicationInfo.nativeLibraryDir, "libcloudflared.so")
        val home = filesDir
        main.postDelayed({
            if (tunnel === session && state == State.STARTING) {
                report(State.OFF, "Cloudflare did not return a URL. Check your connection and try again.")
                stopSelf()
            }
        }, 45_000)
        thread(name = "Z8X cloudflared", isDaemon = true) {
            try {
                val process = session.start(binary, home) ?: return@thread
                process.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (session.readAddress(line)) main.post {
                            if (tunnel === session && state == State.STARTING) report(State.RUNNING)
                        }
                    }
                }
            } catch (_: Exception) {
                // Never forward process output to logs or the UI.
            } finally {
                session.stop()
                main.post {
                    if (tunnel === session && state != State.OFF) {
                        report(State.OFF, "Cloudflare tunnel closed. Start a new tunnel to reconnect.")
                        stopSelf()
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        val session = tunnel
        tunnel = null
        val previous = server
        server = null
        if (previous != null) worker.execute { session?.stop(); previous.close() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        report(State.OFF)
        super.onDestroy()
    }
}
