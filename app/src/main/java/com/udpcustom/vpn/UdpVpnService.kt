package com.udpcustom.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.charset.StandardCharsets

class UdpVpnService : VpnService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var vpnInterface: ParcelFileDescriptor? = null
    private var tunnelJobs: MutableList<Job> = mutableListOf()
    private var udpSocket: DatagramSocket? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            stopVpn()
            return START_NOT_STICKY
        }

        val rawProfile = intent?.getStringExtra(EXTRA_PROFILE_JSON)
        val profile = if (!rawProfile.isNullOrBlank()) {
            try {
                ProfileConfig.fromJson(rawProfile)
            } catch (_: Exception) {
                ProfileConfig()
            }
        } else {
            ProfileConfig()
        }

        startForegroundNotification()
        startTunnel(profile)
        return START_STICKY
    }

    private fun startTunnel(profile: ProfileConfig) {
        stopTunnelOnly(notifyState = false)
        setRunningState(true)
        sendStateBroadcast(true)

        val userInfo = if (profile.username.isNotBlank()) " [${profile.username}]" else ""
        log("Iniciando '${profile.name}'$userInfo -> ${profile.host}:${profile.port}")

        try {
            val mtu = profile.mtu.coerceIn(576, 1500)
            val dnsServer = profile.dns.ifBlank { "8.8.8.8" }

            val builder = Builder()
                .setSession(profile.name)
                .setMtu(mtu)
                .addAddress("10.10.0.2", 32)
                .addDnsServer(dnsServer)
                .addRoute("0.0.0.0", 0)

            val pfd = builder.establish()
            if (pfd == null) {
                log("Error: no se pudo establecer la interfaz TUN.")
                stopVpn()
                return
            }
            vpnInterface = pfd
            log("Interfaz TUN levantada (MTU $mtu, DNS $dnsServer)")

            if (profile.host.isBlank() || profile.port !in 1..65535) {
                log("Aviso: host o puerto UDP inválidos.")
                return
            }

            val socket = DatagramSocket()
            protect(socket)
            udpSocket = socket
            val serverAddr = InetAddress.getByName(profile.host)
            log("Socket UDP protegido -> ${profile.host}:${profile.port}")

            sendAuthPacket(socket, serverAddr, profile)
            startTunToUdpLoop(pfd, socket, serverAddr)
            startUdpToTunLoop(pfd, socket)
            startKeepAliveLoop(socket, serverAddr, profile)
        } catch (e: Exception) {
            log("Error al levantar túnel: ${e.message ?: "fallo desconocido"}")
            stopVpn()
        }
    }

    private fun sendAuthPacket(socket: DatagramSocket, serverAddr: InetAddress, profile: ProfileConfig) {
        tunnelJobs += scope.launch {
            try {
                val pad = if (profile.obfsPaddingBytes > 0) {
                    "|" + "0".repeat(profile.obfsPaddingBytes.coerceAtMost(512))
                } else {
                    ""
                }
                val authLine = "AUTH:${profile.username}:${profile.password}$pad"
                val data = authLine.toByteArray(StandardCharsets.UTF_8)
                socket.send(DatagramPacket(data, data.size, serverAddr, profile.port))
                log("Auth enviada para '${profile.username.ifBlank { "sin_usuario" }}' (${data.size} B)")
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                log("Error enviando auth: ${e.message ?: "fallo"}")
            }
        }
    }

    private fun startTunToUdpLoop(
        pfd: ParcelFileDescriptor,
        socket: DatagramSocket,
        serverAddr: InetAddress
    ) {
        tunnelJobs += scope.launch {
            try {
                val input = FileInputStream(pfd.fileDescriptor)
                val buffer = ByteArray(1500)
                var txPackets = 0L

                while (isActive) {
                    val length = input.read(buffer)
                    if (length > 0) {
                        val packet = DatagramPacket(buffer, length, serverAddr, socket.port.takeIf { it in 1..65535 } ?: run {
                            // DatagramSocket.port es -1 en sockets no conectados; usamos el puerto del perfil
                            currentPort
                        })
                        socket.send(packet)
                        txPackets++
                        if (txPackets == 1L || txPackets % 50L == 0L) {
                            log("TX TUN->UDP: $txPackets paquetes enviados")
                        }
                    }
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                if (isActive) {
                    log("Error lectura TUN: ${e.message ?: "cerrado"}")
                }
            }
        }
    }

    @Volatile
    private var currentPort: Int = 36712

    private fun startUdpToTunLoop(pfd: ParcelFileDescriptor, socket: DatagramSocket) {
        tunnelJobs += scope.launch {
            try {
                val output = FileOutputStream(pfd.fileDescriptor)
                val recvBuffer = ByteArray(2048)
                var rxPackets = 0L

                while (isActive) {
                    val packet = DatagramPacket(recvBuffer, recvBuffer.size)
                    socket.receive(packet)
                    if (packet.length > 0) {
                        output.write(packet.data, packet.offset, packet.length)
                        rxPackets++
                        if (rxPackets == 1L || rxPackets % 25L == 0L) {
                            log("RX UDP->TUN: $rxPackets paquetes (${packet.length} B)")
                        }
                    }
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                if (isActive) {
                    log("Error recepción UDP: ${e.message ?: "cerrado"}")
                }
            }
        }
    }

    private fun startKeepAliveLoop(
        socket: DatagramSocket,
        serverAddr: InetAddress,
        profile: ProfileConfig
    ) {
        currentPort = profile.port
        val intervalMs = (profile.keepAliveSec.coerceIn(5, 300)) * 1000L
        tunnelJobs += scope.launch {
            try {
                while (isActive) {
                    val pad = if (profile.obfsPaddingBytes > 0) {
                        "|" + "0".repeat(profile.obfsPaddingBytes.coerceAtMost(512))
                    } else {
                        ""
                    }
                    val payload = "PING:${profile.name}:${profile.username}$pad".toByteArray(StandardCharsets.UTF_8)
                    val packet = DatagramPacket(payload, payload.size, serverAddr, profile.port)
                    socket.send(packet)
                    log("Keep-Alive UDP enviado (${payload.size} B)")
                    delay(intervalMs)
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                if (isActive) {
                    log("Error Keep-Alive: ${e.message ?: "fallo"}")
                }
            }
        }
    }

    private fun stopTunnelOnly(notifyState: Boolean = true) {
        tunnelJobs.forEach { it.cancel() }
        tunnelJobs.clear()
        try {
            udpSocket?.close()
        } catch (_: Exception) {
        }
        udpSocket = null
        try {
            vpnInterface?.close()
        } catch (_: Exception) {
        }
        vpnInterface = null
        if (notifyState) {
            setRunningState(false)
            sendStateBroadcast(false)
        }
    }

    private fun stopVpn() {
        stopTunnelOnly(notifyState = true)
        log("VPN detenida.")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {
        }
        stopSelf()
    }

    override fun onRevoke() {
        stopVpn()
        super.onRevoke()
    }

    private fun setRunningState(running: Boolean) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_VPN_RUNNING, running)
            .apply()
    }

    private fun sendStateBroadcast(running: Boolean) {
        val intent = Intent(ACTION_STATE).putExtra(EXTRA_VPN_RUNNING, running)
        intent.setPackage(packageName)
        sendBroadcast(intent)
    }

    private fun startForegroundNotification() {
        val channelId = "udp_custom_vpn_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "UDP Custom VPN",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
        val notification: Notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
                .setContentTitle("UDP Custom VPN")
                .setContentText("Túnel UDP activo")
                .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("UDP Custom VPN")
                .setContentText("Túnel UDP activo")
                .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                .build()
        }
        startForeground(101, notification)
    }

    private fun log(msg: String) {
        val intent = Intent(ACTION_LOG).putExtra(EXTRA_LOG_MSG, msg)
        intent.setPackage(packageName)
        sendBroadcast(intent)
    }

    override fun onDestroy() {
        stopTunnelOnly(notifyState = true)
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.udpcustom.vpn.ACTION_START"
        const val ACTION_STOP = "com.udpcustom.vpn.ACTION_STOP"
        const val ACTION_LOG = "com.udpcustom.vpn.ACTION_LOG"
        const val ACTION_STATE = "com.udpcustom.vpn.ACTION_STATE"
        const val EXTRA_PROFILE_JSON = "extra_profile_json"
        const val EXTRA_LOG_MSG = "extra_log_msg"
        const val EXTRA_VPN_RUNNING = "extra_vpn_running"
        const val PREFS_NAME = "udp_vpn_prefs"
        const val KEY_VPN_RUNNING = "vpn_running"

        fun isVpnRunning(context: Context): Boolean {
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_VPN_RUNNING, false)
        }
    }
}
