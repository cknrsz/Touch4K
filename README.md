# PC 4K 音游极低延迟虚拟键盘（安卓原生 App + Windows 服务端）

面向 Windows 4K 音游（osu!mania、DJMAX、Malody、Etterna、EZ2ON 等）的极低延迟虚拟键盘方案。由 **Kotlin 安卓原生 App** 与 **Windows Python 服务端（双击 `start.bat` 启动）** 组成，支持 **USB 有线与局域网 Wi-Fi 无感自动切换**。

---

## 核心特性

- **边缘触控零死角**：全屏 Edge-to-Edge 穿透异形屏/挖孔区（`LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS` / `SHORT_EDGES`），排除左右中下半部 200dp 系统侧滑返回手势，单 Custom View 原始坐标严格映射 `[0, width]`。
- **软件层极限低延迟**：
  - `requestUnbufferedDispatch(event)` 绕过 VSync 触控批处理；
  - 触控发送与 `invalidate()` 彻底解耦，专用 `THREAD_PRIORITY_URGENT_DISPLAY` 线程直写原始 `Socket`（`TCP_NODELAY = true`、`IP_TOS = 0x10`）；
  - 热路径零内存分配（预分配 `IntArray`、环形队列、帧缓冲与 `Paint`），声明 `android:appCategory="game"` 并自动请求屏幕最高刷新率。
- **Wi-Fi 双重防休眠**：局域网前台运行时自动申请 `WIFI_MODE_FULL_LOW_LATENCY` 锁并每 32ms 发送 1 字节保活帧（服务端静默丢弃），消除空拍后的百毫秒延迟尖刺；切 USB、断连或退后台时立即停发并释放锁。
- **USB / Wi-Fi 无感热插拔切换**：电脑端后台每 1.5s 自动检测 `adb devices` 并执行 `adb reverse`；App 优先连 USB（400ms 超时），失败自动回退 Wi-Fi，Wi-Fi 下每 2s 静默探测 USB 就绪后无缝升级。
- **Windows 硬件扫描码注入**：`ctypes` 直接调用 `SendInput`（`wScan` + `KEYEVENTF_SCANCODE`）注入 `D / F / J / K`，断连自动释放全部未松开按键防卡键。

---

## 目录结构

```text
4k/
├── start.bat                                   # Windows 一键启动脚本（自动检查 Python/依赖）
├── server.py                                   # Windows 服务端（SendInput + 自动 ADB + CLI）
├── requirements.txt                            # Python 依赖（仅 websockets）
├── .github/workflows/build-android.yml         # GitHub Actions 自动编译 Debug/Release APK
├── android/                                    # 安卓原生 Kotlin Gradle 项目（minSdk 29 / Android 10+）
│   └── app/src/main/java/com/rhythm4k/pad/
│       ├── MainActivity.kt                     # 沉浸全屏、高刷、180°翻转、精简菜单
│       ├── RhythmPadView.kt                    # 全屏自定义触控 View（零 GC / 边缘手势排除 / 编辑模式）
│       ├── ConnectionManager.kt                # USB 优先选路、热插拔切换、Wi-Fi 防休眠
│       ├── LowLatencyWsClient.kt               # 纯 Socket 极低延迟二进制 WebSocket 客户端
│       └── Protocol.kt                         # 二进制协议常量
└── static/index.html                           # 保留的旧版浏览器端（可选备用）
```

---

## 一、获取与安装安卓 APK（最低 Android 10 / API 29）

### 方式 1：GitHub Actions 云端自动打包（无需本地安装 Android Studio）
1. 将本项目推送到你的 GitHub 仓库。
2. 打开仓库的 **Actions → Build Android APK**，等待自动构建完成（或点击 **Run workflow** 手动触发）。
3. 在构建详情页底部的 **Artifacts** 中下载 `rhythm4k-pad-release-apk`（已默认签名，可直接安装）或 `rhythm4k-pad-debug-apk`，传到手机安装即可。

### 方式 2：本地 Android Studio / Gradle 编译
- 用 Android Studio 打开 `android/` 目录，直接运行或执行 **Build → Build APK(s)**。
- 或在 `android/` 目录执行 `gradle assembleRelease`，产物位于 `android/app/build/outputs/apk/release/app-release.apk`。

