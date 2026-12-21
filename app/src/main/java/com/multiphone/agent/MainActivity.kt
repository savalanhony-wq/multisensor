package com.multiphone.agent

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Plain programmatic UI (no XML layout) to keep the build simple. */
class MainActivity : Activity() {

    private lateinit var tvIps: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvPerms: TextView
    private lateinit var etName: EditText
    private lateinit var etUser: EditText
    private lateinit var etPass: EditText
    private lateinit var etPort: EditText
    private lateinit var cbBoot: CheckBox
    private val ui = Handler(Looper.getMainLooper())
    private val refresher = object : Runnable {
        override fun run() {
            refreshStatus()
            ui.postDelayed(this, 1500L)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(text: String, bold: Boolean = false): TextView = TextView(this).apply {
        this.text = text
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(10), 0, dp(2))
    }

    private fun button(text: String, onClick: () -> Unit): Button = Button(this).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun edit(hint: String, type: Int): EditText = EditText(this).apply {
        this.hint = hint
        inputType = type
        setSingleLine()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.ensureInit(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
        }
        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)

        root.addView(label("Phone Agent", true).apply { textSize = 22f })
        tvStatus = label("")
        root.addView(tvStatus)
        tvIps = label("")
        root.addView(tvIps)

        root.addView(label("Device name"))
        etName = edit("Device name", InputType.TYPE_CLASS_TEXT)
        root.addView(etName)
        root.addView(label("Username"))
        etUser = edit("Username", InputType.TYPE_CLASS_TEXT)
        root.addView(etUser)
        root.addView(label("Password (leave unchanged to keep the current one)"))
        etPass = edit("Password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        root.addView(etPass)
        root.addView(label("Port"))
        etPort = edit("Port", InputType.TYPE_CLASS_NUMBER)
        root.addView(etPort)

        cbBoot = CheckBox(this).apply {
            text = "Start the visible server service after reboot"
            isChecked = Prefs.startOnBoot(this@MainActivity)
        }
        root.addView(cbBoot)

        root.addView(button("Save") { save() })
        root.addView(button("Start server") {
            save()
            ServerService.start(this)
            Toast.makeText(this, "Starting…", Toast.LENGTH_SHORT).show()
        })
        root.addView(button("Stop server") { ServerService.stop(this) })

        root.addView(label("Permissions", true))
        tvPerms = TextView(this)
        root.addView(tvPerms)
        root.addView(button("Grant permissions") { requestAll() })
        root.addView(button("Open app settings (restricted settings / manual grant)") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        })
        root.addView(button("Battery optimization: exempt this app") {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                Toast.makeText(this, "Already exempt", Toast.LENGTH_SHORT).show()
            } else {
                try {
                    startActivity(
                        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                    )
                } catch (e: Exception) {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            }
        })
        root.addView(button("Battery optimization settings list") {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        })

        root.addView(label(
            "Notes: this app shows a permanent notification while the server runs. " +
                "Use it only on phones you own or where the owner agreed. " +
                "Traffic is plain HTTP/WS: use a trusted LAN or a VPN such as WireGuard.", false
        ))

        loadFields()
    }

    private fun loadFields() {
        etName.setText(Prefs.name(this))
        etUser.setText(Prefs.username(this))
        etPort.setText(Prefs.port(this).toString())
        val first = Prefs.firstPassword(this)
        if (first != null) etPass.setText(first)
    }

    private fun save() {
        val port = etPort.text.toString().toIntOrNull()
        if (port == null || port !in 1024..65535) {
            Toast.makeText(this, "Port must be 1024-65535", Toast.LENGTH_LONG).show()
            return
        }
        val user = etUser.text.toString().trim()
        if (user.isEmpty()) {
            Toast.makeText(this, "Username is required", Toast.LENGTH_LONG).show()
            return
        }
        Prefs.setSettings(this, etName.text.toString().ifBlank { Build.MODEL ?: "Android" }, user, port)
        Prefs.setStartOnBoot(this, cbBoot.isChecked)
        val pw = etPass.text.toString()
        if (pw.isNotEmpty()) {
            if (pw.length < 6) {
                Toast.makeText(this, "Password must have at least 6 characters", Toast.LENGTH_LONG).show()
                return
            }
            // first-run password is already stored hashed: re-hashing the same text is harmless
            Prefs.setPassword(this, pw)
        }
        Toast.makeText(this, "Saved (port changes apply after restarting the server)", Toast.LENGTH_SHORT).show()
        refreshStatus()
    }

    private fun requestAll() {
        val missing = DeviceInfo.ALL_PERMISSIONS.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            Toast.makeText(this, "All permissions already granted", Toast.LENGTH_SHORT).show()
        } else {
            requestPermissions(missing.toTypedArray(), 42)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshStatus()
    }

    private fun refreshStatus() {
        val running = ServerService.running
        val port = if (running) ServerService.runningPort else Prefs.port(this)
        val err = ServerService.lastError
        tvStatus.text = when {
            running -> "Server: RUNNING on port $port"
            err != null -> "Server: stopped — $err"
            else -> "Server: stopped"
        }
        val ips = DeviceInfo.localIps()
        tvIps.text = if (ips.isEmpty()) "No network address" else ips.joinToString("\n") { "Address: $it:$port" }
        val sb = StringBuilder()
        for (p in DeviceInfo.ALL_PERMISSIONS) {
            val ok = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
            sb.append(if (ok) "✔ " else "✘ ").append(p.substringAfterLast('.')).append('\n')
        }
        if (Build.VERSION.SDK_INT >= 33) {
            sb.append("\nIf SMS / call-log permissions cannot be granted: App settings → ⋮ → “Allow restricted settings”.")
        }
        tvPerms.text = sb.toString()
    }

    override fun onResume() {
        super.onResume()
        ui.post(refresher)
    }

    override fun onPause() {
        ui.removeCallbacks(refresher)
        super.onPause()
    }
}
