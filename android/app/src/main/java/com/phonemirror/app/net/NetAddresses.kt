package com.phonemirror.app.net

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 找手机当前局域网 IPv4。
 * 功能：优先 Wi-Fi 网卡，再按 192.168、10、172 挑选，用来显示给用户。
 * 返回值：找不到时是 null，比如没开 Wi-Fi。
 * 注意：不返回回环地址。VPN、蜂窝网卡上的地址不能给 Mac 连，要跳过。
 */
object NetAddresses {
    /**
     * 选出给 Mac 用的局域网地址。
     * 返回值是 IPv4 字符串。没有可用地址时返回 null。
     */
    fun preferredIpv4(): String? {
        val wifi = ArrayList<String>()
        val lan = ArrayList<String>()
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        for (nif in interfaces) {
            if (!nif.isUp || nif.isLoopback) continue
            val name = nif.name.lowercase()
            // VPN 和蜂窝地址 Mac 在同一个 Wi-Fi 里连不上
            if (name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("dummy") ||
                name.startsWith("rmnet") || name.contains("vpn")
            ) {
                continue
            }
            val wifiNic = name.startsWith("wlan") || name.startsWith("wifi") ||
                name.startsWith("swlan") || name.startsWith("ap")
            for (addr in nif.inetAddresses) {
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val host = addr.hostAddress ?: continue
                    if (wifiNic) wifi.add(host) else lan.add(host)
                }
            }
        }
        return pick(wifi) ?: pick(lan)
    }

    /**
     * 从一组地址里挑最像家里局域网的那个。
     * 参数 hosts 是候选 IPv4。空列表返回 null。
     */
    private fun pick(hosts: List<String>): String? {
        return hosts.firstOrNull { it.startsWith("192.168.") }
            ?: hosts.firstOrNull { it.startsWith("10.") }
            ?: hosts.firstOrNull { it.startsWith("172.") }
            ?: hosts.firstOrNull()
    }
}
