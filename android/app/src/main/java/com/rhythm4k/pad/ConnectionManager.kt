package com.rhythm4k.pad

import android.content.Context
import android.net.wifi.WifiManager
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages USB-first automatic routing, seamless hot-swap between USB (ADB) and LAN Wi-Fi,
 * and dual Wi-Fi anti-sleep protection (WIFI_MODE_FULL_LOW_LATENCY + 32ms 1-byte keepalive).
 */
class ConnectionManager(
    context: Context,
    initialLanHost: String,
    initialPort: Int,
    private val onStateChanged: (LinkMode, Float?) -> Unit
) {
    enum class LinkMode {
        DISCONNECTED,
        USB,
        WIFI
    }

    private val appContext = context.applicationContext
    private val wifiLock: WifiManager.WifiLock? = run {
        val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "Rhythm4K:LowLatencyWifi")
            ?.apply { setReferenceCounted(false) }
    }

    private val stateLock = Any()
    private val stopped = AtomicBoolean(false)

    @Volatile
    private var activeClient: LowLatencyWsClient? = null

    @Volatile
    var linkMode: LinkMode = LinkMode.DISCONNECTED
        private set

    @Volatile
    var lastOneWayMs: Float? = null
        private set

    @Volatile
    private var lanHost: String = initialLanHost.trim()

    @Volatile
    private var port: Int = initialPort

    @Volatile
    private var isForeground: Boolean = false

    private val connectExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "r4k-connector").apply { isDaemon = true }
    }
    private val scheduler = Executors.newScheduledThreadPool(2) { r ->
        Thread(r, "r4k-scheduler").apply { isDaemon = true }
    }

    private var keepaliveFuture: ScheduledFuture<*>? = null
    private var usbProbeFuture: ScheduledFuture<*>? = null
    private var reconnectFuture: ScheduledFuture<*>? = null
    private val connecting = AtomicBoolean(false)
    private val probingUsb = AtomicBoolean(false)

    // -------------------------------------------------------------------------
    // Hot-Path Input Forwarding (Zero allocation, single volatile read)
    // -------------------------------------------------------------------------

    fun sendKey(keyIndex: Int, isDown: Boolean) {
        activeClient?.enqueueKey(keyIndex, isDown)
    }

    fun sendReleaseAll() {
        activeClient?.enqueueReleaseAll()
    }

    // -------------------------------------------------------------------------
    // Lifecycle & Configuration
    // -------------------------------------------------------------------------

    fun start() {
        stopped.set(false)
        scheduleConnect(0L)
        if (usbProbeFuture == null) {
            usbProbeFuture = scheduler.scheduleWithFixedDelay(
                { probeUsbIfOnWifi() },
                Protocol.USB_PROBE_INTERVAL_MS,
                Protocol.USB_PROBE_INTERVAL_MS,
                TimeUnit.MILLISECONDS
            )
        }
    }

    fun setForeground(foreground: Boolean) {
        isForeground = foreground
        if (!foreground) {
            sendReleaseAll()
        }
        updateWifiAntiSleep()
        if (foreground && linkMode == LinkMode.DISCONNECTED && !stopped.get()) {
            scheduleConnect(0L)
        }
    }

    fun updateEndpoint(newLanHost: String, newPort: Int) {
        lanHost = newLanHost.trim()
        port = newPort.coerceIn(1, 65535)
        val old: LowLatencyWsClient?
        synchronized(stateLock) {
            old = activeClient
            activeClient = null
            linkMode = LinkMode.DISCONNECTED
            lastOneWayMs = null
        }
        old?.closeSilently()
        updateWifiAntiSleep()
        notifyUi()
        scheduleConnect(0L)
    }

    fun shutdown() {
        stopped.set(true)
        isForeground = false
        reconnectFuture?.cancel(true)
        usbProbeFuture?.cancel(true)
        updateWifiAntiSleep()
        val old: LowLatencyWsClient?
        synchronized(stateLock) {
            old = activeClient
            activeClient = null
            linkMode = LinkMode.DISCONNECTED
        }
        old?.enqueueReleaseAll()
        old?.closeSilently()
        connectExecutor.shutdownNow()
        scheduler.shutdownNow()
    }

    // -------------------------------------------------------------------------
    // USB-First Connection & Automatic Fallback
    // -------------------------------------------------------------------------

    private fun scheduleConnect(delayMs: Long) {
        if (stopped.get()) return
        synchronized(stateLock) {
            reconnectFuture?.cancel(false)
            reconnectFuture = scheduler.schedule({
                if (!stopped.get()) {
                    connectExecutor.execute { attemptConnect() }
                }
            }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun attemptConnect() {
        if (stopped.get() || activeClient != null) return
        if (!connecting.compareAndSet(false, true)) return
        try {
            val targetPort = port

            // 1. Always try USB ADB reverse channel (127.0.0.1) first with short 400ms timeout
            val usbClient = tryCreateConnectedClient(
                Protocol.USB_HOST,
                targetPort,
                Protocol.USB_CONNECT_TIMEOUT_MS
            )
            if (usbClient != null) {
                installActiveClient(usbClient, LinkMode.USB)
                return
            }

            // 2. Fallback to configured LAN Wi-Fi host
            val host = lanHost
            if (host.isNotEmpty() && host != Protocol.USB_HOST) {
                val wifiClient = tryCreateConnectedClient(
                    host,
                    targetPort,
                    Protocol.WIFI_CONNECT_TIMEOUT_MS
                )
                if (wifiClient != null) {
                    installActiveClient(wifiClient, LinkMode.WIFI)
                    return
                }
            }

            // 3. Neither available yet -> retry shortly
            if (!stopped.get() && activeClient == null) {
                scheduleConnect(800L)
            }
        } finally {
            connecting.set(false)
        }
    }

    /**
     * While connected via LAN Wi-Fi, silently probes 127.0.0.1:<port> every 2s.
     * If USB cable + ADB reverse becomes ready, seamlessly promotes to USB mode.
     */
    private fun probeUsbIfOnWifi() {
        if (stopped.get() || !isForeground || linkMode != LinkMode.WIFI) return
        if (!probingUsb.compareAndSet(false, true)) return
        try {
            val usbClient = tryCreateConnectedClient(
                Protocol.USB_HOST,
                port,
                350
            )
            if (usbClient != null) {
                if (!stopped.get()) {
                    installActiveClient(usbClient, LinkMode.USB)
                } else {
                    usbClient.closeSilently()
                }
            }
        } finally {
            probingUsb.set(false)
        }
    }

    private fun tryCreateConnectedClient(
        host: String,
        targetPort: Int,
        timeoutMs: Int
    ): LowLatencyWsClient? {
        if (stopped.get()) return null
        val client = LowLatencyWsClient(
            host = host,
            port = targetPort,
            connectTimeoutMs = timeoutMs,
            onOneWayLatencyMs = { oneWayMs ->
                if (activeClient != null) {
                    lastOneWayMs = oneWayMs
                    notifyUi()
                }
            },
            onDisconnected = { dropped ->
                handleClientDisconnected(dropped)
            }
        )
        return try {
            client.connectBlocking()
            client
        } catch (_: Exception) {
            null
        }
    }

    private fun installActiveClient(newClient: LowLatencyWsClient, newMode: LinkMode) {
        val previous: LowLatencyWsClient?
        synchronized(stateLock) {
            if (stopped.get()) {
                newClient.closeSilently()
                return
            }
            previous = activeClient
            activeClient = newClient
            linkMode = newMode
            lastOneWayMs = null
        }
        previous?.closeSilently()
        updateWifiAntiSleep()
        notifyUi()
    }

    private fun handleClientDisconnected(dropped: LowLatencyWsClient) {
        val wasActive: Boolean
        synchronized(stateLock) {
            wasActive = (activeClient === dropped)
            if (wasActive) {
                activeClient = null
                linkMode = LinkMode.DISCONNECTED
                lastOneWayMs = null
            }
        }
        if (wasActive) {
            updateWifiAntiSleep()
            notifyUi()
            // Immediate reconnect (e.g. USB unplugged -> immediately falls back to LAN Wi-Fi)
            scheduleConnect(150L)
        }
    }

    // -------------------------------------------------------------------------
    // Dual Wi-Fi Anti-Sleep Protection (Only active in WIFI + Foreground)
    // -------------------------------------------------------------------------

    private fun updateWifiAntiSleep() {
        val shouldProtect = !stopped.get() && isForeground && linkMode == LinkMode.WIFI
        synchronized(stateLock) {
            if (shouldProtect) {
                try {
                    if (wifiLock != null && !wifiLock.isHeld) {
                        wifiLock.acquire()
                    }
                } catch (_: SecurityException) {
                }
                if (keepaliveFuture == null || keepaliveFuture?.isCancelled == true) {
                    keepaliveFuture = scheduler.scheduleAtFixedRate(
                        {
                            if (isForeground && linkMode == LinkMode.WIFI) {
                                activeClient?.enqueueKeepalive()
                            }
                        },
                        Protocol.WIFI_KEEPALIVE_INTERVAL_MS,
                        Protocol.WIFI_KEEPALIVE_INTERVAL_MS,
                        TimeUnit.MILLISECONDS
                    )
                }
            } else {
                keepaliveFuture?.cancel(false)
                keepaliveFuture = null
                try {
                    if (wifiLock != null && wifiLock.isHeld) {
                        wifiLock.release()
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun notifyUi() {
        onStateChanged(linkMode, lastOneWayMs)
    }
}
