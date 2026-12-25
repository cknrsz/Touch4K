package com.rhythm4k.pad

object Protocol {
    const val OP_KEY_UP: Int = 0x00        // C->S: [0x00, key_id] (2B)
    const val OP_KEY_DOWN: Int = 0x01      // C->S: [0x01, key_id] (2B)
    const val OP_RELEASE_ALL: Int = 0x02   // C->S: [0x02] (1B)
    const val OP_KEEPALIVE: Int = 0x03     // C->S: [0x03] (1B) Wi-Fi anti-sleep keepalive
    const val OP_PING: Int = 0x10          // BiDi: [0x10, seq(u16), ts_us(u64)] (11B)
    const val OP_PONG: Int = 0x11          // BiDi: [0x11, seq(u16), ts_us(u64)] (11B)
    const val OP_LIVE_STATS: Int = 0x14    // S->C: [0x14, rtt, avg, min, max, jitter (u32 us)] (21B)

    const val DEFAULT_PORT: Int = 8765
    const val USB_HOST: String = "127.0.0.1"
    const val USB_CONNECT_TIMEOUT_MS: Int = 400
    const val WIFI_CONNECT_TIMEOUT_MS: Int = 1500
    const val USB_PROBE_INTERVAL_MS: Long = 2000L
    const val WIFI_KEEPALIVE_INTERVAL_MS: Long = 32L
}
