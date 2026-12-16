package com.udpcustom.vpn

import org.json.JSONObject

data class ProfileConfig(
    val name: String = "Perfil USA",
    val host: String = "",
    val port: Int = 5300,
    val username: String = "",
    val password: String = "",
    val keepAliveSec: Int = 20,
    val mtu: Int = 1380,
    val dns: String = "8.8.8.8",
    val obfsPaddingBytes: Int = 0
) {
    fun toJson(): String = JSONObject().apply {
        put("name", name)
        put("host", host)
        put("port", port)
        put("username", username)
        put("password", password)
        put("keepAliveSec", keepAliveSec)
        put("mtu", mtu)
        put("dns", dns)
        put("obfsPaddingBytes", obfsPaddingBytes)
    }.toString(2)

    companion object {
        fun fromJson(raw: String): ProfileConfig {
            val j = JSONObject(raw)
            return ProfileConfig(
                name = j.optString("name", "Perfil USA"),
                host = j.optString("host", ""),
                port = j.optInt("port", 5300),
                username = j.optString("username", ""),
                password = j.optString("password", ""),
                keepAliveSec = j.optInt("keepAliveSec", 20),
                mtu = j.optInt("mtu", 1380),
                dns = j.optString("dns", "8.8.8.8"),
                obfsPaddingBytes = j.optInt("obfsPaddingBytes", 0)
            )
        }
    }
}