---

## 二、首次连接步骤

### 1. 启动电脑端
直接双击根目录的 **`start.bat`**（若目标音游以管理员权限运行，请右键 `start.bat` → **以管理员身份运行**）。
- 脚本会自动检测 Python 环境并安装 `websockets`，随后启动服务端与后台自动 ADB 映射线程。

### 2. USB 有线模式（推荐，延迟最低）
1. 电脑安装 ADB（如尚未安装，在 PowerShell 执行一次 `winget install Google.PlatformTools` 并重开终端即可）。
2. 手机进入 **设置 → 关于手机** 连续点击版本号 7 次开启「开发者选项」，打开 **USB 调试**。
3. 用支持数据传输的 USB 线连接电脑，手机弹窗点击 **允许 USB 调试**。
4. 电脑端 CLI 会自动检测到设备并显示 **`● USB 通道已就绪`**，无需手动敲任何 `adb` 命令。
5. 打开手机上的 **4K 音游键盘** App，即自动连入 **USB 有线** 模式。

### 3. 局域网 Wi-Fi 模式（以及热插拔自动切换）
1. 确保手机与电脑在同一局域网（推荐 5GHz Wi-Fi），并确保 Windows 防火墙放行 TCP `8765` 端口。
2. 打开手机 App，**单击**屏幕顶部居中极小胶囊唤出菜单。
3. 在菜单中填写电脑端 CLI 顶部显示的 **局域网 IP**（端口默认 `8765`），点击 **保存并重连**（自动持久化保存）。
4. 此后无论拔插数据线：
   - 插上线约 2 秒内自动无缝切换为 **USB 有线**（自动关闭 Wi-Fi 保活省电）；
   - 拔掉线自动无缝回切 **局域网 Wi-Fi**（自动激活低延迟 Wi-Fi 锁 + 32ms 保活防休眠）。

---

## 三、App 操作说明

- **默认状态**：启动即全屏横屏进入游戏模式，顶部居中仅保留极小的状态胶囊（显示连接方式与单程 `延迟`）。
- **单击顶部胶囊**：打开精简菜单，查看 `连接方式` 与 `延迟`（单程 `RTT / 2`）、配置局域网 IP:端口或进入编辑模式。
- **编辑模式**：
  - 拖拽调整 `D | F`、中线 `F | J`、`J | K` 分隔线（左右两端 `D / K` 最小宽度 5%，中间 `F / J` 最小宽度 10%）；
  - 点击 **180° 翻转** 切换横屏/反向横屏（适配左右充电口方向，触控与边缘防误触自动精确同步）；
  - 点击 **保存并开始** 持久化保存并回到锁定的游戏模式。

---

## 四、WebSocket 二进制协议说明

Endpoint：`ws://<host>:<port>/ws`，所有帧为 **WebSocket Binary Frame**，多字节无符号整数使用 **大端字节序（Big-Endian）**。

| Opcode (`Byte 0`) | 名称 | 方向 | 总长度 | Payload 结构 | 说明 |
| :---: | :--- | :---: | :---: | :--- | :--- |
| `0x00` | Key Up | C → S | **2 B** | `[0x00, key_id(u8)]` | 松开键位（`0=D, 1=F, 2=J, 3=K`） |
| `0x01` | Key Down | C → S | **2 B** | `[0x01, key_id(u8)]` | 按下键位（硬件扫描码 `0x20/0x21/0x24/0x25`） |
| `0x02` | Release All | C → S | **1 B** | `[0x02]` | 立即释放全部已按下键位 |
| `0x03` | Wi-Fi Keepalive | C → S | **1 B** | `[0x03]` | Wi-Fi 前台 32ms 防休眠保活帧，服务端直接静默丢弃 |
| `0x10` | Ping | 双向 | **11 B** | `[0x10, seq(u16), ts_us(u64)]` | 延迟探测请求 |
| `0x11` | Pong | 双向 | **11 B** | `[0x11, seq(u16), ts_us(u64)]` | 原样回显（首字节改为 `0x11`） |
| `0x14` | Live Stats | S → C | **21 B** | `[0x14, rtt, avg, min, max, jitter (u32 us)]` | 服务端 1Hz 推送实时统计，App 显示单程 `延迟 = rtt / 2` |
