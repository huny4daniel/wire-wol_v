package com.wirewol.remote

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * "지금 집 안인가 밖인가"를 SSID 비교 대신 실제 도달 여부로 판단한다 —
 * WireGuard 없이 컴패니언 포트로 짧게 TCP 연결을 찔러봐서 열리면 같은
 * LAN(또는 이미 다른 경로로 도달 가능한 상태)이라 "내부", 실패하면 "외부"로
 * 본다. SSID 비교는 위치 권한이 필요하고 같은 이름의 다른 네트워크에도
 * 속을 수 있는데, 이 방식은 권한이 필요 없고 "실제로 닿는가"만 보므로 더
 * 정확하다. 반드시 백그라운드 스레드에서 호출할 것(네트워크 I/O).
 */
object NetworkProbe {
    private const val TIMEOUT_MS = 1_500

    fun isReachableDirectly(host: String, port: Int, timeoutMs: Int = TIMEOUT_MS): Boolean {
        if (port <= 0) return false
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 터널이 켜져 있어도 터널을 거치지 않고, addr가 속한 대역에 직접 붙어 있는 망(보통
     * 와이파이)으로만 연결을 찔러본다 — "PC와 같은 대역이지만 실제로 집 안인가"를 가릴 때
     * 쓴다(외부 와이파이도 공유기 기본 대역이 같으면 대역만으로는 구분이 안 된다). 그런
     * 망이 없으면 false.
     */
    fun isReachableOnLocalNetwork(context: Context, addr: Inet4Address, port: Int, timeoutMs: Int = TIMEOUT_MS): Boolean {
        if (port <= 0) return false
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = localNetworkFor(cm, addr) ?: return false
        return try {
            network.socketFactory.createSocket().use { socket ->
                socket.connect(InetSocketAddress(addr, port), timeoutMs)
                true
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * PC(host:port)에 터널 없이 실제로 TCP가 닿는 로컬망을 찾는다 — PC와 같은 대역의 망을 먼저,
     * 그다음 대역이 달라도 와이파이·이더넷 망을 차례로 찔러본다(확장기·메시처럼 폰과 PC 대역이
     * 다른 집 안 구성). 사설 주소가 아니거나 닿는 망이 없으면 null.
     */
    fun findLocalNetworkReaching(context: Context, host: String, port: Int, timeoutMs: Int = TIMEOUT_MS): Network? {
        if (port <= 0) return null
        val addr = try {
            InetAddress.getAllByName(host).firstOrNull { it is Inet4Address } as Inet4Address?
        } catch (e: Exception) {
            null
        } ?: return null
        if (!addr.isSiteLocalAddress) return null
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val sameSubnet = sameSubnetNetworks(cm, addr)
        val candidates = sameSubnet + lanNetworks(cm).filter { it !in sameSubnet }
        return candidates.firstOrNull { network ->
            try {
                network.socketFactory.createSocket().use { socket ->
                    socket.connect(InetSocketAddress(addr, port), timeoutMs)
                    true
                }
            } catch (e: Exception) {
                false
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun nonVpnNetworks(cm: ConnectivityManager): List<Network> =
        cm.allNetworks.filter { network ->
            cm.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true
        }

    private fun sameSubnetNetworks(cm: ConnectivityManager, addr: Inet4Address): List<Network> {
        val target = toInt(addr)
        return nonVpnNetworks(cm).filter { network ->
            cm.getLinkProperties(network)?.linkAddresses.orEmpty().any { la ->
                val local = la.address as? Inet4Address ?: return@any false
                val mask = if (la.prefixLength <= 0) 0 else -1 shl (32 - la.prefixLength)
                ((toInt(local) xor target) and mask) == 0
            }
        }
    }

    private fun lanNetworks(cm: ConnectivityManager): List<Network> =
        nonVpnNetworks(cm).filter { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@filter false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        }

    private fun localNetworkFor(cm: ConnectivityManager, addr: Inet4Address): Network? {
        val target = toInt(addr)
        @Suppress("DEPRECATION")
        return cm.allNetworks.firstOrNull { network ->
            val caps = cm.getNetworkCapabilities(network)
            if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return@firstOrNull false
            cm.getLinkProperties(network)?.linkAddresses.orEmpty().any { la ->
                val local = la.address as? Inet4Address ?: return@any false
                val mask = if (la.prefixLength <= 0) 0 else -1 shl (32 - la.prefixLength)
                ((toInt(local) xor target) and mask) == 0
            }
        }
    }

    private fun toInt(a: Inet4Address): Int = a.address.fold(0) { n, b -> (n shl 8) or (b.toInt() and 0xFF) }
}

/**
 * 터널을 쓰지 않을 때, PC에 실제로 닿는 로컬망(집 와이파이)에 앱 프로세스 전체를 묶는다
 * (ConnectivityManager.bindProcessToNetwork) — 컴패니언 요청(OkHttp)과 매직 패킷 모두 그 망을
 * 탄다. 묶지 않으면 시스템 기본 네트워크가 모바일 데이터일 때(와이파이 '인터넷 없음', 모바일
 * 데이터 자동 전환, 다른 VPN) 같은 와이파이에 있어도 PC 사설 주소 요청이 모바일 데이터로
 * 나가 응답이 없다(mobile-hub-viewer_v에서 실제로 겪은 무한 로딩과 같은 문제). 터널을 올리기
 * 직전에는 반드시 unbind할 것(WireGuardController.bringUp이 한다) — 묶인 채면 PC 요청이
 * 터널을 우회한다. bind는 백그라운드 스레드에서 호출할 것.
 */
object LocalNetworkBinder {
    @Volatile
    private var bound: Network? = null

    /** 닿는 로컬망을 찾아 묶는다. 없으면 묶음을 푼다. 묶었으면 true. 이미 묶은 망이 살아 있으면 다시 찾지 않는다. */
    fun bindIfReachable(context: Context, host: String, port: Int): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        bound?.let { if (cm.getNetworkCapabilities(it) != null) return true }
        val network = NetworkProbe.findLocalNetworkReaching(context, host, port)
        set(cm, network)
        return network != null
    }

    fun unbind(context: Context) {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        set(cm, null)
    }

    @Synchronized
    private fun set(cm: ConnectivityManager, network: Network?) {
        if (network == bound) return
        try {
            cm.bindProcessToNetwork(network)
            bound = network
            Log.d("WireWolNet", if (network != null) "로컬망에 묶음: $network" else "로컬망 묶음 해제")
        } catch (e: Exception) {
            Log.e("WireWolNet", "망 묶기 실패", e)
        }
    }
}
