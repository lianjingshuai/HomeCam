package com.ljs.homecam

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

/** 网络工具：查找本机 Tailscale 虚拟局域网 IPv4（100.64.0.0/10 网段） */
object NetInfo {
    fun tailscaleIp(): String? {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (ni in Collections.list(ifaces)) {
                if (!ni.isUp) continue
                for (addr in Collections.list(ni.inetAddresses)) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        val parts = ip.split(".")
                        if (parts.size == 4) {
                            val a = parts[0].toIntOrNull() ?: -1
                            val b = parts[1].toIntOrNull() ?: -1
                            if (a == 100 && b in 64..127) return ip
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return null
    }
}
