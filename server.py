#!/usr/bin/env python3
"""
4K Rhythm Game Low-Latency Virtual Keyboard Server (Windows)

Single-entry async HTTP + WebSocket server:
- Forces TCP_NODELAY and disables WebSocket permessage-deflate compression
- Injects D / F / J / K via Windows SendInput API with hardware scan codes
- Guarantees key release on disconnect / shutdown / client reset
- Silently drops 1-byte Wi-Fi anti-sleep keepalive frames (0x03) with zero overhead
- Background ADB daemon auto-detects Android devices every 1.5s and runs `adb reverse`
- Live CLI status dashboard with one-way latency (延迟) & 50-ping burst latency tester
"""

from __future__ import annotations

import argparse
import asyncio
import atexit
import ctypes
import ctypes.wintypes as wintypes
import mimetypes
import os
import shutil
import signal
import socket
import struct
import subprocess
import sys
import threading
import time
from collections import deque
from dataclasses import dataclass, field
from pathlib import Path
from typing import Optional

from websockets.asyncio.server import ServerConnection, serve
from websockets.datastructures import Headers
from websockets.exceptions import ConnectionClosed
from websockets.http11 import Request, Response

# =============================================================================
# Protocol Constants (Binary WebSocket Framing)
# =============================================================================

OP_KEY_UP = 0x00          # C->S: [0x00, key_id] (2 bytes)
OP_KEY_DOWN = 0x01        # C->S: [0x01, key_id] (2 bytes)
OP_RELEASE_ALL = 0x02     # C->S: [0x02] (1 byte)
OP_KEEPALIVE = 0x03       # C->S: [0x03] (1 byte) Wi-Fi anti-sleep keepalive (silently dropped)
OP_PING = 0x10            # BiDi: [0x10, seq(u16), ts_us(u64)] (11 bytes)
OP_PONG = 0x11            # BiDi: [0x11, seq(u16), ts_us(u64)] (11 bytes)
OP_BURST_REQ = 0x12       # C->S: [0x12, count(u16)] (3 bytes)
OP_BURST_RES = 0x13       # S->C: [0x13, count(u16), min, avg, p50, p95, max, jitter (u32 us)] (27 bytes)
OP_LIVE_STATS = 0x14      # S->C: [0x14, rtt, avg, min, max, jitter (u32 us)] (21 bytes)

PING_STRUCT = struct.Struct("!BHQ")
BURST_REQ_STRUCT = struct.Struct("!BH")
BURST_RES_STRUCT = struct.Struct("!BHIIIIII")
LIVE_STATS_STRUCT = struct.Struct("!BIIIII")

KEY_NAMES = ("D", "F", "J", "K")
# PS/2 Set 1 Hardware Scan Codes (US QWERTY physical positions)
KEY_SCANCODES = (0x20, 0x21, 0x24, 0x25)  # D, F, J, K

STATIC_DIR = Path(__file__).resolve().parent / "static"


# =============================================================================
# Windows Native SendInput (Hardware Scan Code Injection)
# =============================================================================

INPUT_KEYBOARD = 1
KEYEVENTF_KEYUP = 0x0002
KEYEVENTF_SCANCODE = 0x0008

ULONG_PTR = ctypes.c_uint64 if ctypes.sizeof(ctypes.c_void_p) == 8 else ctypes.c_uint32


class MOUSEINPUT(ctypes.Structure):
    _fields_ = [
        ("dx", wintypes.LONG),
        ("dy", wintypes.LONG),
        ("mouseData", wintypes.DWORD),
        ("dwFlags", wintypes.DWORD),
        ("time", wintypes.DWORD),
        ("dwExtraInfo", ULONG_PTR),
    ]


class KEYBDINPUT(ctypes.Structure):
    _fields_ = [
        ("wVk", wintypes.WORD),
        ("wScan", wintypes.WORD),
        ("dwFlags", wintypes.DWORD),
        ("time", wintypes.DWORD),
        ("dwExtraInfo", ULONG_PTR),
    ]


class HARDWAREINPUT(ctypes.Structure):
    _fields_ = [
        ("uMsg", wintypes.DWORD),
        ("wParamL", wintypes.WORD),
        ("wParamH", wintypes.WORD),
    ]


class _INPUT_UNION(ctypes.Union):
    _fields_ = [
        ("mi", MOUSEINPUT),
        ("ki", KEYBDINPUT),
        ("hi", HARDWAREINPUT),
    ]


class INPUT(ctypes.Structure):
    _anonymous_ = ("_union",)
    _fields_ = [
        ("type", wintypes.DWORD),
        ("_union", _INPUT_UNION),
    ]


