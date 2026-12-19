package com.phonemirror.app.net

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 找手机当前局域网 IPv4。
 * 功能：优先 192.168，其次 10，再次 172，用来显示给用户，也用来只在这块网卡上听连接。
 * 返回值：找不到时是 null，比如没开 Wi-Fi。
 * 注意：不返回回环地址。
 */
object NetAddresses {
    fun preferredIpv4(): String? {
        val candidates = ArrayList<String>()
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        for (nif in interfaces) {
            if (!nif.isUp || nif.isLoopback) continue
            for (addr in nif.inetAddresses) {
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val host = addr.hostAddress ?: continue
                    candidates.add(host)
                }
            }
        }
        return candidates.firstOrNull { it.startsWith("192.168.") }
            ?: candidates.firstOrNull { it.startsWith("10.") }
            ?: candidates.firstOrNull { it.startsWith("172.") }
            ?: candidates.firstOrNull()
    }
}
