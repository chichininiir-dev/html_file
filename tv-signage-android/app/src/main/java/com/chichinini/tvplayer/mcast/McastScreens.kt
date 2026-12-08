package com.chichinini.tvplayer.mcast

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.chichinini.tvplayer.BuildConfig
import java.text.SimpleDateFormat
import java.util.Locale

/** Small helpers for building the TV-friendly (D-pad focusable) screens from code. */
internal object Ui {
    val BG = Color.parseColor("#1E1E1E")
    val BAR = Color.parseColor("#222222")
    val BLUE = Color.parseColor("#0D6EFD")
    val GRAY = Color.parseColor("#555555")
    val ORANGE = Color.parseColor("#F5A623")
    val MUTED = Color.parseColor("#A0A0A0")
    val GREEN = Color.parseColor("#3DDC84")
    val RED = Color.parseColor("#FF5252")

    fun dp(context: Context, value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    fun text(context: Context, value: CharSequence, sp: Float, color: Int = Color.WHITE, bold: Boolean = false): TextView =
        TextView(context).apply {
            text = value
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    fun button(context: Context, label: String, primary: Boolean = true, onClick: () -> Unit): Button =
        Button(context).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            isFocusable = true
            setPadding(dp(context, 28), dp(context, 8), dp(context, 28), dp(context, 8))
            background = buttonBackground(context, if (primary) BLUE else GRAY)
            setOnClickListener { onClick() }
        }

    private fun buttonBackground(context: Context, color: Int): StateListDrawable {
        fun shape(stroke: Int?) = GradientDrawable().apply {
            cornerRadius = dp(context, 24).toFloat()
            setColor(color)
            if (stroke != null) setStroke(dp(context, 3), stroke)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(ORANGE))
            addState(intArrayOf(), shape(null))
        }
    }

    fun field(context: Context, hint: String, value: String): EditText =
        EditText(context).apply {
            this.hint = hint
            setText(value)
            setSingleLine()
            setTextColor(Color.BLACK)
            setHintTextColor(Color.GRAY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(dp(context, 16), dp(context, 10), dp(context, 16), dp(context, 10))
            background = GradientDrawable().apply {
                cornerRadius = dp(context, 12).toFloat()
                setColor(Color.WHITE)
            }
        }

    private var logoBitmap: Bitmap? = null
    private var logoLoaded = false

    /** The brand logo (assets/logo.png), or null when none was added. */
    fun logo(context: Context): Bitmap? {
        if (!logoLoaded) {
            logoLoaded = true
            for (name in listOf("logo.png", "logo.webp", "logo.jpg")) {
                try {
                    context.assets.open(name).use { logoBitmap = BitmapFactory.decodeStream(it) }
                } catch (e: Exception) {
                    // try the next name
                }
                if (logoBitmap != null) break
            }
        }
        return logoBitmap
    }

    private var menuLogoBitmap: Bitmap? = null
    private var menuLogoLoaded = false

    /** Menu header logo: assets/logomeno.png (falls back to logo.png when missing). */
    fun menuLogo(context: Context): Bitmap? {
        if (!menuLogoLoaded) {
            menuLogoLoaded = true
            menuLogoBitmap = try {
                context.assets.open("logomeno.png").use { BitmapFactory.decodeStream(it) }
            } catch (e: Exception) { null }
        }
        return menuLogoBitmap
    }

    /** Logo and the name "MCAST", with an optional screen title after it. */
    fun header(context: Context, subtitle: String? = null): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            (menuLogo(context) ?: logo(context))?.let { bitmap ->
                val image = ImageView(context).apply {
                    setImageBitmap(bitmap)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    adjustViewBounds = true
                }
                addView(image, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 56)).apply { rightMargin = dp(context, 12) })
            }
            addView(text(context, "MCAST", 26f, bold = true))
            if (subtitle != null) addView(text(context, "   |   $subtitle", 22f, MUTED))
        }

    fun match(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
}

