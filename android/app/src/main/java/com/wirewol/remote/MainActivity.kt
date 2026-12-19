package com.wirewol.remote

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.snackbar.Snackbar
import java.text.DateFormat
import java.util.Date

/**
 * WireWOL 리모컨 화면 — 버튼 네 개(PC 켜기/PC 끄기/와이어가드 켜기/와이어가드
 * 끄기)와 상태 표시가 전부인 화면. 연결 정보/WireGuard 설정 스캔, MAC 수동
 * 입력, 원격 WOL 설정, 초기화처럼 자주 쓰지 않는 것들은 [SettingsActivity]로
 * 분리했다.
 *
 * 와이어가드는 하나의 토글 버튼이 아니라 PC 켜기/끄기처럼 켜기·끄기 버튼을
 * 따로 둔다 — 리모컨의 다른 버튼들과 마찬가지로 사용자가 누른 상태를 그대로
 * 유지한다(이 액티비티의 onStart/onStop에 걸어 자동으로 올리고 내리지 않음).
 * 앱 전체가 백그라운드로 가면/돌아오면 켜고 끄는 것은 [WireWolApplication]이
 * 담당한다.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var rootView: View
    private lateinit var statusPowerText: TextView
    private lateinit var statusHostText: TextView
    private lateinit var statusMacText: TextView
    private lateinit var statusWireGuardText: TextView
    private lateinit var statusShutdownText: TextView
    private lateinit var versionText: TextView

    private lateinit var pairingConfig: PairingConfig
    private lateinit var routerWol: RouterWol
    private lateinit var wireGuard: WireGuardController
    private lateinit var autoShutdown: AutoShutdownConfig
    private val companionClient = CompanionClient()
    private val handler = Handler(Looper.getMainLooper())

    // VPN 권한 승인 후 실행할 작업 — "와이어가드 켜기" 버튼(항상 updateStatus로
    // 마무리)과 ensureConnectivity의 자동 연결(원래 하려던 작업을 이어서 실행)이
    // 이 런처 하나를 공유하므로, 승인 시점에 어느 쪽을 마저 할지 여기 담아둔다.
    private var pendingAfterVpnPermission: (() -> Unit)? = null

    // PC 켜기 버튼을 누른 뒤 전원이 켜졌는지 5초마다 재확인하는 폴링 콜백 —
    // 화면을 벗어나면(onPause) 죽은 액티비티를 참조하지 않도록 반드시 멈춘다.
    private var powerPollRunnable: Runnable? = null

    // 리모컨 화면이 떠 있는 동안 PC 전원 상태를 5초마다 자동으로 재확인하는
    // 콜백 — 버튼을 누르지 않고 화면만 보고 있어도 상태가 최신으로 유지되게
    // 한다. powerPollRunnable과 마찬가지로 onPause에서 반드시 멈춘다.
    private var autoRefreshRunnable: Runnable? = null
    private var tunnelRefreshInFlight = false

    // PC 끄기가 성공한 뒤 PC가 실제로 꺼졌는지(ping 무응답) 확인되면 그때
    // 와이어가드를 끄기 위한 감시 콜백 — 종료 취소, 와이어가드 켜기/끄기, PC
    // 켜기를 누르면 감시 자체를 해제한다(clearWireGuardOffWatch).
    private var wireGuardOffWatchRunnable: Runnable? = null
    private var wireGuardOffWatchInFlight = false

    // 화면을 켜둔 채로 예약 시각이 지나면 "예약된 종료" 표시줄을 스스로
    // 숨기기 위한 콜백 — 없으면 onResume 전까지 이미 꺼진 PC에 대해 "탭하여
    // 취소"가 계속 남는다. onPause에서 멈추고 onResume에서 다시 건다.
    private var shutdownStatusExpiryRunnable: Runnable? = null

    // 예약된 종료 시각(epoch millis)만 담는 평범한 prefs — 민감 정보가 아니고,
    // 앱을 나갔다 돌아와도(집 밖에서 예약해두고 나중에 확인하는 경우가 있으므로)
    // "예약된 종료" 표시줄을 계속 보여주기 위해 액티비티 밖에 남겨둔다.
    private val shutdownPrefs by lazy { getSharedPreferences("shutdown_prefs", Context.MODE_PRIVATE) }

    // 화면이 앞으로 나온(onResume) 뒤 전원 상태를 실제로 한 번이라도
    // 확인했는지 — 그 첫 확인 때만 "확인 중..."을 보여주고(백그라운드에
    // 있던 동안의 낡은 상태를 그대로 보여주지 않도록), 그 이후(자동 재확인/
    // PC 켜기 폴링 등 반복 확인)에는 결과가 올 때까지 직전 상태를 그대로
    // 유지한 채 조용히 확인하다가 값이 나오면 그때 갱신한다.
    private var hasCheckedPowerOnce = false

    // 자동 재확인(onResult 없는 호출)이 이전 요청의 타임아웃보다 자주 돌면
    // 요청이 계속 쌓이므로, 아직 응답을 기다리는 중이면 새로 보내지 않는다.
    private var powerCheckInFlight = false

    private val vpnPermissionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val after = pendingAfterVpnPermission
        pendingAfterVpnPermission = null
        Thread {
            val ok = wireGuard.bringUp()
            if (ok && after != null) waitForTunnelReady()
            handler.post {
                if (!ok) Toast.makeText(this, R.string.wireguard_failed, Toast.LENGTH_LONG).show()
                refreshWireGuardStatus()
                if (after != null) after() else updateStatus()
            }
        }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        pairingConfig = PairingConfig(this)
        routerWol = RouterWol(this)
        wireGuard = WireGuardController(this)
        autoShutdown = AutoShutdownConfig(this)

        rootView = findViewById(R.id.root)
        statusPowerText = findViewById(R.id.statusPowerText)
        statusHostText = findViewById(R.id.statusHostText)
        statusMacText = findViewById(R.id.statusMacText)
        statusWireGuardText = findViewById(R.id.statusWireGuardText)
        statusShutdownText = findViewById(R.id.statusShutdownText)
        versionText = findViewById(R.id.versionText)
        versionText.text = getString(R.string.version_label, BuildConfig.VERSION_NAME)

        findViewById<Button>(R.id.powerOnButton).setOnClickListener { onPowerOnClicked() }
        findViewById<Button>(R.id.powerOffButton).setOnClickListener { onPowerOffClicked() }
        findViewById<Button>(R.id.scheduleShutdownButton).setOnClickListener { onScheduleShutdownClicked() }
        findViewById<Button>(R.id.wireGuardOnButton).setOnClickListener { onWireGuardOnClicked() }
        findViewById<Button>(R.id.wireGuardOffButton).setOnClickListener { onWireGuardOffClicked() }
        findViewById<Button>(R.id.settingsButton).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        // 설정 화면에서 연결 정보/WireGuard/MAC을 바꾸고 돌아왔을 수 있으니
        // 매번 다시 읽는다.
        hasCheckedPowerOnce = false
        updateStatus()
        // 앱이 백그라운드에 있는 동안 꺼뒀던 와이어가드를 WireWolApplication이
        // 지금 막 비동기로 되살리는 중일 수 있다 — 그 결과를 놓치지 않도록
        // 잠깐 뒤에 와이어가드 상태만 한 번 더 확인한다.
        handler.postDelayed({ refreshWireGuardStatus() }, WIREGUARD_STATUS_RECHECK_DELAY_MS)
        startAutoRefresh()
        // 앱 프로세스가 죽었다 살아난 경우에도 남아있는 감시를 이어간다.
        // onPause에서 멈추지 않는 이유: PC 종료는 보통 앱을 내려둔 사이에
        // 일어나므로, 화면을 벗어났다고 감시를 멈추면 터널이 계속 남는다.
        resumeWireGuardOffWatch()
        resumeAutoShutdownWait()
    }

    override fun onPause() {
        super.onPause()
        stopPowerOnPolling()
        stopAutoRefresh()
        stopShutdownStatusExpiry()
    }

    private fun startAutoRefresh() {
        stopAutoRefresh()
        val runnable = object : Runnable {
            override fun run() {
                // PC 켜기 폴링이 이미 돌고 있으면 같은 요청이 중복되니 건너뛴다.
                if (powerPollRunnable == null) {
                    checkPowerStatus(pairingConfig.load())
                }
                refreshTunnelForNetwork()
                handler.postDelayed(this, AUTO_REFRESH_INTERVAL_MS)
            }
        }
        autoRefreshRunnable = runnable
        handler.postDelayed(runnable, AUTO_REFRESH_INTERVAL_MS)
    }

    // 터널이 켜진 채로 망이 바뀌면(예: 집에 들어옴) 터널이 맡을 주소를 다시 맞춘다 — 집
    // 안이면 끈다(켜 둔 채면 PC 접속이 공유기를 한 바퀴 돌아야 한다).
    private fun refreshTunnelForNetwork() {
        if (tunnelRefreshInFlight || !wireGuard.isUp()) return
        tunnelRefreshInFlight = true
        Thread {
            val changed = wireGuard.refreshForNetwork()
            handler.post {
                tunnelRefreshInFlight = false
                if (changed) refreshWireGuardStatus()
            }
        }.start()
    }

    private fun stopAutoRefresh() {
        autoRefreshRunnable?.let { handler.removeCallbacks(it) }
        autoRefreshRunnable = null
    }

    private fun updateStatus() {
        val pairing = pairingConfig.load()
        statusHostText.text = if (pairing != null) {
            getString(R.string.status_target, pairing.host, pairing.port)
        } else {
            getString(R.string.status_target_missing)
        }

        val mac = pairingConfig.loadMac()
        statusMacText.text = if (mac.isNotBlank()) getString(R.string.status_mac, mac) else getString(R.string.status_mac_missing)

        refreshWireGuardStatus()

        checkPowerStatus(pairing)
        updatePendingShutdownStatus()
    }

    private fun refreshWireGuardStatus() {
        statusWireGuardText.text = when {
            !wireGuard.hasConfig() -> getString(R.string.status_wireguard_missing)
            wireGuard.isUp() -> getString(R.string.status_wireguard_up)
            else -> getString(R.string.status_wireguard_down)
        }
    }

    // PC 전원 상태 표시 — 네트워크 종류를 따지지 않고 컴패니언 서버에 곧장
    // 핑을 시도한다(같은 LAN이든 WireGuard 터널이든 도달 가능하면 응답이 온다;
    // 도달 불가능하면 그냥 "확인 불가"로 뭉뚱그려 보여준다).
    private fun checkPowerStatus(pairing: PairingConfig.Info?, onResult: ((Boolean) -> Unit)? = null) {
        // 연결 정보/네트워크가 없어 확인 자체를 못 한 경우는 다시 확인이
        // 가능해졌을 때의 첫 시도에 "확인 중..."이 뜨도록 확인 이력을 되돌린다.
        if (pairing == null) {
            hasCheckedPowerOnce = false
            setPowerStatus(R.string.status_power_pairing_missing, R.color.ww_hint)
            onResult?.invoke(false)
            return
        }
        if (!hasAnyNetwork()) {
            hasCheckedPowerOnce = false
            setPowerStatus(R.string.status_power_no_network, R.color.ww_hint)
            onResult?.invoke(false)
            return
        }
        // 이전 요청이 아직 진행 중이라 새로 보내지 않는 경우에도 첫 확인이면
        // "확인 중..."은 띄워둔다(그 요청의 결과가 곧 이 표시를 덮어쓴다).
        if (!hasCheckedPowerOnce) {
            setPowerStatus(R.string.status_power_checking, R.color.ww_hint)
        }
        if (onResult == null && powerCheckInFlight) return
        powerCheckInFlight = true
        val config = CompanionClient.Config(pairing.host, pairing.port, pairing.token)
        Thread {
            routeForCompanion(config)
            val result = companionClient.ping(config)
            handler.post {
                powerCheckInFlight = false
                hasCheckedPowerOnce = true
                when (result) {
                    is CompanionClient.Result.Success -> {
                        setPowerStatus(R.string.status_power_on, R.color.ww_accent_green)
                        onResult?.invoke(true)
                    }
                    is CompanionClient.Result.Failure -> {
                        // 집 밖에서 와이어가드 없이 응답이 없는 건 PC가 꺼졌다는 뜻이
                        // 아니다 — "꺼짐"으로 단정하지 않고 확인 불가로 구분해 보여준다.
                        if (wireGuard.hasConfig() && !wireGuard.isUp()) {
                            setPowerStatus(R.string.status_power_unreachable_wireguard_off, R.color.ww_hint)
                        } else {
                            setPowerStatus(R.string.status_power_off, R.color.ww_accent_red)
                        }
                        onResult?.invoke(false)
                    }
                }
            }
        }.start()
    }

    // PC 켜기 버튼을 누른 직후부터 컴패니언이 응답할 때까지(부팅 완료까지)
    // 전원 상태를 재확인한다 — 처음 FAST_POLL_DURATION_MS 동안은 1초 간격으로
    // 빠르게 확인하고(절전 모드에서 깨는 경우처럼 금방 켜질 수도 있어서),
    // 그 이후에는(완전 종료 상태에서 부팅하는 경우처럼 시간이 걸릴 때) 5초
    // 간격으로 늦춰 불필요한 요청을 줄인다. 켜진 것을 확인하면 스스로 멈춘다.
    private fun startPowerOnPolling(pairing: PairingConfig.Info) {
        stopPowerOnPolling()
        val startedAt = System.currentTimeMillis()
        val runnable = object : Runnable {
            override fun run() {
                checkPowerStatus(pairing) { isOn ->
                    if (!isOn) {
                        val elapsed = System.currentTimeMillis() - startedAt
                        val nextInterval = if (elapsed < FAST_POWER_ON_POLL_DURATION_MS) {
                            FAST_POWER_ON_POLL_INTERVAL_MS
                        } else {
                            POWER_ON_POLL_INTERVAL_MS
                        }
                        handler.postDelayed(this, nextInterval)
                    } else {
                        powerPollRunnable = null
                        scheduleAutoShutdownIfPending(pairing)
                    }
                }
            }
        }
        powerPollRunnable = runnable
        handler.postDelayed(runnable, FAST_POWER_ON_POLL_INTERVAL_MS)
    }

    private fun stopPowerOnPolling() {
        powerPollRunnable?.let { handler.removeCallbacks(it) }
        powerPollRunnable = null
    }

    private fun setPowerStatus(textRes: Int, colorRes: Int) {
        statusPowerText.text = getString(textRes)
        statusPowerText.setTextColor(ContextCompat.getColor(this, colorRes))
    }

    // 컴패니언 요청 직전에 경로를 맞춘다 — 터널이 떠 있으면 묶음을 풀어 터널을 타게 하고,
    // 아니면 PC에 닿는 로컬망에 묶는다(LocalNetworkBinder). 백그라운드 스레드에서 호출할 것.
    private fun routeForCompanion(config: CompanionClient.Config) {
        if (wireGuard.isUp()) {
            LocalNetworkBinder.unbind(this)
        } else {
            LocalNetworkBinder.bindIfReachable(this, config.host, config.port.toIntOrNull() ?: 0)
        }
    }

    private fun hasAnyNetwork(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        val network = cm.activeNetwork ?: return false
        return cm.getNetworkCapabilities(network) != null
    }

    // WireGuard가 없거나 이미 켜져 있으면 곧바로 onReady를 실행한다. 그 외의
    // 경우엔 WireGuard 없이 컴패니언 포트로 짧게(1.5초) 직접 연결을 찔러봐서
    // 지금 집 안(또는 이미 도달 가능한 상태)인지 확인한다 — SSID 비교 대신
    // 이 방식을 쓰는 이유는 위치 권한이 필요 없고, "실제로 닿는가"만 보므로
    // 같은 이름의 다른 네트워크에 속을 일도 없기 때문이다. 도달하면(내부)
    // 그대로 진행하고, 안 되면(외부) 와이어가드를 자동으로 켠 뒤 진행한다.
    // PC 켜기/끄기처럼 컴패니언과 통신이 필요한 동작 앞에 이 함수를 거치면,
    // 매번 손으로 와이어가드부터 켜야 하는 수고를 없앨 수 있다.
    private fun ensureConnectivity(onReady: () -> Unit) {
        if (!wireGuard.hasConfig() || wireGuard.isUp()) {
            onReady()
            return
        }
        val pairing = pairingConfig.load()
        if (pairing == null) {
            onReady()
            return
        }
        Thread {
            // 터널 없이 로컬망(와이파이)으로 실제로 PC에 닿으면(집 안) 터널이 필요 없다 — 닿는
            // 망에 앱을 묶어 두므로 기본 네트워크가 모바일 데이터여도 이후 요청이 그 망을 탄다.
            val reachable = wireGuard.routesForPairing().isEmpty() ||
                LocalNetworkBinder.bindIfReachable(this, pairing.host, pairing.port.toIntOrNull() ?: 0) ||
                NetworkProbe.isReachableDirectly(pairing.host, pairing.port.toIntOrNull() ?: 0)
            handler.post {
                if (reachable) {
                    onReady()
                    return@post
                }
                Toast.makeText(this, R.string.wireguard_auto_connecting, Toast.LENGTH_SHORT).show()
                val prepareIntent = VpnService.prepare(this)
                if (prepareIntent != null) {
                    pendingAfterVpnPermission = onReady
                    vpnPermissionLauncher.launch(prepareIntent)
                } else {
                    Thread {
                        val ok = wireGuard.bringUp()
                        if (ok) waitForTunnelReady()
                        handler.post {
                            if (!ok) Toast.makeText(this, R.string.wireguard_auto_connect_failed, Toast.LENGTH_SHORT).show()
                            refreshWireGuardStatus()
                            onReady()
                        }
                    }.start()
                }
            }
        }.start()
    }

    // bringUp()이 반환된 직후엔 VPN 라우팅 전환과 핸드셰이크가 아직 끝나지
    // 않아, 곧바로 보낸 공유기 원격 WOL 요청이 실패하는 경우가 있다 —
    // mobile-hub-viewer_v(probeLoop)와 똑같이 터널을 올린 뒤 컴패니언에
    // 3초짜리 연결 시도를 한 번 거치고 나서 다음 동작으로 넘어간다. 결과는
    // 보지 않는다(PC가 꺼져 있으면 실패하는 게 정상이라, 이 시도는 터널이
    // 자리 잡을 시간을 버는 용도일 뿐이다). 백그라운드 스레드에서만 호출할 것.
    private fun waitForTunnelReady() {
        val pairing = pairingConfig.load() ?: return
        NetworkProbe.isReachableDirectly(pairing.host, pairing.port.toIntOrNull() ?: 0, TUNNEL_SETTLE_PROBE_TIMEOUT_MS)
    }

    // PC가 꺼져있어도 눌러서 깨울 수 있도록 매직 패킷을 보낸다(Wake-on-LAN).
    // 폰이 PC와 같은 LAN(와이파이)에 있거나, WireGuard로 붙어있어 패킷이
    // 도달할 수 있어야 한다.
    //
    // ensureConnectivity보다 먼저 한 번 보내는 이유: PC가 꺼져 있으면 집 안에
    // 있어도 컴패니언 포트 탐지가 실패해 와이어가드가 자동으로 켜지는데, 그
    // 뒤에는 브로드캐스트가 와이파이가 아니라 터널로 빠져 집 LAN에 닿지 않는다.
    private fun onPowerOnClicked() {
        val mac = pairingConfig.loadMac()
        if (mac.isBlank()) {
            Toast.makeText(this, R.string.mac_missing_for_wake, Toast.LENGTH_LONG).show()
            return
        }
        // 다시 켜려는 참이니 이전 종료의 "확인 후 와이어가드 끄기" 감시가
        // 켜기 흐름 중에 터널을 끊지 않도록 해제한다.
        clearWireGuardOffWatch()
        if (autoShutdown.enabled) {
            shutdownPrefs.edit().putLong(KEY_AUTO_SHUTDOWN_WAIT_FROM, System.currentTimeMillis()).apply()
        } else {
            shutdownPrefs.edit().remove(KEY_AUTO_SHUTDOWN_WAIT_FROM).apply()
        }
        sendWakeOnLan(mac)
        ensureConnectivity {
            sendWakeOnLan(mac)
            Toast.makeText(this, R.string.wake_sent, Toast.LENGTH_SHORT).show()
            triggerRemoteWakeIfConfigured(mac)
            pairingConfig.load()?.let { startPowerOnPolling(it) }
        }
    }

    // 255.255.255.255(제한 브로드캐스트)는 라우터를 넘지 못해 와이어가드
    // 터널로는 절대 집 LAN에 닿지 않는다 — 그래서 PC 주소 기준 /24 대역의
    // 지정 브로드캐스트(x.x.x.255)와 PC 주소 자체(유니캐스트, 공유기에 ARP가
    // 남아있는 동안 유효)로도 함께 보낸다. 어느 쪽이 통할지는 공유기 설정에
    // 달려 있어 전부 보내는 편이 낫다.
    private fun sendWakeOnLan(mac: String) {
        val host = pairingConfig.load()?.host
        Thread {
            val packet = try {
                val macBytes = mac.split(Regex("[:\\-]")).map { it.toInt(16).toByte() }.toByteArray()
                require(macBytes.size == 6)
                ByteArray(6 + 16 * 6).also { packet ->
                    for (i in 0 until 6) packet[i] = 0xFF.toByte()
                    for (i in 6 until packet.size step 6) macBytes.copyInto(packet, i)
                }
            } catch (e: Exception) {
                android.util.Log.e("WireWOL", "MAC 주소 형식 오류", e)
                return@Thread
            }
            val targets = mutableListOf("255.255.255.255")
            val octets = host?.split(".")
            if (host != null && octets != null && octets.size == 4 && octets.all { it.toIntOrNull() in 0..255 }) {
                targets += "${octets[0]}.${octets[1]}.${octets[2]}.255"
                targets += host
            }
            try {
                java.net.DatagramSocket().use { socket ->
                    socket.broadcast = true
                    for (target in targets) {
                        try {
                            val address = java.net.InetAddress.getByName(target)
                            socket.send(java.net.DatagramPacket(packet, packet.size, address, 9))
                        } catch (e: Exception) {
                            android.util.Log.w("WireWOL", "매직 패킷 전송 실패: $target", e)
                        }
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("WireWOL", "매직 패킷 전송 실패", e)
            }
        }.start()
    }

    // "PC 켜기 후 자동 종료" 대기 — PC 켜기를 누른 시각을 prefs에 남겨두고, 전원
    // 폴링이 켜짐을 확인하는 순간 자동 예약을 건다. 폴링은 화면을 벗어나면
    // 멈추므로(onPause), 켜기만 눌러두고 앱을 내렸다가 돌아온 경우에도 대기
    // 시간 안이면 onResume에서 폴링을 다시 시작해 이어서 확인한다.
    private fun resumeAutoShutdownWait() {
        val waitFrom = shutdownPrefs.getLong(KEY_AUTO_SHUTDOWN_WAIT_FROM, 0L)
        if (waitFrom == 0L) return
        val pairing = pairingConfig.load()
        if (pairing == null || !autoShutdown.enabled ||
            System.currentTimeMillis() - waitFrom > AUTO_SHUTDOWN_WAIT_TIMEOUT_MS
        ) {
            shutdownPrefs.edit().remove(KEY_AUTO_SHUTDOWN_WAIT_FROM).apply()
            return
        }
        if (powerPollRunnable == null) startPowerOnPolling(pairing)
    }

    // 켜짐이 확인되면 설정된 시간 뒤로 종료를 예약한다. 사용자가 이미 걸어둔
    // 예약(예약 끄기 등)이 남아있으면 그쪽을 존중해 덮어쓰지 않는다. 방금 ping이
    // 성공한 직후라 연결 확인(ensureConnectivity)이나 깨우기 재시도는 필요 없다.
    private fun scheduleAutoShutdownIfPending(pairing: PairingConfig.Info) {
        val waitFrom = shutdownPrefs.getLong(KEY_AUTO_SHUTDOWN_WAIT_FROM, 0L)
        if (waitFrom == 0L) return
        shutdownPrefs.edit().remove(KEY_AUTO_SHUTDOWN_WAIT_FROM).apply()
        if (!autoShutdown.enabled || System.currentTimeMillis() - waitFrom > AUTO_SHUTDOWN_WAIT_TIMEOUT_MS) return
        if (shutdownPrefs.getLong(KEY_PENDING_SHUTDOWN, 0L) > System.currentTimeMillis()) return
        val delaySeconds = autoShutdown.delayMinutes * 60
        val config = CompanionClient.Config(pairing.host, pairing.port, pairing.token)
        Thread {
            routeForCompanion(config)
            val result = companionClient.shutdown(config, delaySeconds)
            handler.post {
                when (result) {
                    is CompanionClient.Result.Success -> {
                        val targetMillis = recordScheduledShutdown(delaySeconds)
                        val timeLabel = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(targetMillis))
                        Toast.makeText(this, getString(R.string.auto_shutdown_scheduled, timeLabel), Toast.LENGTH_LONG).show()
                    }
                    is CompanionClient.Result.Failure ->
                        Toast.makeText(this, getString(R.string.auto_shutdown_failed, result.message), Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun triggerRemoteWakeIfConfigured(mac: String) {
        val config = routerWol.loadConfig() ?: return
        Thread {
            val result = routerWol.triggerRemoteWake(config, mac)
            handler.post {
                when (result) {
                    is RouterWol.Result.Success ->
                        Toast.makeText(this, R.string.router_wol_sent, Toast.LENGTH_SHORT).show()
                    is RouterWol.Result.Failure ->
                        Toast.makeText(this, getString(R.string.router_wol_failed, result.message), Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    // PC 끄기 — WireWOL 컴패니언(wirewol.pyw)에 종료 명령을 보낸다. 서버가
    // 곧바로 끄지 않고 10초 지연 후 종료를 예약하므로, 그사이 Snackbar의
    // "취소" 액션으로 되돌릴 수 있다(오조작으로 저장 안 된 작업이 날아가는
    // 것을 막기 위한 안전장치 — mobile-hub-viewer_v의 종료 API와 동일한 이유).
    private fun onPowerOffClicked() {
        val pairing = pairingConfig.load()
        if (pairing == null) {
            Toast.makeText(this, R.string.pairing_missing, Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.shutdown_confirm_title)
            .setMessage(R.string.shutdown_confirm_message)
            .setPositiveButton(R.string.shutdown_confirm_ok) { _, _ -> requestShutdown(pairing, null) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // 예약 끄기 — 시각을 직접 고르는 대신, 타이머처럼 "몇 시간 몇 분 후"를
    // 골라서 그만큼 뒤에 PC가 꺼지도록 예약한다.
    private fun onScheduleShutdownClicked() {
        val pairing = pairingConfig.load()
        if (pairing == null) {
            Toast.makeText(this, R.string.pairing_missing, Toast.LENGTH_LONG).show()
            return
        }
        val padding = (24 * resources.displayMetrics.density).toInt()
        val hourPicker = NumberPicker(this).apply {
            minValue = 0
            maxValue = 23
            value = 0
        }
        val minutePicker = NumberPicker(this).apply {
            minValue = 0
            maxValue = 59
            value = 30
        }
        val hourLabel = TextView(this).apply {
            text = getString(R.string.schedule_shutdown_hours_label)
            gravity = Gravity.CENTER
            setPadding(padding / 4, 0, padding / 2, 0)
        }
        val minuteLabel = TextView(this).apply {
            text = getString(R.string.schedule_shutdown_minutes_label)
            gravity = Gravity.CENTER
            setPadding(padding / 4, 0, 0, 0)
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(padding, padding / 2, padding, 0)
            addView(hourPicker)
            addView(hourLabel)
            addView(minutePicker)
            addView(minuteLabel)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.schedule_shutdown_confirm_title)
            .setView(row)
            .setPositiveButton(R.string.schedule_shutdown_confirm_ok) { _, _ ->
                val delaySeconds = hourPicker.value * 3600 + minutePicker.value * 60
                if (delaySeconds <= 0) {
                    Toast.makeText(this, R.string.schedule_shutdown_zero, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                requestShutdown(pairing, delaySeconds)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // delaySeconds가 null이면 컴패니언 기본 지연(10초, 즉시 끄기)을 그대로
    // 쓰고, 값이 있으면 그만큼 뒤로 예약한다.
    private fun requestShutdown(pairing: PairingConfig.Info, delaySeconds: Int?) {
        ensureConnectivity {
            Toast.makeText(this, R.string.shutdown_requesting, Toast.LENGTH_SHORT).show()
            attemptShutdown(pairing, delaySeconds, allowWakeRetry = true)
        }
    }

    // 컴패니언이 응답하지 않으면(PC가 절전 상태라 서버 프로세스 자체가
    // 멈춰있는 경우일 수 있음) 매직 패킷으로 깨운 뒤 딱 한 번만 더 재시도한다
    // — 절전이 아니라 진짜 꺼져있거나 페어링이 잘못된 경우엔 매직 패킷을
    // 보내도 응답이 오지 않으니 wakeThenRetryShutdown의 타임아웃에서 그대로
    // 실패로 끝난다.
    private fun attemptShutdown(pairing: PairingConfig.Info, delaySeconds: Int?, allowWakeRetry: Boolean) {
        val config = CompanionClient.Config(pairing.host, pairing.port, pairing.token)
        Thread {
            routeForCompanion(config)
            val result = companionClient.shutdown(config, delaySeconds)
            handler.post {
                when (result) {
                    is CompanionClient.Result.Success -> onShutdownScheduled(delaySeconds ?: QUICK_SHUTDOWN_SECONDS)
                    is CompanionClient.Result.Failure -> {
                        val mac = pairingConfig.loadMac()
                        if (allowWakeRetry && mac.isNotBlank()) {
                            wakeThenRetryShutdown(pairing, mac, delaySeconds)
                        } else {
                            Toast.makeText(this, getString(R.string.shutdown_failed, result.message), Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }.start()
    }

    // PC가 절전 상태일 때는 매직 패킷을 하드웨어(랜카드)가 직접 받아 깨우는
    // 것만 가능하고, 컴패니언 서버는 OS가 완전히 깨어난 뒤에야 다시 요청에
    // 응답할 수 있다 — 그래서 깨운 뒤 서버가 살아날 때까지 짧은 간격으로
    // ping을 재시도하다가, 응답이 오는 즉시 종료 요청을 다시 보낸다.
    private fun wakeThenRetryShutdown(pairing: PairingConfig.Info, mac: String, delaySeconds: Int?) {
        sendWakeOnLan(mac)
        triggerRemoteWakeIfConfigured(mac)
        val config = CompanionClient.Config(pairing.host, pairing.port, pairing.token)
        val startedAt = System.currentTimeMillis()
        val runnable = object : Runnable {
            override fun run() {
                Thread {
                    routeForCompanion(config)
                    val result = companionClient.ping(config)
                    handler.post {
                        when (result) {
                            is CompanionClient.Result.Success -> attemptShutdown(pairing, delaySeconds, allowWakeRetry = false)
                            is CompanionClient.Result.Failure -> {
                                if (System.currentTimeMillis() - startedAt < WAKE_RETRY_TIMEOUT_MS) {
                                    handler.postDelayed(this, WAKE_RETRY_POLL_INTERVAL_MS)
                                } else {
                                    Toast.makeText(this@MainActivity, R.string.shutdown_wake_timeout, Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    }
                }.start()
            }
        }
        handler.postDelayed(runnable, WAKE_RETRY_POLL_INTERVAL_MS)
    }

    private fun onShutdownScheduled(delaySeconds: Int) {
        val targetMillis = recordScheduledShutdown(delaySeconds)
        if (delaySeconds <= QUICK_SHUTDOWN_SECONDS) {
            showShutdownScheduledSnackbar()
        } else {
            val timeLabel = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(targetMillis))
            Toast.makeText(this, getString(R.string.shutdown_scheduled_at, timeLabel), Toast.LENGTH_LONG).show()
        }
    }

    // 예약 시각을 남겨 상태 카드에 표시하고 종료 확인 후 와이어가드 끄기 감시를
    // 건다 — PC 끄기/예약 끄기/자동 종료 예약이 공통으로 거친다.
    private fun recordScheduledShutdown(delaySeconds: Int): Long {
        val targetMillis = System.currentTimeMillis() + delaySeconds * 1000L
        shutdownPrefs.edit().putLong(KEY_PENDING_SHUTDOWN, targetMillis).apply()
        updatePendingShutdownStatus()
        armWireGuardOffWatch(targetMillis)
        return targetMillis
    }

    // PC 끄기가 성공하면 와이어가드를 켜둔 경우에 한해 "종료 확인 후 와이어가드
    // 끄기" 감시를 건다. 예약 시각이 지나기 전에는 PC가 켜져 있는 게 정상이고
    // (그 사이 취소 요청이 터널로 나가야 한다), 시각이 됐다고 곧바로 끄면 PC
    // 쪽에서 종료가 취소/실패한 경우에도 터널이 끊기므로 — 예약 시각부터 ping을
    // 반복하다가 무응답(꺼짐)이 확인될 때만 끈다. 감시 시작 시각은 prefs에 남겨
    // 앱 프로세스가 죽었다 살아나도 onResume에서 이어서 감시한다.
    private fun armWireGuardOffWatch(targetMillis: Long) {
        clearWireGuardOffWatch()
        if (!wireGuard.hasConfig() || !wireGuard.isUp()) return
        shutdownPrefs.edit().putLong(KEY_WIREGUARD_OFF_WATCH_FROM, targetMillis).apply()
        resumeWireGuardOffWatch()
    }

    private fun resumeWireGuardOffWatch() {
        wireGuardOffWatchRunnable?.let { handler.removeCallbacks(it) }
        wireGuardOffWatchRunnable = null
        val watchFrom = shutdownPrefs.getLong(KEY_WIREGUARD_OFF_WATCH_FROM, 0L)
        if (watchFrom == 0L) return
        val runnable = object : Runnable {
            override fun run() {
                val pairing = pairingConfig.load()
                // 사용자가 그새 와이어가드를 직접 껐거나, 종료가 끝내 확인되지
                // 않으면(PC 쪽에서 취소 등) 감시를 그만둔다.
                if (pairing == null || !wireGuard.isUp() ||
                    System.currentTimeMillis() - watchFrom > WIREGUARD_OFF_WATCH_TIMEOUT_MS
                ) {
                    clearWireGuardOffWatch()
                    return
                }
                // 폰 자체가 네트워크를 잃은 건 PC 꺼짐의 근거가 아니다.
                if (!hasAnyNetwork() || wireGuardOffWatchInFlight) {
                    handler.postDelayed(this, WIREGUARD_OFF_WATCH_INTERVAL_MS)
                    return
                }
                wireGuardOffWatchInFlight = true
                val config = CompanionClient.Config(pairing.host, pairing.port, pairing.token)
                Thread {
                    routeForCompanion(config)
                    val result = companionClient.ping(config)
                    handler.post {
                        wireGuardOffWatchInFlight = false
                        if (wireGuardOffWatchRunnable !== this) return@post
                        when (result) {
                            is CompanionClient.Result.Success -> {
                                setPowerStatus(R.string.status_power_on, R.color.ww_accent_green)
                                handler.postDelayed(this, WIREGUARD_OFF_WATCH_INTERVAL_MS)
                            }
                            is CompanionClient.Result.Failure -> {
                                setPowerStatus(R.string.status_power_off, R.color.ww_accent_red)
                                clearWireGuardOffWatch()
                                Thread {
                                    wireGuard.bringDown()
                                    handler.post { refreshWireGuardStatus() }
                                }.start()
                            }
                        }
                    }
                }.start()
            }
        }
        wireGuardOffWatchRunnable = runnable
        handler.postDelayed(runnable, (watchFrom - System.currentTimeMillis()).coerceAtLeast(0L))
    }

    private fun clearWireGuardOffWatch() {
        wireGuardOffWatchRunnable?.let { handler.removeCallbacks(it) }
        wireGuardOffWatchRunnable = null
        shutdownPrefs.edit().remove(KEY_WIREGUARD_OFF_WATCH_FROM).apply()
    }

    private fun showShutdownScheduledSnackbar() {
        Snackbar.make(rootView, R.string.shutdown_scheduled, 10_000)
            .setAction(R.string.cancel) { cancelPendingShutdown() }
            .show()
    }

    // 예약된 종료가 남아있으면 상태 카드에 시각과 함께 보여준다 — 예약 지연이
    // 길면(수 분~수 시간) 10초짜리 Snackbar가 사라진 뒤에도 취소할 방법이
    // 있어야 하므로, 화면을 다시 열 때마다(onResume) 계속 확인한다.
    private fun updatePendingShutdownStatus() {
        stopShutdownStatusExpiry()
        val target = shutdownPrefs.getLong(KEY_PENDING_SHUTDOWN, 0L)
        val remaining = target - System.currentTimeMillis()
        if (remaining <= 0) {
            statusShutdownText.visibility = View.GONE
            if (target != 0L) shutdownPrefs.edit().remove(KEY_PENDING_SHUTDOWN).apply()
            return
        }
        val timeLabel = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(target))
        statusShutdownText.text = getString(R.string.status_shutdown_scheduled, timeLabel)
        statusShutdownText.visibility = View.VISIBLE
        statusShutdownText.setOnClickListener { cancelPendingShutdown() }
        val runnable = Runnable {
            shutdownStatusExpiryRunnable = null
            updatePendingShutdownStatus()
        }
        shutdownStatusExpiryRunnable = runnable
        handler.postDelayed(runnable, remaining)
    }

    private fun stopShutdownStatusExpiry() {
        shutdownStatusExpiryRunnable?.let { handler.removeCallbacks(it) }
        shutdownStatusExpiryRunnable = null
    }

    private fun cancelPendingShutdown() {
        val pairing = pairingConfig.load()
        if (pairing == null) {
            Toast.makeText(this, R.string.pairing_missing, Toast.LENGTH_LONG).show()
            return
        }
        val config = CompanionClient.Config(pairing.host, pairing.port, pairing.token)
        Thread {
            routeForCompanion(config)
            val result = companionClient.cancelShutdown(config)
            handler.post {
                when (result) {
                    is CompanionClient.Result.Success -> {
                        shutdownPrefs.edit().remove(KEY_PENDING_SHUTDOWN).apply()
                        clearWireGuardOffWatch()
                        Toast.makeText(this, R.string.shutdown_cancelled, Toast.LENGTH_SHORT).show()
                        updatePendingShutdownStatus()
                    }
                    is CompanionClient.Result.Failure ->
                        Toast.makeText(this, getString(R.string.shutdown_cancel_failed, result.message), Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    // 와이어가드 버튼을 직접 누르면 사용자의 선택이 우선이다 — 남아있던 "종료
    // 확인 후 끄기" 감시가 나중에 터널을 끊지 않도록 해제한다.
    private fun onWireGuardOnClicked() {
        clearWireGuardOffWatch()
        if (!wireGuard.hasConfig()) {
            Toast.makeText(this, R.string.wireguard_missing, Toast.LENGTH_SHORT).show()
            return
        }
        if (wireGuard.isUp()) {
            updateStatus()
            return
        }
        // 터널은 PC 대역만 맡으므로(SplitTunnel) PC가 등록돼 있어야 하고, PC와 같은 망이면 필요 없다.
        if (pairingConfig.load() == null) {
            Toast.makeText(this, R.string.pairing_missing, Toast.LENGTH_LONG).show()
            return
        }
        Thread {
            val home = wireGuard.routesForPairing().isEmpty()
            handler.post {
                if (home) {
                    Toast.makeText(this, R.string.wireguard_not_needed, Toast.LENGTH_LONG).show()
                } else {
                    startWireGuard()
                }
            }
        }.start()
    }

    private fun startWireGuard() {
        Toast.makeText(this, R.string.wireguard_connecting, Toast.LENGTH_SHORT).show()
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            Thread {
                val ok = wireGuard.bringUp()
                handler.post {
                    if (!ok) Toast.makeText(this, R.string.wireguard_failed, Toast.LENGTH_LONG).show()
                    updateStatus()
                }
            }.start()
        }
    }

    private fun onWireGuardOffClicked() {
        clearWireGuardOffWatch()
        if (!wireGuard.hasConfig() || !wireGuard.isUp()) {
            updateStatus()
            return
        }
        Thread {
            wireGuard.bringDown()
            handler.post { updateStatus() }
        }.start()
    }

    companion object {
        private const val QUICK_SHUTDOWN_SECONDS = 10
        private const val KEY_PENDING_SHUTDOWN = "pending_shutdown_at"
        private const val KEY_WIREGUARD_OFF_WATCH_FROM = "wireguard_off_watch_from"
        private const val KEY_AUTO_SHUTDOWN_WAIT_FROM = "auto_shutdown_wait_from"
        private const val AUTO_SHUTDOWN_WAIT_TIMEOUT_MS = 10 * 60_000L
        private const val WIREGUARD_OFF_WATCH_INTERVAL_MS = 5_000L
        private const val WIREGUARD_OFF_WATCH_TIMEOUT_MS = 10 * 60_000L
        private const val WIREGUARD_STATUS_RECHECK_DELAY_MS = 1200L
        private const val POWER_ON_POLL_INTERVAL_MS = 5_000L
        private const val FAST_POWER_ON_POLL_INTERVAL_MS = 1_000L
        private const val FAST_POWER_ON_POLL_DURATION_MS = 15_000L
        private const val AUTO_REFRESH_INTERVAL_MS = 5_000L
        private const val WAKE_RETRY_POLL_INTERVAL_MS = 1_000L
        private const val WAKE_RETRY_TIMEOUT_MS = 30_000L
        private const val TUNNEL_SETTLE_PROBE_TIMEOUT_MS = 3_000
    }
}
