package com.hoeunworks.coupangbridge

import android.util.Log
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 네트워크 주소 탐색.
 * Tailscale 은 100.64.0.0/10 (CGNAT) 대역의 주소를 줍니다. 그 대역을 찾아 서버를
 * 그 주소에만 바인딩하면 같은 Wi-Fi 에 있는 다른 기기에서는 접근할 수 없습니다.
 */
object Net {

    private const val TAG = "Net"

    data class Iface(val name: String, val address: String)

    fun interfaces(): List<Iface> {
        val out = mutableListOf<Iface>()
        try {
            for (nif in NetworkInterface.getNetworkInterfaces() ?: return out) {
                if (!nif.isUp) continue
                for (addr in nif.inetAddresses) {
                    if (addr !is Inet4Address) continue
                    if (addr.isLoopbackAddress) continue
                    val host = addr.hostAddress ?: continue
                    out.add(Iface(nif.name, host))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "인터페이스 조회 실패: " + e.message)
        }
        return out
    }

    /** 100.64.0.0/10 대역 = Tailscale */
    fun isTailscaleAddress(ip: String): Boolean {
        val parts = ip.split(".")
        if (parts.size != 4) return false
        val first = parts[0].toIntOrNull() ?: return false
        val second = parts[1].toIntOrNull() ?: return false
        return first == 100 && second in 64..127
    }

    fun tailscaleAddresses(): List<String> =
        interfaces().map { it.address }.filter { isTailscaleAddress(it) }

    fun primaryTailscale(): String? = tailscaleAddresses().firstOrNull()

    fun describeAll(): String {
        val list = interfaces()
        if (list.isEmpty()) return "주소 없음"
        return list.joinToString("\n") { it.name + ": " + it.address }
    }
}