class KeyInjector:
    """Zero-allocation hot-path Windows SendInput keyboard injector with anti-stuck state tracking."""

    def __init__(self, dry_run: bool = False) -> None:
        self.dry_run = dry_run or (sys.platform != "win32")
        self.key_states = [False, False, False, False]
        self._input_size = ctypes.sizeof(INPUT)
        self._down_inputs = [self._make_input(sc, False) for sc in KEY_SCANCODES]
        self._up_inputs = [self._make_input(sc, True) for sc in KEY_SCANCODES]
        self._send_input = None

        if not self.dry_run:
            user32 = ctypes.WinDLL("user32", use_last_error=True)
            send_input = user32.SendInput
            send_input.argtypes = (wintypes.UINT, ctypes.POINTER(INPUT), ctypes.c_int)
            send_input.restype = wintypes.UINT
            self._send_input = send_input

    @staticmethod
    def _make_input(scancode: int, key_up: bool) -> INPUT:
        flags = KEYEVENTF_SCANCODE | (KEYEVENTF_KEYUP if key_up else 0)
        inp = INPUT()
        inp.type = INPUT_KEYBOARD
        inp.ki = KEYBDINPUT(
            wVk=0,
            wScan=scancode,
            dwFlags=flags,
            time=0,
            dwExtraInfo=0,
        )
        return inp

    def _emit(self, inp: INPUT) -> None:
        if self._send_input is not None:
            self._send_input(1, ctypes.byref(inp), self._input_size)

    def set_key(self, key_id: int, pressed: bool) -> bool:
        """Update key state and inject hardware scan code on state transition. Returns True if changed."""
        if not (0 <= key_id < 4):
            return False
        if self.key_states[key_id] == pressed:
            return False
        self.key_states[key_id] = pressed
        self._emit(self._down_inputs[key_id] if pressed else self._up_inputs[key_id])
        return True

    def release_all(self) -> int:
        """Release every currently held key to guarantee zero stuck keys. Returns number released."""
        released = 0
        for key_id in range(4):
            if self.key_states[key_id]:
                self.key_states[key_id] = False
                self._emit(self._up_inputs[key_id])
                released += 1
        return released


# =============================================================================
# Automatic ADB Reverse Daemon Thread
# =============================================================================

def find_adb_executable() -> Optional[str]:
    """Locate adb executable from PATH or common Windows install locations."""
    found = shutil.which("adb")
    if found:
        return found

    local_app = os.environ.get("LOCALAPPDATA", "")
    candidates = [
        Path(local_app) / "Android" / "Sdk" / "platform-tools" / "adb.exe",
        Path(local_app) / "Microsoft" / "WinGet" / "Links" / "adb.exe",
        Path(r"C:\platform-tools\adb.exe"),
    ]
    for path in candidates:
        if path.is_file():
            return str(path)
    return None


def parse_adb_devices(output: str) -> tuple[list[str], list[str]]:
    """Parse `adb devices` stdout into (authorized_serials, unauthorized_serials)."""
    authorized: list[str] = []
    unauthorized: list[str] = []
    for line in output.splitlines():
        line = line.strip()
        if not line or line.startswith("List of devices") or line.startswith("*"):
            continue
        parts = line.split()
        if len(parts) >= 2:
            serial, state = parts[0], parts[1]
            if state == "device":
                authorized.append(serial)
            elif state == "unauthorized":
                unauthorized.append(serial)
    return authorized, unauthorized