/** Bar shown over the playing content (MENU or OK on the remote): HIDE / STATUS / SETTINGS. */
class McastActionBar(
    context: Context,
    onHide: () -> Unit,
    onStatus: () -> Unit,
    onSettings: () -> Unit
) : LinearLayout(context) {
    val firstButton: Button

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Ui.BAR)
        setPadding(Ui.dp(context, 24), Ui.dp(context, 8), Ui.dp(context, 24), Ui.dp(context, 8))
        addView(Ui.header(context), LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        firstButton = Ui.button(context, "STATUS", onClick = onStatus)
        addView(firstButton)
        addView(Ui.button(context, "SETTINGS", primary = false, onClick = onSettings), LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = Ui.dp(context, 12) })
        addView(Ui.button(context, "HIDE", primary = false, onClick = onHide), LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = Ui.dp(context, 12) })
    }
}

/** Registration form: screen orientation, display name, CMS address and CMS key. */
class McastSetupScreen(
    context: Context,
    private val config: McastConfig,
    private val onConnect: (name: String, url: String, key: String, report: (message: String, ok: Boolean) -> Unit) -> Unit,
    private val onOrientationChanged: () -> Unit,
    private val onClose: () -> Unit
) : ScrollView(context) {
    private lateinit var orientationButton: Button
    private val nameField = Ui.field(context, "Display name", config.displayName)
    private val urlField = Ui.field(context, "http://cms-address", config.cmsUrl)
    private val keyField = Ui.field(context, "CMS key", config.cmsKey)
    private val updateField = Ui.field(context, "Default: <CMS address>/player", config.updateUrl)
    private val result = Ui.text(context, "", 16f, Ui.MUTED)
    private val connect: Button
    val firstField: View get() = orientationButton

    init {
        setBackgroundColor(Ui.BG)
        isFillViewport = true
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(context, 96), Ui.dp(context, 40), Ui.dp(context, 96), Ui.dp(context, 24))
        }
        addView(column, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        column.addView(Ui.header(context, "Settings"))
        column.addView(
            Ui.text(context, "Choose how the screen is mounted, then enter a name for this display and the address and key of your CMS. The request is sent only when you press Register; the display then appears in the CMS (Displays) and must be authorised there once.", 16f, Ui.MUTED),
            Ui.match().apply { topMargin = Ui.dp(context, 8); bottomMargin = Ui.dp(context, 8) }
        )

        column.addView(Ui.text(context, "Screen orientation", 18f), Ui.match().apply { topMargin = Ui.dp(context, 8) })
        orientationButton = Ui.button(context, orientationLabel(config.orientation), primary = false) {
            val next = ORIENTATIONS[(ORIENTATIONS.indexOf(config.orientation) + 1) % ORIENTATIONS.size]
            config.orientation = next
            orientationButton.text = orientationLabel(next)
            onOrientationChanged()
        }
        column.addView(orientationButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = Ui.dp(context, 4) })
        column.addView(
            Ui.text(context, "Press OK to change it; the menu and the picture turn at once. TVs lie flat (horizontal); advertising displays stand upright (vertical).", 14f, Ui.MUTED),
            Ui.match().apply { topMargin = Ui.dp(context, 4) }
        )

        fun addField(label: String, field: EditText, hint: String?) {
            column.addView(Ui.text(context, label, 18f), Ui.match().apply { topMargin = Ui.dp(context, 8) })
            column.addView(field, Ui.match().apply { topMargin = Ui.dp(context, 4) })
            if (hint != null) column.addView(Ui.text(context, hint, 14f, Ui.MUTED), Ui.match().apply { topMargin = Ui.dp(context, 4) })
        }
        addField("Display name", nameField, "Required. This is the name shown in the CMS.")
        addField("CMS address", urlField, "Address you open the CMS with in a browser, for example http://192.168.1.10")

        column.addView(Ui.text(context, "CMS key", 18f), Ui.match().apply { topMargin = Ui.dp(context, 8) })
        fun applyHide(hidden: Boolean) {
            val selection = keyField.selectionEnd
            keyField.inputType = InputType.TYPE_CLASS_TEXT or
                (if (hidden) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
            // setSingleLine/inputType replace the transformation, so set the masking explicitly.
            keyField.transformationMethod =
                if (hidden) android.text.method.PasswordTransformationMethod.getInstance() else null
            keyField.setSelection(selection.coerceIn(0, keyField.text.length))
        }
        var hidden = true
        lateinit var hide: Button
        hide = Ui.button(context, "Show key", primary = false) {
            hidden = !hidden
            hide.text = if (hidden) "Show key" else "Hide key"
            applyHide(hidden)
        }
        // Full-width and in the same column as the fields, so Up/Down on the remote always reach it.
        hide.isFocusable = true
        column.addView(hide, Ui.match().apply { topMargin = Ui.dp(context, 4) })
        column.addView(keyField, Ui.match().apply { topMargin = Ui.dp(context, 4) })
        applyHide(true)
        column.addView(
            Ui.text(context, "The CMS secret key (CMS Settings > Displays) that lets this player connect.", 14f, Ui.MUTED),
            Ui.match().apply { topMargin = Ui.dp(context, 4) }
        )

        // ---- Advanced settings
        column.addView(Ui.text(context, "Advanced settings", 22f, bold = true), Ui.match().apply { topMargin = Ui.dp(context, 24) })

        column.addView(Ui.text(context, "MAC address (read from this TV)", 18f), Ui.match().apply { topMargin = Ui.dp(context, 8) })
        val mac = DeviceInfo.macAddress()
        column.addView(Ui.text(context, mac, 18f, Ui.BLUE), Ui.match().apply { topMargin = Ui.dp(context, 4) })
        column.addView(
            Ui.text(context, "Wake on LAN: this address is sent to the CMS automatically. In the CMS open Displays > Edit > Wake on LAN, tick Enable and enter the broadcast address and the CIDR of this network; the CMS then sends the magic packet from its Send Command. The TV must keep its network card powered in standby (TV settings: Wake on LAN / Network standby).", 14f, Ui.MUTED),
            Ui.match().apply { topMargin = Ui.dp(context, 4) }
        )
        if (mac == "00:00:00:00:00:00") {
            column.addView(Ui.text(context, "The MAC address could not be read on this device.", 14f, Ui.RED), Ui.match().apply { topMargin = Ui.dp(context, 4) })
        }

        column.addView(Ui.text(context, "Home app (launcher)", 18f), Ui.match().apply { topMargin = Ui.dp(context, 12) })
        val homeEnabled = {
            context.packageManager.getComponentEnabledSetting(android.content.ComponentName(context.packageName, "com.chichinini.tvplayer.HomeAlias")) !=
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        lateinit var homeButton: Button
        fun homeLabel() = if (homeEnabled()) "Launcher role: ON (press to disable)" else "Launcher role: OFF (press to enable)"
        homeButton = Ui.button(context, homeLabel(), primary = false) {
            val enable = !homeEnabled()
            context.packageManager.setComponentEnabledSetting(
                android.content.ComponentName(context.packageName, "com.chichinini.tvplayer.HomeAlias"),
                if (enable) android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED else android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                android.content.pm.PackageManager.DONT_KILL_APP
            )
            homeButton.text = homeLabel()
        }
        column.addView(homeButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = Ui.dp(context, 4) })
        column.addView(
            Ui.text(context, "When ON, Android may offer this app as the home screen. Use the next button to choose it; turn the role OFF to give the TV its normal home screen back.", 14f, Ui.MUTED),
            Ui.match().apply { topMargin = Ui.dp(context, 4) }
        )
        column.addView(
            Ui.button(context, "Choose home app...", primary = false) {
                openFirst(context, listOf(
                    android.content.Intent(android.provider.Settings.ACTION_HOME_SETTINGS),
                    android.content.Intent(android.provider.Settings.ACTION_SETTINGS)
                ))
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = Ui.dp(context, 4) }
        )

        column.addView(Ui.text(context, "TV settings", 18f), Ui.match().apply { topMargin = Ui.dp(context, 12) })
        column.addView(
            Ui.button(context, "Open TV settings", primary = false) {
                openFirst(context, listOf(
                    android.content.Intent().setClassName("com.android.tv.settings", "com.android.tv.settings.MainSettings"),
                    android.content.Intent(android.provider.Settings.ACTION_SETTINGS)
                ))
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = Ui.dp(context, 4) }
        )

        // ---- In-app update
        column.addView(Ui.text(context, "App update", 18f), Ui.match().apply { topMargin = Ui.dp(context, 12) })
        val updater = McastUpdater(context, config)
        column.addView(updateField, Ui.match().apply { topMargin = Ui.dp(context, 4) })
        column.addView(
            Ui.text(context, "Update address (optional): folder on a web server that holds version.json and the APK. Leave empty to use <CMS address>/player, which follows the CMS address automatically.", 14f, Ui.MUTED),
            Ui.match().apply { topMargin = Ui.dp(context, 4) }
        )
        val updateStatus = Ui.text(
            context,
            if (updater.hasUpdate()) "Update available: ${updater.availableName}" else updater.lastResult.ifBlank { "Player ${BuildConfig.VERSION_NAME}" },
            16f, if (updater.hasUpdate()) Ui.ORANGE else Ui.MUTED
        )
        lateinit var updateButton: Button
        var pending: McastUpdater.Info? = null
        fun say(text: String, color: Int = Ui.MUTED) = post { updateStatus.text = text; updateStatus.setTextColor(color) }
        fun offer(info: McastUpdater.Info) {
            pending = info
            post { updateButton.text = "Download and install ${info.versionName}"; updateButton.isEnabled = true }
        }
        updateButton = Ui.button(context, if (updater.hasUpdate()) "Check for updates (${updater.availableName} found earlier)" else "Check for updates", primary = false) {
            config.updateUrl = updateField.text.toString()
            updateButton.isEnabled = false
            val info = pending
            Thread {
                try {
                    if (info == null) {
                        say("Checking ${updater.baseUrl()} ...")
                        val found = updater.check()
                        if (found.versionCode > BuildConfig.VERSION_CODE) {
                            say("Update available: ${found.versionName} (this player: ${BuildConfig.VERSION_NAME})", Ui.ORANGE)
                            offer(found)
                        } else {
                            say("Up to date (${BuildConfig.VERSION_NAME}).", Ui.GREEN)
                            post { updateButton.isEnabled = true }
                        }
                    } else {
                        if (!updater.ensureInstallPermission()) {
                            say("Allow \"Install unknown apps\" for MCAST in the screen that opened, come back and press the button again.", Ui.ORANGE)
                            post { updateButton.isEnabled = true }
                            return@Thread
                        }
                        val file = updater.download(info) { pct -> say(if (pct >= 0) "Downloading... $pct %" else "Downloading...") }
                        say("Downloaded. Starting the installer...")
                        updater.install(file)
                        say("Confirm the installation with the remote.", Ui.ORANGE)
                        post { updateButton.isEnabled = true }
                    }
                } catch (e: Exception) {
                    say("Update failed: ${e.message}", Ui.RED)
                    post { updateButton.isEnabled = true }
                }
            }.start()
        }
        column.addView(updateButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = Ui.dp(context, 4) })
        column.addView(updateStatus, Ui.match().apply { topMargin = Ui.dp(context, 4) })

        column.addView(result, Ui.match().apply { topMargin = Ui.dp(context, 16) })

        val buttons = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
        connect = Ui.button(context, "Register") { submit() }
        buttons.addView(Ui.button(context, "Close", primary = false) { onClose() })
        buttons.addView(connect, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = Ui.dp(context, 16) })
        column.addView(buttons, Ui.match().apply { topMargin = Ui.dp(context, 16) })

        column.addView(
            Ui.text(context, "Player version ${BuildConfig.VERSION_NAME}  |  Hardware key ${config.hardwareKey}", 14f, Ui.MUTED),
            Ui.match().apply { topMargin = Ui.dp(context, 24) }
        )
        column.addView(
            Ui.text(context, "Created by Rouhallah Ahmadniya", 14f, Ui.MUTED),
            Ui.match().apply { topMargin = Ui.dp(context, 4) }
        )
    }

    private fun submit() {
        var url = urlField.text.toString().trim()
        val key = keyField.text.toString().trim()
        val name = nameField.text.toString().trim()
        if (name.isBlank()) {
            show("Enter a name for this display.", false)
            return
        }
        if (url.isBlank() || key.isBlank()) {
            show("Enter both the CMS address and the CMS key.", false)
            return
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) url = "http://$url"
        connect.isEnabled = false
        show("Sending the registration request...", null)
        onConnect(name, url, key) { message, ok ->
            connect.isEnabled = true
            show(message, ok)
        }
    }

    private fun openFirst(context: Context, intents: List<android.content.Intent>) {
        for (intent in intents) {
            try {
                context.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (e: Exception) {
                // try the next one
            }
        }
        show("This device has no settings screen to open.", false)
    }

    private fun orientationLabel(degrees: Int): String = when (degrees) {
        90 -> "Vertical: top of the picture to the right"
        180 -> "Horizontal, upside down"
        270 -> "Vertical: top of the picture to the left"
        else -> "Horizontal (normal TV)"
    }

    private fun show(message: String, ok: Boolean?) {
        result.text = message
        result.setTextColor(
            when (ok) {
                true -> Ui.GREEN
                false -> Ui.RED
                null -> Ui.MUTED
            }
        )
    }
}

