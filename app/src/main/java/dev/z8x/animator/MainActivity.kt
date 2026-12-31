package dev.z8x.animator

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.os.PersistableBundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.Toast
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

class MainActivity : Activity() {
    private lateinit var documents: Documents
    private lateinit var editor: Editor
    private lateinit var avatars: AvatarController
    private lateinit var props: PropController
    private var started = false
    private var pickerResult: Pair<Int, Uri?>? = null
    private val receive: (McpChange) -> Unit = {
        props.close()
        editor.receive(it)
    }
    private lateinit var updater: Updater
    private var resumed = false
    private var serverDialog: AlertDialog? = null
    private val serverIntent get() = Intent(this, McpService::class.java)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        documents = Documents(this, savedInstanceState, ::message)
        updater = Updater(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = FrameLayout(this)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        root.addView(ProgressBar(this), FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        setContentView(root)
        documents.restore { clip ->
            editor = Editor(this, clip, documents::autosave, documents::checkpoint, ::menu, ::export, ::switchRig)
            avatars = AvatarController(this, editor::setAvatar, ::message)
            avatars.restoreState(savedInstanceState)
            props = PropController(this, editor::previewProp, editor::attachProp, ::message)
            root.removeAllViews()
            root.addView(editor.view)
            avatars.restore()
            props.restore(editor::loadProp)
            if (started) McpService.observe(receive)
            pickerResult?.let { deliverResult(it.first, it.second) }
            pickerResult = null
            if (resumed) editor.onResume()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        documents.saveState(outState)
        if (::avatars.isInitialized) avatars.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (::editor.isInitialized) editor.onResume()
        updater.onResume()
    }

    override fun onPause() {
        resumed = false
        updater.onPause()
        if (::editor.isInitialized) editor.onPause()
        super.onPause()
    }

    override fun onStart() {
        super.onStart()
        started = true
        if (::editor.isInitialized) McpService.observe(receive)
        McpService.onStateChange = { _, error ->
            updateServerDialog()
            if (error != null) message(error)
        }
        updateServerDialog()
    }

    override fun onStop() {
        started = false
        McpService.detach(receive)
        McpService.onStateChange = null
        super.onStop()
    }

    override fun onDestroy() {
        if (::avatars.isInitialized) avatars.destroy()
        if (::props.isInitialized) props.destroy()
        serverDialog?.dismiss()
        updater.onDestroy()
        super.onDestroy()
    }

    private fun message(text: String) = Toast.makeText(this, text.take(260), Toast.LENGTH_LONG).show()

    private fun choices(title: String, labels: List<String>, action: (Int) -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setItems(labels.toTypedArray()) { _, index -> action(index) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun menu() {
        val status = when (McpService.state) {
            McpService.State.OFF -> "Off"
            McpService.State.STARTING -> "Starting"
            McpService.State.RUNNING -> "On"
        }
        choices("Z8X   •   ${BuildConfig.VERSION_NAME}", listOf(
            "New animation", "Open JSON…", "Open from library", "Save to library",
            "Load Roblox Avatar", "Attach Prop",
            "MCP server   •   $status", "AI Activity Bar   •   "+if (editor.activityVisible) "On" else "Off",
            "Recover draft before MCP edits", "Connect to local server", "Settings",
        )) { index ->
            when (index) {
                0 -> choosePreset()
                1 -> documents.importJson()
                2 -> browse()
                3 -> save()
                4 -> avatars.show()
                5 -> props.show(editor.clip.prop, editor.clip.rig)
                6 -> serverSettings()
                7 -> editor.toggleActivity()
                8 -> documents.recover(::open)
                9 -> connect()
                10 -> choices("Settings", listOf("Check for Updates", "Avatar settings")) { setting ->
                    when (setting) {
                        0 -> updater.check(manual = true)
                        1 -> avatars.settings()
                    }
                }
            }
        }
    }

    private fun switchRig() {
        val source = editor.clip
        documents.otherRig(source.rig) { draft ->
            // An incoming edit may have moved us to a different clip during disk I/O.
            if (editor.clip === source) {
                props.close()
                editor.open(draft)
            }
        }
    }

    private fun choosePreset() {
        val rigs = listOf("R15", "R6")
        choices("Choose rig", rigs) { index ->
            val rig = rigs[index]
            choices("New $rig animation", listOf("Blank") + presets.values) { option ->
                if (option == 0) open(Clip("Untitled $rig", rig))
                else documents.background({ preset(rig, presets.keys.elementAt(option - 1)) }, ::open)
            }
        }
    }

    private fun open(clip: Clip) {
        val source = editor.clip
        if (source == clip) return
        AlertDialog.Builder(this).setTitle("Open ${clip.name}?")
            .setMessage("This replaces your ${clip.rig} draft. Save that draft to the library first to keep a copy.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Open") { _, _ ->
                if (editor.clip !== source) message("The active animation changed. Open your selection again.")
                else {
                    props.close()
                    editor.open(clip)
                }
            }.show()
    }

    private fun export() {
        val clip = editor.clip
        choices("Export ${clip.name}", listOf("Luau script", "ZIP with Luau script", "Editable JSON")) { index ->
            val format = listOf(Format.LUAU, Format.ZIP, Format.JSON)[index]
            if (format != Format.JSON && clip.frames.isEmpty()) message("Add a keyframe first.")
            else documents.export(clip, format)
        }
    }

    @Deprecated("Platform document picker callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = if (resultCode == RESULT_OK) data?.data else null
        if (::editor.isInitialized) deliverResult(requestCode, uri) else pickerResult = requestCode to uri
    }

    private fun deliverResult(requestCode: Int, uri: Uri?) {
        if (avatars.result(requestCode, uri)) return
        if (!props.result(requestCode, uri, editor.clip.prop, editor.clip.rig)) documents.result(requestCode, uri, ::open)
    }

    private fun connect() {
        val client = BridgeClient()
        documents.background(client::connect) { version ->
            choices("MCP   •   $version", listOf("Load sequence", "Send current draft")) {
                if (it == 0) browse(client) else save(client)
            }
        }
    }

    private fun browse(client: BridgeClient? = null) {
        documents.background({ client?.list() ?: documents.library.list() }) { clips ->
            if (clips.isEmpty()) message("No saved animations yet.")
            else choices(if (client == null) "Z8X library" else "Local server",
                clips.map { "${it.name}   •   ${it.rig}   •   ${it.keyframeCount} keys" }) { index ->
                val name = clips[index].name
                documents.background({ client?.load(name) ?: documents.library.load(name) }, ::open)
            }
        }
    }

    private fun save(client: BridgeClient? = null) {
        val clip = editor.clip
        fun write(replace: Boolean) {
            documents.background({
                if (client != null) client.save(clip, replace) else documents.library.save(clip, replace)
            }) { message("Saved ${clip.name}") }
        }
        documents.background({ client?.list() ?: documents.library.list() }) { clips ->
            if (clips.none { it.name == clip.name }) write(false)
            else AlertDialog.Builder(this).setTitle("Replace ${clip.name}?")
                .setMessage("The saved version will be overwritten with this draft.")
                .setNegativeButton("Cancel", null).setPositiveButton("Replace") { _, _ -> write(true) }.show()
        }
    }

    private var pendingPublic = false
    private var serverPanel: LinearLayout? = null

    private fun serverSettings() {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        serverPanel = panel
        serverDialog = AlertDialog.Builder(this).setTitle("Z8X MCP server")
            .setView(ScrollView(this).apply { addView(panel) })
            .setNegativeButton("Done", null).setPositiveButton("Enable", null)
            .setOnDismissListener { serverDialog = null; serverPanel = null }.show()
        updateServerDialog()
    }

    private fun copyValue(label: String, value: String, sensitive: Boolean = false) {
        val clip = ClipData.newPlainText(label, value)
        if (sensitive) clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        if (Build.VERSION.SDK_INT < 33) message("$label copied")
    }

    private fun updateServerDialog() {
        val button = serverDialog?.getButton(AlertDialog.BUTTON_POSITIVE) ?: return
        val panel = serverPanel ?: return
        panel.removeAllViews()
        fun action(label: String, click: () -> Unit) {
            panel.addView(Button(this).apply {
                text = label
                isAllCaps = false
                setOnClickListener { click() }
            })
        }
        fun note(value: String) { panel.addView(TextView(this).apply { text = value; textSize = 16f }) }
        val running = McpService.state != McpService.State.OFF
        val session = McpService.tunnel
        if (running && session != null) {
            val endpoint = session.endpoint
            note(endpoint ?: "Requesting a Cloudflare Quick Tunnel…")
            note("Use Authorization: Bearer <token>. Anyone with the URL and token can read and edit your library.")
            if (endpoint != null) action("Copy URL") { copyValue("MCP URL", endpoint) }
            action("Copy Token") { copyValue("Bearer token", session.token, true) }
            action("Regenerate Token") {
                session.regenerate()
                message("Previous token revoked. Copy the new token to reconnect.")
            }
        } else {
            note(McpService.ENDPOINT + "\nOther apps on this device can read and edit the library without a password in local mode.")
            if (running) action("Copy URL") { copyValue("MCP URL", McpService.ENDPOINT) }
            else {
                note("\nFor remote access, Cloudflare handles traffic. All clients will need a bearer token.")
                action("Start Cloudflare Quick Tunnel") { enableServer(true) }
            }
        }
        button.text = if (running) "Stop server" else "Enable local server"
        button.setOnClickListener {
            if (running) stopService(serverIntent) else enableServer(false)
        }
    }

    private fun enableServer(publicAccess: Boolean) {
        pendingPublic = publicAccess
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATIONS)
            return
        }
        val manager = getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled() ||
            manager.getNotificationChannel(McpService.CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) {
            notificationSettings()
            return
        }
        runCatching { startForegroundService(serverIntent.apply { if (publicAccess) action = McpService.PUBLIC }) }
            .onFailure { message("Could not start the server. " + it.message.orEmpty()) }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == NOTIFICATIONS) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) enableServer(pendingPublic)
            else notificationSettings()
        }
    }

    private fun notificationSettings() {
        AlertDialog.Builder(this).setTitle("Server notification required")
            .setMessage("Allow Z8X notifications to see when the server is running and stop it from the notification. Then choose a server mode again.")
            .setNegativeButton("Cancel", null).setPositiveButton("Settings") { _, _ ->
                runCatching { startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)) }
                    .onFailure { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName"))) }
            }.show()
    }

    private companion object { const val NOTIFICATIONS = 23 }
}