class AdbAutoReverseDaemon:
    """Silently watches `adb devices` every 1.5s and maintains `adb reverse tcp:<port> tcp:<port>`."""

    def __init__(self, port: int, on_change, interval: float = 1.5) -> None:
        self.port = port
        self.on_change = on_change
        self.interval = interval
        self.adb_path: Optional[str] = find_adb_executable()
        self.usb_ready: bool = False
        self.ready_serials: list[str] = []
        self.status_text: str = "检测中..."
        self._reversed_serials: set[str] = set()
        self._stop = threading.Event()
        self._thread: Optional[threading.Thread] = None

    def start(self) -> None:
        self._thread = threading.Thread(target=self._run, name="adb-auto-reverse", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()

    def _run_adb(self, *args: str, timeout: float = 2.5) -> Optional[subprocess.CompletedProcess[str]]:
        if not self.adb_path:
            return None
        kwargs = {
            "capture_output": True,
            "text": True,
            "timeout": timeout,
        }
        if sys.platform == "win32":
            kwargs["creationflags"] = getattr(subprocess, "CREATE_NO_WINDOW", 0x08000000)
        try:
            return subprocess.run([self.adb_path, *args], **kwargs)
        except (FileNotFoundError, subprocess.SubprocessError, OSError):
            return None

    def _update_state(self, ready: bool, serials: list[str], text: str) -> None:
        changed = (
            ready != self.usb_ready
            or serials != self.ready_serials
            or text != self.status_text
        )
        if changed:
            self.usb_ready = ready
            self.ready_serials = serials
            self.status_text = text
            try:
                self.on_change()
            except Exception:
                pass

    def _run(self) -> None:
        while not self._stop.is_set():
            if not self.adb_path:
                self.adb_path = find_adb_executable()

            if not self.adb_path:
                self._reversed_serials.clear()
                self._update_state(False, [], "未检测到 adb（仅局域网 Wi-Fi 模式可用）")
                self._stop.wait(5.0)
                continue

            res = self._run_adb("devices")
            if res is None or res.returncode != 0:
                self._reversed_serials.clear()
                self._update_state(False, [], "ADB 暂不可用（不影响局域网 Wi-Fi）")
                self._stop.wait(self.interval)
                continue

            authorized, unauthorized = parse_adb_devices(res.stdout)
            auth_set = set(authorized)

            # Drop disconnected serials so re-plugging immediately re-applies `adb reverse`
            self._reversed_serials.intersection_update(auth_set)

            active_ready: list[str] = []
            for serial in authorized:
                if serial not in self._reversed_serials:
                    rev = self._run_adb(
                        "-s", serial, "reverse", f"tcp:{self.port}", f"tcp:{self.port}"
                    )
                    if rev is not None and rev.returncode == 0:
                        self._reversed_serials.add(serial)
                if serial in self._reversed_serials:
                    active_ready.append(serial)

            if active_ready:
                label = active_ready[0] if len(active_ready) == 1 else f"{len(active_ready)} 台设备"
                self._update_state(True, active_ready, f"USB 通道已就绪 ({label})")
            elif unauthorized:
                self._update_state(False, [], "检测到手机但未授权，请在手机上点击「允许 USB 调试」")
            else:
                self._update_state(False, [], "等待安卓设备通过 USB 接入...")

            self._stop.wait(self.interval)


# =============================================================================
# Latency Statistics & Percentile Calculations
# =============================================================================

def percentile(sorted_values: list[float], p: float) -> float:
    """Compute linear-interpolated percentile p in [0, 100] from a non-empty sorted list."""
    n = len(sorted_values)
    if n == 0:
        return 0.0
    if n == 1:
        return sorted_values[0]
    rank = (p / 100.0) * (n - 1)
    lo = int(rank)
    hi = min(lo + 1, n - 1)
    frac = rank - lo
    return sorted_values[lo] + (sorted_values[hi] - sorted_values[lo]) * frac


def compute_jitter(values: list[float]) -> float:
    """Mean absolute difference between consecutive RTT samples (ms)."""
    if len(values) < 2:
        return 0.0
    diffs = [abs(values[i] - values[i - 1]) for i in range(1, len(values))]
    return sum(diffs) / len(diffs)


@dataclass
class BurstSummary:
    count: int
    min_ms: float
    avg_ms: float
    p50_ms: float
    p95_ms: float
    max_ms: float
    jitter_ms: float
    timestamp_str: str


@dataclass
class LatencyTracker:
    window_size: int = 60
    samples: deque[float] = field(default_factory=lambda: deque(maxlen=60))
    last_rtt_ms: Optional[float] = None
    min_rtt_ms: Optional[float] = None
    max_rtt_ms: Optional[float] = None
    total_count: int = 0
    total_sum_ms: float = 0.0
    last_burst: Optional[BurstSummary] = None
    burst_running: bool = False
    burst_progress: tuple[int, int] = (0, 0)

    def record(self, rtt_ms: float) -> None:
        self.last_rtt_ms = rtt_ms
        self.samples.append(rtt_ms)
        self.total_count += 1
        self.total_sum_ms += rtt_ms
        if self.min_rtt_ms is None or rtt_ms < self.min_rtt_ms:
            self.min_rtt_ms = rtt_ms
        if self.max_rtt_ms is None or rtt_ms > self.max_rtt_ms:
            self.max_rtt_ms = rtt_ms

    def reset(self) -> None:
        self.samples.clear()
        self.last_rtt_ms = None
        self.min_rtt_ms = None
        self.max_rtt_ms = None
        self.total_count = 0
        self.total_sum_ms = 0.0

    @property
    def avg_ms(self) -> Optional[float]:
        if self.total_count == 0:
            return None
        return self.total_sum_ms / self.total_count

    @property
    def jitter_ms(self) -> Optional[float]:
        if len(self.samples) < 2:
            return None
        return compute_jitter(list(self.samples))


# =============================================================================
# Network & Terminal Utilities
# =============================================================================

def get_lan_ipv4_addresses() -> list[str]:
    """Return likely LAN IPv4 addresses for phone Wi-Fi access."""
    ips: list[str] = []

    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("10.255.255.255", 1))
            primary = s.getsockname()[0]
            if primary and not primary.startswith("127."):
                ips.append(primary)
    except OSError:
        pass

    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            addr = info[4][0]
            if addr and not addr.startswith("127.") and addr not in ips:
                ips.append(addr)
    except OSError:
        pass

    return ips


def enable_windows_ansi() -> bool:
    """Enable ANSI VT100 escape sequences in Windows Console."""
    if sys.platform != "win32":
        return True
    try:
        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        handle = kernel32.GetStdHandle(-11)  # STD_OUTPUT_HANDLE
        mode = wintypes.DWORD()
        if kernel32.GetConsoleMode(handle, ctypes.byref(mode)):
            ENABLE_VIRTUAL_TERMINAL_PROCESSING = 0x0004
            kernel32.SetConsoleMode(handle, mode.value | ENABLE_VIRTUAL_TERMINAL_PROCESSING)
            return True
    except Exception:
        pass
    return False