private val ORIENTATIONS = listOf(0, 90, 270, 180)

/** Connection and playback status: CMS contact, errors, device IP address and so on. */
class McastStatusScreen(
    context: Context,
    private val config: McastConfig,
    private val status: McastStatus,
    private val library: McastLibrary,
    onCheckNow: () -> Unit,
    onSettings: () -> Unit,
    onClose: () -> Unit
) : ScrollView(context) {
    private val rows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val firstButton: Button
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    init {
        setBackgroundColor(Ui.BG)
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(context, 64), Ui.dp(context, 24), Ui.dp(context, 64), Ui.dp(context, 24))
        }
        addView(column, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        column.addView(Ui.header(context, "Status"))

        val buttons = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        firstButton = Ui.button(context, "Close", onClick = onClose)
        buttons.addView(firstButton)
        buttons.addView(Ui.button(context, "Check now", primary = false, onClick = onCheckNow), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = Ui.dp(context, 12) })
        buttons.addView(Ui.button(context, "Settings", primary = false, onClick = onSettings), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = Ui.dp(context, 12) })
        column.addView(buttons, Ui.match().apply { topMargin = Ui.dp(context, 12); bottomMargin = Ui.dp(context, 12) })
        column.addView(rows, Ui.match())
        refresh()
    }

    private fun ago(timeMs: Long): String {
        if (timeMs <= 0L) return "never"
        val seconds = ((System.currentTimeMillis() - timeMs) / 1000).coerceAtLeast(0)
        val relative = when {
            seconds < 60 -> "$seconds s ago"
            seconds < 3600 -> "${seconds / 60} min ago"
            seconds < 86400 -> "${seconds / 3600} h ago"
            else -> "${seconds / 86400} d ago"
        }
        return "${timeFormat.format(timeMs)}  ($relative)"
    }

    private fun section(title: String) {
        rows.addView(Ui.text(rows.context, title, 20f, Ui.BLUE, bold = true), Ui.match().apply { topMargin = Ui.dp(rows.context, 16); bottomMargin = Ui.dp(rows.context, 4) })
    }

    private fun row(label: String, value: CharSequence, valueColor: Int = Color.WHITE) {
        val context = rows.context
        val line = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        line.addView(Ui.text(context, label, 16f, Ui.MUTED), LinearLayout.LayoutParams(Ui.dp(context, 260), ViewGroup.LayoutParams.WRAP_CONTENT))
        line.addView(Ui.text(context, value, 16f, valueColor), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        rows.addView(line, Ui.match().apply { topMargin = Ui.dp(context, 3) })
    }

    /** Rebuilds the rows with the current values; called about once a second while the screen is open. */
    fun refresh() {
        rows.removeAllViews()
        val now = System.currentTimeMillis()

        section("Connection")
        val (stateText, stateColor) = when (status.state) {
            McastStatus.State.CONNECTED -> "Connected" to Ui.GREEN
            McastStatus.State.WAITING_AUTHORISATION -> "Waiting for authorisation in the CMS" to Ui.ORANGE
            McastStatus.State.ERROR -> "Connection problem" to Ui.RED
            McastStatus.State.CONNECTING -> "Connecting..." to Ui.MUTED
            McastStatus.State.NOT_CONFIGURED -> "Not configured" to Ui.MUTED
        }
        val stateLine = SpannableStringBuilder("● ").append(stateText)
        stateLine.setSpan(ForegroundColorSpan(stateColor), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        row("State", stateLine)
        if (status.message.isNotBlank()) row("Details", status.message)
        row("CMS address", config.cmsUrl.ifBlank { "-" })
        row("Display name", config.displayName)
        row("Push channel (XMR)", status.xmrState)
        row("Last command from CMS", if (status.lastCommand.isBlank()) "none yet" else "${status.lastCommand}   ${ago(status.lastCommandMs)}")
        row("Last contact with CMS", ago(status.lastContactMs))
        row("Last full sync", ago(status.lastFullSyncMs))
        row("Last attempt", if (status.syncing) "syncing now..." else ago(status.lastAttemptMs))
        val nextIn = ((status.nextCheckMs - now) / 1000)
        row("Next check", if (status.syncing) "-" else if (status.nextCheckMs <= 0L) "-" else if (nextIn <= 0) "now" else "in $nextIn s")

        section("Playback")
        row("Now playing", status.currentLayout.ifBlank { "nothing" })
        row("Downloading", status.downloading ?: "-")

        section("Device")
        val addresses = DeviceInfo.ipAddresses()
        row("IP address", if (addresses.isEmpty()) "no network address" else addresses.joinToString("\n"))
        row("Hardware key", config.hardwareKey)
        val mac = config.macAddress()
        row("MAC address (Wake on LAN)", if (mac == "00:00:00:00:00:00") "hidden by Android; type it in Settings" else mac)
        row("Android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}")
        row("Player version", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        val upd = McastUpdater(rows.context, config)
        row("Update", if (upd.hasUpdate()) "${upd.availableName} available (Settings > App update)" else if (upd.lastCheckMs > 0L) "up to date, checked ${ago(upd.lastCheckMs)}" else "not checked yet")
        row("Created by", "Rouhallah Ahmadniya")
        row("Orientation", when (config.orientation) {
            90 -> "vertical, top to the right"
            180 -> "horizontal, upside down"
            270 -> "vertical, top to the left"
            else -> "horizontal"
        })
        row("CMS time zone", config.timezone)
        row("Content", DeviceInfo.directorySize(library.dir) + ", storage " + DeviceInfo.freeSpace(library.dir))

        section("Recent errors")
        val errors = status.recentErrors().take(8)
        if (errors.isEmpty()) {
            row("", "none")
        } else {
            errors.forEach { row(timeFormat.format(it.timeMs), it.message, Ui.RED) }
        }
    }
}


/** Password prompt shown before Settings (an overlay, not a Dialog, so it rotates with the content). */
class McastPasswordScreen(
    context: Context,
    private val expected: String,
    onOk: () -> Unit,
    onClose: () -> Unit
) : LinearLayout(context) {
    val field: EditText
    private val message: TextView

    init {
        orientation = VERTICAL
        setBackgroundColor(Ui.BG)
        setPadding(Ui.dp(context, 48), Ui.dp(context, 32), Ui.dp(context, 48), Ui.dp(context, 32))
        addView(Ui.header(context, "Password"), Ui.match())
        message = Ui.text(context, "Enter the password to open Settings", 22f, Ui.MUTED)
        addView(message, Ui.match())
        field = Ui.field(context, "Password", "").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        }
        addView(field, Ui.match())
        val check = {
            if (field.text.toString() == expected) onOk() else {
                message.text = "Wrong password"
                field.setText("")
            }
        }
        field.setOnEditorActionListener { _, _, _ -> check(); true }
        addView(Ui.button(context, "OK") { check() }, Ui.match())
        addView(Ui.button(context, "CANCEL") { onClose() }, Ui.match())
    }
}
