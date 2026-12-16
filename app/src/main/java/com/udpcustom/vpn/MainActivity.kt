package com.udpcustom.vpn

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.udpcustom.vpn.R

class MainActivity : AppCompatActivity() {

    private var etName: EditText? = null
    private var etHost: EditText? = null
    private var etPort: EditText? = null
    private var etUsername: EditText? = null
    private var etPassword: EditText? = null
    private var etKeepAlive: EditText? = null
    private var etMtu: EditText? = null
    private var etDns: EditText? = null
    private var etPadding: EditText? = null
    private var tvLogs: TextView? = null
    private var btnConnect: Button? = null
    private var receiverRegistered = false

    private val vpnPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                launchVpnService()
            } else {
                updateConnectButtonState(false)
                appendLog("Permiso VPN denegado por el sistema.")
            }
        }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                UdpVpnService.ACTION_LOG -> {
                    val msg = intent.getStringExtra(UdpVpnService.EXTRA_LOG_MSG) ?: return
                    appendLog(msg)
                }
                UdpVpnService.ACTION_STATE -> {
                    val running = intent.getBooleanExtra(UdpVpnService.EXTRA_VPN_RUNNING, false)
                    updateConnectButtonState(running)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(R.layout.activity_main)

            etName = findViewById(R.id.etName)
            etHost = findViewById(R.id.etHost)
            etPort = findViewById(R.id.etPort)
            etUsername = findViewById(R.id.etUsername)
            etPassword = findViewById(R.id.etPassword)
            etKeepAlive = findViewById(R.id.etKeepAlive)
            etMtu = findViewById(R.id.etMtu)
            etDns = findViewById(R.id.etDns)
            etPadding = findViewById(R.id.etPadding)
            btnConnect = findViewById(R.id.btnConnect)
            tvLogs = findViewById<TextView>(R.id.tvLogs)?.apply {
                movementMethod = ScrollingMovementMethod()
            }

            loadSavedProfile()
            updateConnectButtonState(UdpVpnService.isVpnRunning(this))

            btnConnect?.setOnClickListener {
                if (UdpVpnService.isVpnRunning(this)) {
                    stopVpnService()
                } else {
                    val profile = readFormProfile()
                    saveProfileToPrefs(profile)
                    val prepareIntent = VpnService.prepare(this)
                    if (prepareIntent != null) {
                        vpnPermissionLauncher.launch(prepareIntent)
                    } else {
                        launchVpnService()
                    }
                }
            }

            findViewById<Button?>(R.id.btnDisconnect)?.setOnClickListener {
                stopVpnService()
            }

            findViewById<Button?>(R.id.btnExportJson)?.setOnClickListener {
                val json = readFormProfile().toJson()
                saveProfileToPrefs(ProfileConfig.fromJson(json))
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("UDP Profile JSON", json))
                Toast.makeText(this, "JSON copiado al portapapeles", Toast.LENGTH_SHORT).show()
            }

            findViewById<Button?>(R.id.btnImportJson)?.setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clipText = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
                if (!clipText.isNullOrBlank()) {
                    try {
                        val imported = ProfileConfig.fromJson(clipText)
                        fillForm(imported)
                        saveProfileToPrefs(imported)
                        appendLog("Perfil '${imported.name}' importado desde JSON.")
                    } catch (e: Exception) {
                        appendLog("Error al leer JSON: ${e.message}")
                    }
                } else {
                    appendLog("Portapapeles vacío.")
                }
            }

            appendLog("App lista.")
        } catch (e: Exception) {
            Toast.makeText(this, "Error al iniciar: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopVpnService() {
        val stopIntent = Intent(this, UdpVpnService::class.java).apply {
            action = UdpVpnService.ACTION_STOP
        }
        try {
            startService(stopIntent)
        } catch (_: Exception) {
        }
        try {
            stopService(Intent(this, UdpVpnService::class.java))
        } catch (_: Exception) {
        }
        getSharedPreferences(UdpVpnService.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(UdpVpnService.KEY_VPN_RUNNING, false)
            .apply()
        updateConnectButtonState(false)
        appendLog("Solicitud de desconexión enviada.")
    }

    private fun updateConnectButtonState(running: Boolean) {
        runOnUiThread {
            btnConnect?.text = if (running) "DESCONECTAR" else "CONECTAR"
        }
    }

    private fun readFormProfile(): ProfileConfig {
        return ProfileConfig(
            name = etName?.text?.toString()?.trim().orEmpty().ifEmpty { "Perfil USA" },
            host = etHost?.text?.toString()?.trim().orEmpty(),
            port = etPort?.text?.toString()?.trim()?.toIntOrNull() ?: 5300,
            username = etUsername?.text?.toString()?.trim().orEmpty(),
            password = etPassword?.text?.toString().orEmpty(),
            keepAliveSec = etKeepAlive?.text?.toString()?.trim()?.toIntOrNull() ?: 20,
            mtu = etMtu?.text?.toString()?.trim()?.toIntOrNull() ?: 1380,
            dns = etDns?.text?.toString()?.trim().orEmpty().ifEmpty { "8.8.8.8" },
            obfsPaddingBytes = etPadding?.text?.toString()?.trim()?.toIntOrNull() ?: 0
        )
    }

    private fun fillForm(profile: ProfileConfig) {
        etName?.setText(profile.name)
        etHost?.setText(profile.host)
        etPort?.setText(profile.port.toString())
        etUsername?.setText(profile.username)
        etPassword?.setText(profile.password)
        etKeepAlive?.setText(profile.keepAliveSec.toString())
        etMtu?.setText(profile.mtu.toString())
        etDns?.setText(profile.dns)
        etPadding?.setText(profile.obfsPaddingBytes.toString())
    }

    private fun saveProfileToPrefs(profile: ProfileConfig) {
        getSharedPreferences(UdpVpnService.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString("last_profile_json", profile.toJson())
            .apply()
    }

    private fun loadSavedProfile() {
        val raw = getSharedPreferences(UdpVpnService.PREFS_NAME, Context.MODE_PRIVATE)
            .getString("last_profile_json", null)
        val profile = if (!raw.isNullOrBlank()) {
            try {
                ProfileConfig.fromJson(raw)
            } catch (_: Exception) {
                ProfileConfig()
            }
        } else {
            ProfileConfig()
        }
        fillForm(profile)
    }

    private fun launchVpnService() {
        val profile = readFormProfile()
        val intent = Intent(this, UdpVpnService::class.java).apply {
            action = UdpVpnService.ACTION_START
            putExtra(UdpVpnService.EXTRA_PROFILE_JSON, profile.toJson())
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun appendLog(line: String) {
        runOnUiThread {
            tvLogs?.append("• $line\n")
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onStart() {
        super.onStart()
        updateConnectButtonState(UdpVpnService.isVpnRunning(this))
        try {
            val filter = IntentFilter().apply {
                addAction(UdpVpnService.ACTION_LOG)
                addAction(UdpVpnService.ACTION_STATE)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(statusReceiver, filter)
            }
            receiverRegistered = true
        } catch (_: Exception) {
            receiverRegistered = false
        }
    }

    override fun onStop() {
        if (receiverRegistered) {
            try {
                unregisterReceiver(statusReceiver)
            } catch (_: Exception) {
            }
            receiverRegistered = false
        }
        super.onStop()
    }
}