def now_us() -> int:
    return time.perf_counter_ns() // 1000


def ms_to_u32_us(val_ms: float) -> int:
    return max(0, min(0xFFFFFFFF, int(round(val_ms * 1000.0))))


def is_loopback_ip(ip: str) -> bool:
    return ip in ("127.0.0.1", "::1", "::ffff:127.0.0.1") or ip.startswith("127.")


# =============================================================================
# Server Core
# =============================================================================

class RhythmKeyboardServer:
    def __init__(
        self,
        host: str,
        port: int,
        burst_count: int = 50,
        dry_run: bool = False,
        enable_adb: bool = True,
    ) -> None:
        self.host = host
        self.port = port
        self.burst_count = burst_count
        self.enable_adb = enable_adb
        self.injector = KeyInjector(dry_run=dry_run)
        self.latency = LatencyTracker()
        self.lan_ips = get_lan_ipv4_addresses()

        self.active_ws: Optional[ServerConnection] = None
        self.client_addr: Optional[str] = None
        self.client_link_type: str = "未连接"
        self.tcp_nodelay_active: bool = False
        self.status_note: str = "就绪，等待手机 App 连接..."

        self._loop: Optional[asyncio.AbstractEventLoop] = None
        self._adb_daemon: Optional[AdbAutoReverseDaemon] = None
        self._ping_seq: int = 0
        self._pending_pongs: dict[int, asyncio.Future[float]] = {}
        self._ui_dirty = asyncio.Event()
        self._stop_event = asyncio.Event()
        self._ansi_ok = enable_windows_ansi()
        self._is_tty = sys.stdout.isatty()

        self._static_cache: dict[str, tuple[bytes, str]] = {}
        self._load_static_files()

    def _load_static_files(self) -> None:
        if not STATIC_DIR.is_dir():
            return
        for path in STATIC_DIR.rglob("*"):
            if path.is_file():
                rel = "/" + path.relative_to(STATIC_DIR).as_posix()
                mime, _ = mimetypes.guess_type(path.name)
                if path.suffix == ".html":
                    mime = "text/html; charset=utf-8"
                elif path.suffix == ".js":
                    mime = "application/javascript; charset=utf-8"
                elif path.suffix == ".css":
                    mime = "text/css; charset=utf-8"
                elif not mime:
                    mime = "application/octet-stream"
                self._static_cache[rel] = (path.read_bytes(), mime)

    def _mark_dirty(self) -> None:
        self._ui_dirty.set()

    def _mark_dirty_threadsafe(self) -> None:
        loop = self._loop
        if loop is not None and not loop.is_closed():
            try:
                loop.call_soon_threadsafe(self._ui_dirty.set)
            except RuntimeError:
                pass

    # -------------------------------------------------------------------------
    # HTTP Static File Handler (same port, optional web fallback)
    # -------------------------------------------------------------------------

    def process_request(self, connection: ServerConnection, request: Request) -> Optional[Response]:
        self._apply_tcp_nodelay(connection)

        path = request.path.split("?", 1)[0]
        if path == "/ws":
            return None  # Proceed to WebSocket handshake

        if path == "/" or path == "/index.html":
            entry = self._static_cache.get("/index.html")
            if entry is None:
                return Response(
                    200,
                    "OK",
                    Headers([("Content-Type", "text/plain; charset=utf-8")]),
                    b"4K Rhythm Keyboard WebSocket Server is running on /ws",
                )
            body, mime = entry
            return Response(
                200,
                "OK",
                Headers([
                    ("Content-Type", mime),
                    ("Content-Length", str(len(body))),
                    ("Cache-Control", "no-store"),
                ]),
                body,
            )

        if path == "/favicon.ico":
            return Response(204, "No Content", Headers([]), b"")

        entry = self._static_cache.get(path)
        if entry is not None:
            body, mime = entry
            return Response(
                200,
                "OK",
                Headers([
                    ("Content-Type", mime),
                    ("Content-Length", str(len(body))),
                    ("Cache-Control", "no-cache"),
                ]),
                body,
            )

        return Response(
            404,
            "Not Found",
            Headers([("Content-Type", "text/plain; charset=utf-8")]),
            b"Not Found",
        )

    def _apply_tcp_nodelay(self, connection: ServerConnection) -> bool:
        try:
            sock = connection.transport.get_extra_info("socket")
            if sock is not None:
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                return bool(sock.getsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY))
        except OSError:
            pass
        return False

    # -------------------------------------------------------------------------
    # WebSocket Connection Handler
    # -------------------------------------------------------------------------

    async def ws_handler(self, websocket: ServerConnection) -> None:
        nodelay = self._apply_tcp_nodelay(websocket)

        remote = websocket.remote_address
        if isinstance(remote, tuple) and len(remote) >= 2:
            remote_ip = str(remote[0])
            addr_str = f"{remote_ip}:{remote[1]}"
        else:
            remote_ip = str(remote)
            addr_str = remote_ip

        link_type = "USB 有线" if is_loopback_ip(remote_ip) else "局域网 Wi-Fi"

        # Atomically hand over active_ws BEFORE closing previous socket (enables seamless USB/Wi-Fi hot-swap)
        old_ws = self.active_ws if self.active_ws is not websocket else None
        self.active_ws = websocket
        self.client_addr = addr_str
        self.client_link_type = link_type
        self.tcp_nodelay_active = nodelay
        self.latency.reset()

        if old_ws is not None:
            self.injector.release_all()
            self._fail_pending_pongs()
            self.status_note = f"已无感切换至 {link_type} ({addr_str})"
            try:
                await old_ws.close(1000, "Replaced by new client")
            except Exception:
                pass
        else:
            self.status_note = f"客户端已接入 · {link_type} ({addr_str})"
        self._mark_dirty()

        ping_task = asyncio.create_task(self._periodic_ping_loop(websocket))

        try:
            async for message in websocket:
                if isinstance(message, (bytes, bytearray, memoryview)):
                    await self._handle_binary_frame(websocket, message)
        except ConnectionClosed:
            pass
        except Exception as exc:
            self.status_note = f"连接异常: {exc}"
        finally:
            # Release held keys IMMEDIATELY before awaiting background task cleanup
            if self.active_ws is websocket:
                released = self.injector.release_all()
                self._fail_pending_pongs()
                self.active_ws = None
                self.client_addr = None
                self.client_link_type = "未连接"
                self.tcp_nodelay_active = False
                self.latency.burst_running = False
                if released > 0:
                    self.status_note = f"连接断开，已自动释放 {released} 个未松开按键（防卡键）"
                else:
                    self.status_note = "连接已断开，等待重新连接..."
                self._mark_dirty()

            ping_task.cancel()
            try:
                await ping_task
            except asyncio.CancelledError:
                pass

    async def _handle_binary_frame(self, websocket: ServerConnection, data: bytes | bytearray | memoryview) -> None:
        n = len(data)
        if n == 0:
            return
        op = data[0]

        # Hot path: 2-byte Key Down / Key Up
        if op == OP_KEY_DOWN:
            if n >= 2 and self.injector.set_key(data[1], True):
                self._mark_dirty()
            return

        if op == OP_KEY_UP:
            if n >= 2 and self.injector.set_key(data[1], False):
                self._mark_dirty()
            return

        # 1-byte Wi-Fi anti-sleep keepalive: silently discard with zero overhead
        if op == OP_KEEPALIVE:
            return

        if op == OP_RELEASE_ALL:
            if self.injector.release_all() > 0:
                self._mark_dirty()
            return

        # Client-initiated Ping -> immediate Pong echo
        if op == OP_PING and n >= PING_STRUCT.size:
            pong = bytearray(data[:PING_STRUCT.size])
            pong[0] = OP_PONG
            await websocket.send(bytes(pong))
            return

        # Reply to our Server-initiated Ping
        if op == OP_PONG and n >= PING_STRUCT.size:
            recv_us = now_us()
            _, seq, sent_us = PING_STRUCT.unpack_from(data, 0)
            rtt_ms = max(0.0, (recv_us - sent_us) / 1000.0)
            fut = self._pending_pongs.pop(seq, None)
            if fut is not None and not fut.done():
                fut.set_result(rtt_ms)
            return

        # Client requests a high-frequency burst latency test
        if op == OP_BURST_REQ:
            count = self.burst_count
            if n >= BURST_REQ_STRUCT.size:
                _, req_count = BURST_REQ_STRUCT.unpack_from(data, 0)
                if 5 <= req_count <= 500:
                    count = req_count
            asyncio.create_task(self.run_burst_test(count))
            return

    # -------------------------------------------------------------------------
    # Ping / Pong & High-Frequency Burst Latency Tester
    # -------------------------------------------------------------------------

    def _next_seq(self) -> int:
        self._ping_seq = (self._ping_seq + 1) & 0xFFFF
        return self._ping_seq

    def _fail_pending_pongs(self) -> None:
        for fut in self._pending_pongs.values():
            if not fut.done():
                fut.cancel()
        self._pending_pongs.clear()

    async def _send_single_ping(self, websocket: ServerConnection, timeout: float = 1.5) -> Optional[float]:
        seq = self._next_seq()
        loop = asyncio.get_running_loop()
        fut: asyncio.Future[float] = loop.create_future()
        self._pending_pongs[seq] = fut
        frame = PING_STRUCT.pack(OP_PING, seq, now_us())
        try:
            await websocket.send(frame)
            return await asyncio.wait_for(fut, timeout=timeout)
        except asyncio.CancelledError:
            self._pending_pongs.pop(seq, None)
            raise
        except (asyncio.TimeoutError, ConnectionClosed):
            self._pending_pongs.pop(seq, None)
            return None

    async def _periodic_ping_loop(self, websocket: ServerConnection) -> None:
        await asyncio.sleep(0.25)
        while self.active_ws is websocket:
            if not self.latency.burst_running:
                rtt = await self._send_single_ping(websocket, timeout=2.0)
                if rtt is not None and self.active_ws is websocket:
                    self.latency.record(rtt)
                    self._mark_dirty()
                    await self._push_live_stats(websocket)
            await asyncio.sleep(1.0)

    async def _push_live_stats(self, websocket: ServerConnection) -> None:
        if self.latency.last_rtt_ms is None:
            return
        frame = LIVE_STATS_STRUCT.pack(
            OP_LIVE_STATS,
            ms_to_u32_us(self.latency.last_rtt_ms),
            ms_to_u32_us(self.latency.avg_ms or 0.0),
            ms_to_u32_us(self.latency.min_rtt_ms or 0.0),
            ms_to_u32_us(self.latency.max_rtt_ms or 0.0),
            ms_to_u32_us(self.latency.jitter_ms or 0.0),
        )
        try:
            await websocket.send(frame)
        except Exception:
            pass

    async def run_burst_test(self, count: Optional[int] = None) -> Optional[BurstSummary]:
        ws = self.active_ws
        if ws is None:
            self.status_note = "无法测速：当前未连接手机客户端"
            self._mark_dirty()
            return None
        if self.latency.burst_running:
            return None

        n = count or self.burst_count
        self.latency.burst_running = True
        self.latency.burst_progress = (0, n)
        self.status_note = f"正在进行 {n} 次高频突发测速..."
        self._mark_dirty()

        rtts: list[float] = []
        try:
            for i in range(1, n + 1):
                if self.active_ws is not ws:
                    break
                rtt = await self._send_single_ping(ws, timeout=1.5)
                if rtt is not None:
                    rtts.append(rtt)
                    self.latency.record(rtt)
                self.latency.burst_progress = (i, n)
                if i % 5 == 0 or i == n:
                    self._mark_dirty()

            if not rtts:
                self.status_note = "突发测速失败：未收到任何 Pong 响应"
                return None

            sorted_rtts = sorted(rtts)
            summary = BurstSummary(
                count=len(rtts),
                min_ms=sorted_rtts[0],
                avg_ms=sum(rtts) / len(rtts),
                p50_ms=percentile(sorted_rtts, 50.0),
                p95_ms=percentile(sorted_rtts, 95.0),
                max_ms=sorted_rtts[-1],
                jitter_ms=compute_jitter(rtts),
                timestamp_str=time.strftime("%H:%M:%S"),
            )
            self.latency.last_burst = summary
            self.status_note = (
                f"突发测速完成 ({summary.count}/{n}) — "
                f"单程 P50: {summary.p50_ms / 2:.2f}ms | P95: {summary.p95_ms / 2:.2f}ms | Max: {summary.max_ms / 2:.2f}ms"
            )

            if self.active_ws is ws:
                res_frame = BURST_RES_STRUCT.pack(
                    OP_BURST_RES,
                    summary.count,
                    ms_to_u32_us(summary.min_ms),
                    ms_to_u32_us(summary.avg_ms),
                    ms_to_u32_us(summary.p50_ms),
                    ms_to_u32_us(summary.p95_ms),
                    ms_to_u32_us(summary.max_ms),
                    ms_to_u32_us(summary.jitter_ms),
                )
                try:
                    await ws.send(res_frame)
                except Exception:
                    pass
                await self._push_live_stats(ws)
            return summary
        finally:
            self.latency.burst_running = False
            self._mark_dirty()

    # -------------------------------------------------------------------------
    # CLI Dashboard & Hotkey Reader
    # -------------------------------------------------------------------------

    def _format_ms(self, val: Optional[float]) -> str:
        return f"{val:6.2f} ms" if val is not None else "    -- ms"

    def _render_dashboard_lines(self) -> list[str]:
        C_RST = "\x1b[0m" if self._ansi_ok else ""
        C_BOLD = "\x1b[1m" if self._ansi_ok else ""
        C_CYAN = "\x1b[36m" if self._ansi_ok else ""
        C_GREEN = "\x1b[92m" if self._ansi_ok else ""
        C_YELLOW = "\x1b[93m" if self._ansi_ok else ""
        C_DIM = "\x1b[90m" if self._ansi_ok else ""
        C_KEY_ON = "\x1b[1;30;106m" if self._ansi_ok else ""
        C_KEY_OFF = "\x1b[90m" if self._ansi_ok else ""

        lan_ip_str = (
            ", ".join(f"{ip}:{self.port}" for ip in self.lan_ips)
            if self.lan_ips
            else f"<本机局域网IP>:{self.port}"
        )

        if self._adb_daemon is not None:
            if self._adb_daemon.usb_ready:
                adb_line = f"{C_GREEN}● {self._adb_daemon.status_text}{C_RST}"
            else:
                adb_line = f"{C_DIM}○ {self._adb_daemon.status_text}{C_RST}"
        else:
            adb_line = f"{C_DIM}○ 已关闭自动 ADB 监听{C_RST}"

        if self.active_ws is not None:
            conn_line = (
                f"{C_GREEN}● 已连接{C_RST}  {C_BOLD}{self.client_link_type}{C_RST} "
                f"({self.client_addr})  "
                f"{C_DIM}(TCP_NODELAY: {'ON' if self.tcp_nodelay_active else 'OFF'}){C_RST}"
            )
        else:
            conn_line = f"{C_YELLOW}○ 等待手机 App 连接...{C_RST}"

        key_blocks = []
        for idx, name in enumerate(KEY_NAMES):
            if self.injector.key_states[idx]:
                key_blocks.append(f"{C_KEY_ON}  {name}  {C_RST}")
            else:
                key_blocks.append(f"{C_KEY_OFF}[ {name} ]{C_RST}")
        keys_str = "   ".join(key_blocks)

        lat = self.latency
        one_way = (lat.last_rtt_ms / 2.0) if lat.last_rtt_ms is not None else None
        avg_one_way = (lat.avg_ms / 2.0) if lat.avg_ms is not None else None
        min_one_way = (lat.min_rtt_ms / 2.0) if lat.min_rtt_ms is not None else None
        max_one_way = (lat.max_rtt_ms / 2.0) if lat.max_rtt_ms is not None else None
        jit_one_way = (lat.jitter_ms / 2.0) if lat.jitter_ms is not None else None

        live_line_1 = (
            f"  当前延迟 (单程): {C_CYAN}{C_BOLD}{self._format_ms(one_way)}{C_RST}  |  "
            f"平均延迟: {self._format_ms(avg_one_way)}  |  "
            f"抖动: {self._format_ms(jit_one_way)}"
        )
        live_line_2 = (
            f"  单程 Min / Max : {self._format_ms(min_one_way)} / {self._format_ms(max_one_way)}  |  "
            f"{C_DIM}RTT: {self._format_ms(lat.last_rtt_ms)}{C_RST}"
        )

        if lat.burst_running:
            done, total = lat.burst_progress
            burst_line = f"  {C_YELLOW}测速进行中... {done}/{total}{C_RST}"
        elif lat.last_burst is not None:
            b = lat.last_burst
            burst_line = (
                f"  [{b.timestamp_str}] n={b.count} (单程) | "
                f"P50: {C_GREEN}{b.p50_ms / 2:.2f}ms{C_RST} | "
                f"P95: {C_YELLOW}{b.p95_ms / 2:.2f}ms{C_RST} | "
                f"Max: {b.max_ms / 2:.2f}ms | Avg: {b.avg_ms / 2:.2f}ms"
            )
        else:
            burst_line = f"  {C_DIM}尚未执行突发测速（按 [T] 触发 {self.burst_count} 次连续 Ping）{C_RST}"

        mode_tag = "DRY-RUN 无实际按键注入" if self.injector.dry_run else "SendInput 硬件扫描码"

        return [
            f"{C_CYAN}{C_BOLD}================ 4K 音游极低延迟虚拟键盘服务端 ================{C_RST}",
            f"  运行模式  : {mode_tag}    监听端口: {self.port}",
            f"  局域网配置: App 填写 {C_BOLD}{lan_ip_str}{C_RST}",
            f"  USB 通道  : {adb_line}",
            f"{C_DIM}-----------------------------------------------------------------{C_RST}",
            f"  连接状态  : {conn_line}",
            f"  当前按键  : {keys_str}",
            f"{C_DIM}-----------------------------------------------------------------{C_RST}",
            f"  {C_BOLD}实时延迟监测{C_RST} (单程 = RTT/2):",
            live_line_1,
            live_line_2,
            f"  {C_BOLD}高频突发测速{C_RST} ({self.burst_count}x Ping):",
            burst_line,
            f"{C_DIM}-----------------------------------------------------------------{C_RST}",
            f"  快捷键: {C_BOLD}[T]{C_RST} {self.burst_count}次突发测速  "
            f"{C_BOLD}[R]{C_RST} 重置延迟统计  "
            f"{C_BOLD}[X]{C_RST} 强制释放按键  "
            f"{C_BOLD}[Q]{C_RST} 退出",
            f"  状态栏: {self.status_note}",
            f"{C_CYAN}================================================================={C_RST}",
        ]

    def _draw_dashboard(self, initial: bool = False) -> None:
        lines = self._render_dashboard_lines()
        if self._is_tty and self._ansi_ok:
            if initial:
                sys.stdout.write("\x1b[2J\x1b[H\x1b[?25l")
            else:
                sys.stdout.write("\x1b[H")
            buf = "".join(f"{line}\x1b[K\n" for line in lines)
            sys.stdout.write(buf)
            sys.stdout.flush()
        elif initial:
            sys.stdout.write("\n".join(lines) + "\n")
            sys.stdout.flush()

    async def _ui_loop(self) -> None:
        self._draw_dashboard(initial=True)
        try:
            while not self._stop_event.is_set():
                try:
                    await asyncio.wait_for(self._ui_dirty.wait(), timeout=0.5)
                except asyncio.TimeoutError:
                    continue
                self._ui_dirty.clear()
                self._draw_dashboard(initial=False)
                await asyncio.sleep(0.033)
        finally:
            if self._is_tty and self._ansi_ok:
                sys.stdout.write("\x1b[?25h")
                sys.stdout.flush()

    async def _hotkey_loop(self) -> None:
        if sys.platform != "win32" or not sys.stdin.isatty():
            return
        import msvcrt

        while not self._stop_event.is_set():
            while msvcrt.kbhit():
                ch = msvcrt.getwch()
                if ch in ("\x00", "\xe0"):
                    if msvcrt.kbhit():
                        msvcrt.getwch()
                    continue
                key = ch.lower()
                if key == "t":
                    asyncio.create_task(self.run_burst_test(self.burst_count))
                elif key == "r":
                    self.latency.reset()
                    self.status_note = "已重置实时延迟统计"
                    self._mark_dirty()
                elif key == "x":
                    cnt = self.injector.release_all()
                    self.status_note = f"已手动释放所有按键 (释放 {cnt} 个)"
                    self._mark_dirty()
                elif key in ("q", "\x03"):
                    self.status_note = "正在退出并释放按键..."
                    self._mark_dirty()
                    self._stop_event.set()
                    return
            await asyncio.sleep(0.05)

    # -------------------------------------------------------------------------
    # Lifecycle
    # -------------------------------------------------------------------------

    async def run(self) -> None:
        self._loop = asyncio.get_running_loop()
        atexit.register(self.injector.release_all)

        try:
            server_ctx = serve(
                self.ws_handler,
                self.host,
                self.port,
                process_request=self.process_request,
                compression=None,
                ping_interval=None,
                max_size=4096,
            )
            ws_server = await server_ctx.__aenter__()
        except OSError as exc:
            if getattr(exc, "winerror", None) == 10048 or exc.errno in (98, 10048):
                print(f"[错误] 端口 {self.port} 已被占用！")
                print("       可能已有一个服务端窗口在后台运行，请先关闭旧的服务端窗口。")
                print(f"       如需同时运行或更换端口，请执行: start.bat --port {self.port + 1}")
            else:
                print(f"[错误] 无法监听 {self.host}:{self.port} ({exc})")
            sys.exit(1)

        if self.enable_adb:
            self._adb_daemon = AdbAutoReverseDaemon(
                port=self.port,
                on_change=self._mark_dirty_threadsafe,
                interval=1.5,
            )
            self._adb_daemon.start()

        ui_task = asyncio.create_task(self._ui_loop())
        hotkey_task = asyncio.create_task(self._hotkey_loop())

        try:
            await self._stop_event.wait()
        finally:
            self._stop_event.set()
            if self._adb_daemon is not None:
                self._adb_daemon.stop()
            self.injector.release_all()
            hotkey_task.cancel()
            ui_task.cancel()
            for t in (hotkey_task, ui_task):
                try:
                    await t
                except asyncio.CancelledError:
                    pass
            await server_ctx.__aexit__(None, None, None)
            if self._is_tty and self._ansi_ok:
                sys.stdout.write("\x1b[?25h\n已安全退出，所有按键已释放。\n")
                sys.stdout.flush()


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="PC 4K Rhythm Game Low-Latency Virtual Keyboard Server (Windows)"
    )
    parser.add_argument("--host", default="0.0.0.0", help="监听地址 (默认: 0.0.0.0)")
    parser.add_argument("-p", "--port", type=int, default=8765, help="监听端口 (默认: 8765)")
    parser.add_argument(
        "--burst-count",
        type=int,
        default=50,
        help="突发测速连续 Ping 次数 (默认: 50)",
    )
    parser.add_argument(
        "--no-input",
        action="store_true",
        help="测试模式：不向系统发送真实按键事件",
    )
    parser.add_argument(
        "--no-adb",
        action="store_true",
        help="禁用后台自动 ADB USB 端口映射监听",
    )
    return parser.parse_args()


def main() -> None:
    args = parse_args()
    server = RhythmKeyboardServer(
        host=args.host,
        port=args.port,
        burst_count=args.burst_count,
        dry_run=args.no_input,
        enable_adb=not args.no_adb,
    )

    def _handle_sigint(_sig, _frame) -> None:
        server._stop_event.set()

    signal.signal(signal.SIGINT, _handle_sigint)
    if hasattr(signal, "SIGTERM"):
        signal.signal(signal.SIGTERM, _handle_sigint)

    try:
        asyncio.run(server.run())
    except KeyboardInterrupt:
        server.injector.release_all()


if __name__ == "__main__":
    main()
