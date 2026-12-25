package com.rhythm4k.pad

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class MainActivity : Activity() {

    private lateinit var padView: RhythmPadView
    private lateinit var menuPill: LinearLayout
    private lateinit var menuDot: View
    private lateinit var menuText: TextView
    private lateinit var editToolbar: LinearLayout
    private lateinit var btnFlip: Button

    private lateinit var connectionManager: ConnectionManager
    private var menuDialog: AlertDialog? = null
    private var dialogConnText: TextView? = null
    private var dialogLatencyText: TextView? = null

    private var isFlipped: Boolean = false
    private var savedLanHost: String = ""
    private var savedPort: Int = Protocol.DEFAULT_PORT

    private val prefs by lazy {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        loadSettings()
        applyOrientation()
        configureFullscreenAndRefreshRate()

        val root = buildUi()
        setContentView(root)

        connectionManager = ConnectionManager(
            context = this,
            initialLanHost = savedLanHost,
            initialPort = savedPort,
            onStateChanged = { mode, oneWayMs ->
                runOnUiThread { updateConnectionUi(mode, oneWayMs) }
            }
        )

        padView.onKeyStateChanged = { keyIndex, isDown ->
            connectionManager.sendKey(keyIndex, isDown)
        }
        padView.onReleaseAllRequested = {
            connectionManager.sendReleaseAll()
        }

        connectionManager.start()
        updateConnectionUi(ConnectionManager.LinkMode.DISCONNECTED, null)
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveSystemBars()
        connectionManager.setForeground(true)
    }

    override fun onPause() {
        padView.releaseAllActiveTouches(notifyServer = true)
        connectionManager.setForeground(false)
        super.onPause()
    }

    override fun onStop() {
        connectionManager.setForeground(false)
        super.onStop()
    }

    override fun onDestroy() {
        menuDialog?.dismiss()
        connectionManager.shutdown()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveSystemBars()
        }
    }

    // -------------------------------------------------------------------------
    // Fullscreen, Edge-to-Edge Cutout Penetration, High Refresh Rate
    // -------------------------------------------------------------------------

    private fun configureFullscreenAndRefreshRate() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val lp = window.attributes
        lp.layoutInDisplayCutoutMode =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }

        // Request the highest refresh rate supported by the current display resolution
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            this.display
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay
        }
        if (display != null) {
            val currentMode = display.mode
            val bestMode = display.supportedModes
                .filter {
                    it.physicalWidth == currentMode.physicalWidth &&
                        it.physicalHeight == currentMode.physicalHeight
                }
                .maxByOrNull { it.refreshRate }
            if (bestMode != null) {
                lp.preferredDisplayModeId = bestMode.modeId
            }
        }
        window.attributes = lp
        applyImmersiveSystemBars()
    }

    private fun applyImmersiveSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun applyOrientation() {
        requestedOrientation = if (isFlipped) {
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
    }

    // -------------------------------------------------------------------------
    // Settings Persistence
    // -------------------------------------------------------------------------

    private fun loadSettings() {
        isFlipped = prefs.getBoolean(KEY_FLIPPED, false)
        savedLanHost = prefs.getString(KEY_LAN_HOST, "") ?: ""
        savedPort = prefs.getInt(KEY_PORT, Protocol.DEFAULT_PORT)
    }

    private fun saveLayoutSettings() {
        val s = padView.getSplitsCopy()
        prefs.edit()
            .putFloat(KEY_SPLIT_0, s[0])
            .putFloat(KEY_SPLIT_1, s[1])
            .putFloat(KEY_SPLIT_2, s[2])
            .putBoolean(KEY_FLIPPED, isFlipped)
            .apply()
    }

    private fun saveNetworkSettings(host: String, port: Int) {
        savedLanHost = host.trim()
        savedPort = port.coerceIn(1, 65535)
        prefs.edit()
            .putString(KEY_LAN_HOST, savedLanHost)
            .putInt(KEY_PORT, savedPort)
            .apply()
    }

    // -------------------------------------------------------------------------
    // Minimal Programmatic UI (Single Fullscreen Pad + Tiny Top Pill + Edit Bar)
    // -------------------------------------------------------------------------

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()

    private fun buildUi(): FrameLayout {
        val root = FrameLayout(this).apply {
            setBackgroundColor(0xFF080A0F.toInt())
        }

        // 1. Fullscreen 4K Touch Surface
        padView = RhythmPadView(this).apply {
            val s0 = prefs.getFloat(KEY_SPLIT_0, 0.25f)
            val s1 = prefs.getFloat(KEY_SPLIT_1, 0.50f)
            val s2 = prefs.getFloat(KEY_SPLIT_2, 0.75f)
            setSplits(s0, s1, s2)
        }
        root.addView(
            padView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // 2. Game Mode Top-Edge Tiny Single-Tap Menu Pill
        menuPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(3), dp(12), dp(3))
            background = GradientDrawable().apply {
                setColor(0x990F172A.toInt())
                setStroke(dp(1), 0x33FFFFFF)
                cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, dp(10).toFloat(), dp(10).toFloat(), dp(10).toFloat(), dp(10).toFloat())
            }
            isHapticFeedbackEnabled = false
            isSoundEffectsEnabled = false
            setOnClickListener {
                if (!padView.editMode) {
                    padView.releaseAllActiveTouches(notifyServer = true)
                    showMainMenuDialog()
                }
            }
        }

        menuDot = View(this).apply {
            background = makeCircleDrawable(0xFFEF4444.toInt())
        }
        menuPill.addView(menuDot, LinearLayout.LayoutParams(dp(7), dp(7)).apply {
            marginEnd = dp(6)
        })

        menuText = TextView(this).apply {
            setTextColor(0xD9E2E8F0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            text = "≡ 菜单"
        }
        menuPill.addView(menuText)

        root.addView(
            menuPill,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                dp(26),
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            )
        )

        // 3. Edit Mode Top Toolbar (Hidden in Game Mode)
        editToolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.CENTER_HORIZONTAL
            setBackgroundColor(0xE60A0E17.toInt())
            setPadding(dp(12), dp(8), dp(12), dp(8))
            visibility = View.GONE
        }

        btnFlip = makeToolbarButton(if (isFlipped) "180° 翻转: 开" else "180° 翻转: 关", 0xFF334155.toInt()) {
            isFlipped = !isFlipped
            applyOrientation()
            updateFlipButtonText()
        }

        val btnReset = makeToolbarButton("重置默认", 0xFF334155.toInt()) {
            padView.resetSplitsToDefault()
            isFlipped = false
            applyOrientation()
            updateFlipButtonText()
            Toast.makeText(this, "已恢复默认布局", Toast.LENGTH_SHORT).show()
        }

        val btnSave = makeToolbarButton("保存并开始", 0xFF0284C7.toInt()) {
            saveLayoutSettings()
            setEditMode(false)
            Toast.makeText(this, "布局已保存", Toast.LENGTH_SHORT).show()
        }

        editToolbar.addView(btnFlip, toolbarBtnParams())
        editToolbar.addView(btnReset, toolbarBtnParams())
        editToolbar.addView(btnSave, toolbarBtnParams())

        root.addView(
            editToolbar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        )

        return root
    }

    private fun toolbarBtnParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            dp(36)
        ).apply {
            marginStart = dp(6)
            marginEnd = dp(6)
        }

    private fun makeToolbarButton(label: String, bgColor: Int, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            isAllCaps = false
            setPadding(dp(14), 0, dp(14), 0)
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(8).toFloat()
            }
            setOnClickListener { onClick() }
        }
    }

    private fun makeCircleDrawable(color: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }

    private fun updateFlipButtonText() {
        btnFlip.text = if (isFlipped) "180° 翻转: 开" else "180° 翻转: 关"
    }

    private fun setEditMode(enabled: Boolean) {
        padView.editMode = enabled
        editToolbar.visibility = if (enabled) View.VISIBLE else View.GONE
        menuPill.visibility = if (enabled) View.GONE else View.VISIBLE
        if (enabled) {
            updateFlipButtonText()
        }
        applyImmersiveSystemBars()
    }

    // -------------------------------------------------------------------------
    // Streamlined Menu Dialog (Single-Tap Open)
    // -------------------------------------------------------------------------

    private fun showMainMenuDialog() {
        menuDialog?.dismiss()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(10))
        }

        val connTv = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, 0, 0, dp(4))
        }
        val latTv = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, 0, 0, dp(12))
        }
        dialogConnText = connTv
        dialogLatencyText = latTv
        container.addView(connTv)
        container.addView(latTv)

        val lanRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val ipInput = EditText(this).apply {
            hint = "局域网电脑 IP (如 192.168.1.100)"
            setText(savedLanHost)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        val portInput = EditText(this).apply {
            hint = "端口"
            setText(savedPort.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
        }

        lanRow.addView(ipInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 2.2f))
        lanRow.addView(portInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
        })
        container.addView(lanRow)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(14), 0, 0)
        }

        val btnSaveNet = makeToolbarButton("保存并重连", 0xFF334155.toInt()) {
            val host = ipInput.text.toString().trim()
            val portVal = portInput.text.toString().trim().toIntOrNull() ?: Protocol.DEFAULT_PORT
            saveNetworkSettings(host, portVal)
            connectionManager.updateEndpoint(savedLanHost, savedPort)
            Toast.makeText(this, "正在重新连接...", Toast.LENGTH_SHORT).show()
        }

        val btnEdit = makeToolbarButton("进入编辑模式", 0xFF0284C7.toInt()) {
            menuDialog?.dismiss()
            setEditMode(true)
        }

        val btnResume = makeToolbarButton("返回游戏", 0xFF475569.toInt()) {
            menuDialog?.dismiss()
        }

        btnRow.addView(btnSaveNet, toolbarBtnParams())
        btnRow.addView(btnEdit, toolbarBtnParams())
        btnRow.addView(btnResume, toolbarBtnParams())
        container.addView(btnRow)

        val dialog = AlertDialog.Builder(this)
            .setTitle("4K 音游键盘菜单")
            .setView(container)
            .setOnDismissListener {
                dialogConnText = null
                dialogLatencyText = null
                applyImmersiveSystemBars()
            }
            .create()

        menuDialog = dialog
        updateConnectionUi(connectionManager.linkMode, connectionManager.lastOneWayMs)
        dialog.show()
    }

    private fun updateConnectionUi(mode: ConnectionManager.LinkMode, oneWayMs: Float?) {
        val (dotColor, modeLabel) = when (mode) {
            ConnectionManager.LinkMode.USB -> 0xFF22C55E.toInt() to "USB 有线"
            ConnectionManager.LinkMode.WIFI -> 0xFF38BDF8.toInt() to "局域网 Wi-Fi"
            ConnectionManager.LinkMode.DISCONNECTED -> 0xFFEF4444.toInt() to "未连接"
        }

        menuDot.background = makeCircleDrawable(dotColor)

        val latencyLabel = if (oneWayMs != null) {
            String.format("延迟: %.1f ms", oneWayMs)
        } else {
            "延迟: -- ms"
        }

        menuText.text = if (mode == ConnectionManager.LinkMode.DISCONNECTED) {
            "未连接 · 菜单"
        } else {
            "$modeLabel · $latencyLabel"
        }

        dialogConnText?.text = "连接方式: $modeLabel"
        dialogLatencyText?.text = latencyLabel
    }

    companion object {
        private const val PREFS_NAME = "rhythm4k_prefs"
        private const val KEY_SPLIT_0 = "split_0"
        private const val KEY_SPLIT_1 = "split_1"
        private const val KEY_SPLIT_2 = "split_2"
        private const val KEY_FLIPPED = "is_flipped"
        private const val KEY_LAN_HOST = "lan_host"
        private const val KEY_PORT = "port"
    }
}
