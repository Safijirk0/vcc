#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
VCC Agent — Virtual Computer Controller
Локальный агент для управления компьютером с телефона.

Только стандартная библиотека Python. Запуск:
    python vcc_agent.py

API (локальная сеть, порт 8765):
    GET  /api/ping           — проверка, что агент жив (без кода)
    GET  /api/status         — состояние ПК (нужен код)
    GET  /api/screenshot     — снимок экрана JPEG (нужен код)
    POST /api/power          — {"action":"shutdown|restart|sleep|lock|cancel"}
    GET  /                   — веб-пульт (PWA)
"""

from __future__ import annotations

import argparse
import ctypes
import ipaddress
import json
import logging
import mimetypes
import os
import platform
import secrets
import socket
import socketserver
import subprocess
import sys
import tempfile
import threading
import time
import uuid
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from logging.handlers import RotatingFileHandler
from pathlib import Path
from urllib.parse import unquote, urlparse

APP_NAME = "VCC Agent"
APP_ID = "VCC"
VERSION = "1.1.0"

ROOT_DIR = Path(__file__).resolve().parent
WEB_DIR = (ROOT_DIR.parent / "web").resolve()
CONFIG_PATH = ROOT_DIR / "config.json"
LOG_PATH = ROOT_DIR / "vcc-agent.log"
PAIRING_PATH = ROOT_DIR / "pairing.txt"

TOKEN_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
TOKEN_LENGTH = 8
DISCOVERY_PORT = 8766
DISCOVERY_REQUEST = b"VCC_DISCOVER_V1"

ACTIONS = ("shutdown", "restart", "sleep", "lock", "cancel")
ACTION_LABELS = {
    "shutdown": "Выключение",
    "restart": "Перезагрузка",
    "sleep": "Сон",
    "lock": "Блокировка",
    "cancel": "Отмена",
}

DEFAULT_CONFIG = {
    "bind": "0.0.0.0",
    "port": 8765,
    "token": "",
    "shutdown_delay": 15,
    "allowed_actions": list(ACTIONS),
    "screenshot_enabled": True,
    "screenshot_width": 1280,
    "screenshot_quality": 75,
    "log_level": "INFO",
}

START_MONOTONIC = time.monotonic()
DRY_RUN = False
CONFIG: dict = {}
LOGGER = logging.getLogger("vcc")

PENDING_LOCK = threading.Lock()
PENDING = {"action": None, "until": 0.0, "delay": 0}

SCREENSHOT_LOCK = threading.Lock()
SCREENSHOT_LAST = 0.0
SCREENSHOT_MIN_INTERVAL = 1.0

FAILS_LOCK = threading.Lock()
FAILS: dict[str, list[float]] = {}
FAIL_WINDOW = 300.0
FAIL_LIMIT = 8

NET_LOCK = threading.Lock()
NET_CACHE = {"ts": 0.0, "data": []}
NET_CACHE_TTL = 30.0

CREATE_NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0)
DETACHED_PROCESS = getattr(subprocess, "DETACHED_PROCESS", 0)

MIME_TYPES = {
    ".html": "text/html; charset=utf-8",
    ".htm": "text/html; charset=utf-8",
    ".js": "text/javascript; charset=utf-8",
    ".mjs": "text/javascript; charset=utf-8",
    ".css": "text/css; charset=utf-8",
    ".json": "application/json; charset=utf-8",
    ".webmanifest": "application/manifest+json; charset=utf-8",
    ".png": "image/png",
    ".jpg": "image/jpeg",
    ".jpeg": "image/jpeg",
    ".svg": "image/svg+xml",
    ".ico": "image/x-icon",
    ".txt": "text/plain; charset=utf-8",
    ".woff2": "font/woff2",
}

SECURITY_HEADERS = {
    "X-Content-Type-Options": "nosniff",
    "Referrer-Policy": "no-referrer",
    "X-Frame-Options": "DENY",
}


def out(message: str = "") -> None:
    """Печать в консоль, если она есть (pythonw её не имеет)."""
    if sys.stdout is not None:
        try:
            print(message, flush=True)
        except Exception:
            pass


def new_token() -> str:
    return "".join(secrets.choice(TOKEN_ALPHABET) for _ in range(TOKEN_LENGTH))


def setup_logging(verbose: bool = False) -> None:
    LOGGER.setLevel(logging.DEBUG)
    LOGGER.handlers.clear()
    fmt = logging.Formatter("%(asctime)s %(levelname)s %(message)s", "%Y-%m-%d %H:%M:%S")
    try:
        fh = RotatingFileHandler(LOG_PATH, maxBytes=1_000_000, backupCount=3, encoding="utf-8")
        fh.setLevel(logging.DEBUG if verbose else logging.INFO)
        fh.setFormatter(fmt)
        LOGGER.addHandler(fh)
    except Exception:
        pass
    if sys.stderr is not None:
        sh = logging.StreamHandler(sys.stderr)
        sh.setLevel(logging.DEBUG if verbose else logging.INFO)
        sh.setFormatter(fmt)
        LOGGER.addHandler(sh)


def load_config() -> dict:
    cfg = dict(DEFAULT_CONFIG)
    if CONFIG_PATH.exists():
        try:
            raw = json.loads(CONFIG_PATH.read_text(encoding="utf-8-sig"))
            if isinstance(raw, dict):
                cfg.update(raw)
        except Exception as exc:
            out(f"Не удалось прочитать config.json: {exc}. Использую значения по умолчанию.")

    token = str(cfg.get("token", "")).strip().upper()
    if len(token) < 6:
        token = new_token()
    cfg["token"] = token

    try:
        port = int(cfg.get("port", 8765))
    except (TypeError, ValueError):
        port = 8765
    cfg["port"] = min(65535, max(1024, port))

    try:
        delay = int(cfg.get("shutdown_delay", 15))
    except (TypeError, ValueError):
        delay = 15
    cfg["shutdown_delay"] = min(300, max(0, delay))

    cfg["screenshot_enabled"] = bool(cfg.get("screenshot_enabled", True))
    try:
        shot_width = int(cfg.get("screenshot_width", 1280))
    except (TypeError, ValueError):
        shot_width = 1280
    cfg["screenshot_width"] = min(3840, max(640, shot_width))
    try:
        shot_quality = int(cfg.get("screenshot_quality", 75))
    except (TypeError, ValueError):
        shot_quality = 75
    cfg["screenshot_quality"] = min(95, max(40, shot_quality))

    allowed = cfg.get("allowed_actions")
    if not isinstance(allowed, list):
        allowed = list(ACTIONS)
    cfg["allowed_actions"] = [a for a in ACTIONS if a in allowed] or list(ACTIONS)

    bind = str(cfg.get("bind", "0.0.0.0")).strip() or "0.0.0.0"
    cfg["bind"] = bind

    try:
        CONFIG_PATH.write_text(json.dumps(cfg, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    except Exception as exc:
        out(f"Не удалось сохранить config.json: {exc}")
    return cfg


# ---------------------------------------------------------------------------
# Сеть и состояние ПК
# ---------------------------------------------------------------------------

class _IP_ADDR_STRING(ctypes.Structure):
    pass


_IP_ADDR_STRING._fields_ = [
    ("Next", ctypes.POINTER(_IP_ADDR_STRING)),
    ("IpAddress", ctypes.c_char * 16),
    ("IpMask", ctypes.c_char * 16),
    ("Context", ctypes.c_uint32),
]


class _IP_ADAPTER_INFO(ctypes.Structure):
    pass


_TIME_T = ctypes.c_longlong if ctypes.sizeof(ctypes.c_void_p) == 8 else ctypes.c_uint32
_IP_ADAPTER_INFO._fields_ = [
    ("Next", ctypes.POINTER(_IP_ADAPTER_INFO)),
    ("ComboIndex", ctypes.c_uint32),
    ("AdapterName", ctypes.c_char * 260),
    ("Description", ctypes.c_char * 132),
    ("AddressLength", ctypes.c_uint32),
    ("Address", ctypes.c_ubyte * 8),
    ("Index", ctypes.c_uint32),
    ("Type", ctypes.c_uint32),
    ("DhcpEnabled", ctypes.c_uint32),
    ("CurrentIpAddress", ctypes.POINTER(_IP_ADDR_STRING)),
    ("IpAddressList", _IP_ADDR_STRING),
    ("GatewayList", _IP_ADDR_STRING),
    ("DhcpServer", _IP_ADDR_STRING),
    ("HaveWins", ctypes.c_int),
    ("PrimaryWinsServer", _IP_ADDR_STRING),
    ("SecondaryWinsServer", _IP_ADDR_STRING),
    ("LeaseObtained", _TIME_T),
    ("LeaseExpires", _TIME_T),
]

# Слова, по которым отсекаем виртуальные, VPN- и туннельные адаптеры.
_SKIP_ADAPTER_WORDS = (
    "virtual", "vmware", "vbox", "hyper-v", "hyperv", "tap-", "tap ",
    "vpn", "radmin", "loopback", "npcap", "wireguard", "tailscale",
    "zerotier", "bluetooth", "tunnel", "miniport", "wan ",
)


def _decode_c(buf) -> str:
    try:
        return bytes(buf).split(b"\x00", 1)[0].decode("mbcs", errors="replace").strip()
    except Exception:
        return ""


def _win_adapters() -> list[dict]:
    """Быстрое чтение IPv4-адаптеров через GetAdaptersInfo (без PowerShell)."""
    try:
        iphlpapi = ctypes.WinDLL("iphlpapi.dll")
        fn = iphlpapi.GetAdaptersInfo
        fn.argtypes = [ctypes.POINTER(_IP_ADAPTER_INFO), ctypes.POINTER(ctypes.c_uint32)]
        fn.restype = ctypes.c_uint32

        size = ctypes.c_uint32(0)
        rc = fn(None, ctypes.byref(size))
        if rc not in (0, 111):
            return []
        buf = None
        for _ in range(3):
            buf = ctypes.create_string_buffer(max(int(size.value), 4096))
            rc = fn(ctypes.cast(buf, ctypes.POINTER(_IP_ADAPTER_INFO)), ctypes.byref(size))
            if rc == 0:
                break
            if rc != 111:
                return []
        else:
            return []

        result: list[dict] = []
        node = ctypes.cast(buf, ctypes.POINTER(_IP_ADAPTER_INFO))
        while node:
            item = node.contents
            desc = _decode_c(item.Description)
            ip = _decode_c(item.IpAddressList.IpAddress)
            mask = _decode_c(item.IpAddressList.IpMask)
            gateway = _decode_c(item.GatewayList.IpAddress)

            node = item.Next
            if not desc or not ip or ip == "0.0.0.0" or ip.startswith(("127.", "169.254.")):
                continue
            if item.Type not in (6, 71):  # Ethernet / Wi-Fi
                continue
            low = desc.lower()
            if any(word in low for word in _SKIP_ADAPTER_WORDS):
                continue
            if item.AddressLength < 6 or item.AddressLength > 8:
                continue
            mac = ":".join(f"{item.Address[i]:02X}" for i in range(6))
            if mac == "00:00:00:00:00:00":
                continue
            try:
                prefix = ipaddress.IPv4Network(f"0.0.0.0/{mask}").prefixlen
            except Exception:
                prefix = 24
            if gateway == "0.0.0.0":
                gateway = ""

            name = desc
            if "wi-fi" in low or "wifi" in low or "wireless" in low:
                name = "Wi-Fi"
            elif "ethernet" in low:
                name = "Ethernet"

            result.append({
                "name": name,
                "description": desc,
                "mac": mac,
                "ip": ip,
                "prefix": prefix,
                "gateway": gateway,
                "speed": "",
                "broadcast": _broadcast_for(ip, prefix),
            })
        return result
    except Exception as exc:
        LOGGER.debug("GetAdaptersInfo не сработал: %s", exc)
        return []


def _broadcast_for(ip: str, prefix: int) -> str:
    try:
        net = ipaddress.ip_network(f"{ip}/{int(prefix)}", strict=False)
        return str(net.broadcast_address)
    except Exception:
        return ""


def _fallback_network() -> list[dict]:
    ip = local_ip()
    mac_int = uuid.getnode()
    mac = ":".join(f"{(mac_int >> shift) & 0xFF:02X}" for shift in range(40, -1, -8))
    return [{
        "name": "Ethernet",
        "description": "Сетевой адаптер",
        "mac": mac,
        "ip": ip,
        "prefix": 24,
        "gateway": "",
        "speed": "",
        "broadcast": _broadcast_for(ip, 24),
        "primary": True,
    }]


def get_network_info(force: bool = False) -> list[dict]:
    """Возвращает физические сетевые адаптеры: имя, MAC, IP, broadcast."""
    now = time.time()
    with NET_LOCK:
        if not force and NET_CACHE["data"] and now - NET_CACHE["ts"] < NET_CACHE_TTL:
            return list(NET_CACHE["data"])

    adapters = _win_adapters() if os.name == "nt" else []
    if not adapters:
        adapters = _fallback_network()

    # Основной — тот, у которого есть шлюз (выход в интернет).
    primary_index = next((i for i, a in enumerate(adapters) if a.get("gateway")), 0)
    for i, adapter in enumerate(adapters):
        adapter["primary"] = i == primary_index
    if primary_index != 0:
        adapters.insert(0, adapters.pop(primary_index))

    with NET_LOCK:
        NET_CACHE["ts"] = time.time()
        NET_CACHE["data"] = adapters
    return list(adapters)


def local_ip() -> str:
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.connect(("8.8.8.8", 80))
        return sock.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        sock.close()


def system_uptime() -> float:
    if os.name == "nt":
        try:
            import ctypes
            return max(0.0, ctypes.windll.kernel32.GetTickCount64() / 1000.0)
        except Exception:
            pass
    return time.monotonic() - START_MONOTONIC


def iso_now() -> str:
    return datetime.now().astimezone().isoformat(timespec="seconds")


# ---------------------------------------------------------------------------
# Действия
# ---------------------------------------------------------------------------

def _run(cmd: list[str], timeout: float = 12.0) -> subprocess.CompletedProcess:
    return subprocess.run(
        cmd, capture_output=True, text=True, errors="replace",
        timeout=timeout, creationflags=CREATE_NO_WINDOW,
    )


def set_pending(action: str, delay: int) -> None:
    with PENDING_LOCK:
        PENDING["action"] = action
        PENDING["delay"] = delay
        PENDING["until"] = time.time() + max(0, delay)


def clear_pending() -> None:
    with PENDING_LOCK:
        PENDING["action"] = None
        PENDING["delay"] = 0
        PENDING["until"] = 0.0


def get_pending() -> dict | None:
    with PENDING_LOCK:
        action = PENDING["action"]
        until = float(PENDING["until"])
        delay = int(PENDING["delay"])
        if not action:
            return None
        left = until - time.time()
        if left < -10:
            PENDING["action"] = None
            PENDING["until"] = 0.0
            return None
        return {
            "action": action,
            "label": ACTION_LABELS.get(action, action),
            "seconds_left": max(0, int(round(left))),
            "until": datetime.fromtimestamp(until).astimezone().isoformat(timespec="seconds"),
            "delay": delay,
        }


def _start_sleep() -> None:
    # Если S3 недоступен (например, на некоторых X99), Windows вернёт False.
    # В этом случае переводим ПК в гибернацию, чтобы команда не была пустой.
    ps = (
        "Add-Type -AssemblyName System.Windows.Forms; "
        "$ok=$false; "
        "try { $ok=[System.Windows.Forms.Application]::SetSuspendState('Suspend',$false,$false) } catch {}; "
        "if (-not $ok) { rundll32.exe powrprof.dll,SetSuspendState 1,1,0 }"
    )
    flags = CREATE_NO_WINDOW | DETACHED_PROCESS
    try:
        subprocess.Popen(
            ["powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-Command", ps],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            creationflags=flags, close_fds=True,
        )
        return
    except Exception as exc:
        LOGGER.warning("PowerShell sleep не сработал: %s. Пробую rundll32.", exc)
    subprocess.Popen(
        ["rundll32.exe", "powrprof.dll,SetSuspendState", "0,1,0"],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        creationflags=flags, close_fds=True,
    )


def capture_screenshot() -> bytes:
    """Снимок основного экрана Windows в JPEG. Нужен интерактивный сеанс."""
    if os.name != "nt":
        raise RuntimeError("Снимок экрана поддерживается только в Windows")

    width = int(CONFIG.get("screenshot_width", 1280))
    quality = int(CONFIG.get("screenshot_quality", 75))
    fd, temp_name = tempfile.mkstemp(prefix="vcc-screen-", suffix=".jpg")
    os.close(fd)
    path = Path(temp_name)
    target = str(path).replace("'", "''")
    script = f"""
Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
$bounds = [System.Windows.Forms.Screen]::PrimaryScreen.Bounds
$src = [System.Drawing.Bitmap]::new($bounds.Width, $bounds.Height)
$g = [System.Drawing.Graphics]::FromImage($src)
$g.CopyFromScreen($bounds.Location, [System.Drawing.Point]::Empty, $bounds.Size)
$g.Dispose()
$scale = [Math]::Min(1.0, {width} / [double]$bounds.Width)
if ($scale -lt 1.0) {{
    $w = [int][Math]::Round($bounds.Width * $scale)
    $h = [int][Math]::Round($bounds.Height * $scale)
    $dst = [System.Drawing.Bitmap]::new($w, $h)
    $g2 = [System.Drawing.Graphics]::FromImage($dst)
    $g2.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
    $g2.DrawImage($src, 0, 0, $w, $h)
    $g2.Dispose()
    $src.Dispose()
    $src = $dst
}}
$codec = [System.Drawing.Imaging.ImageCodecInfo]::GetImageEncoders() | Where-Object {{ $_.MimeType -eq 'image/jpeg' }}
if ($codec) {{
    $params = [System.Drawing.Imaging.EncoderParameters]::new(1)
    $params.Param[0] = [System.Drawing.Imaging.EncoderParameter]::new([System.Drawing.Imaging.Encoder]::Quality, [long]{quality})
    $src.Save('{target}', $codec, $params)
}} else {{
    $src.Save('{target}', [System.Drawing.Imaging.ImageFormat]::Jpeg)
}}
$src.Dispose()
"""
    try:
        result = subprocess.run(
            ["powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-Command", script],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            creationflags=CREATE_NO_WINDOW, timeout=20, check=False,
        )
        if result.returncode != 0 or not path.exists() or path.stat().st_size == 0:
            detail = (result.stderr or b"").decode("utf-8", "replace").strip()
            detail = detail.splitlines()[-1] if detail else ""
            raise RuntimeError(detail or "PowerShell не смог сделать снимок экрана")
        return path.read_bytes()
    finally:
        try:
            path.unlink(missing_ok=True)
        except OSError:
            pass


def set_dpi_awareness() -> None:
    """Чтобы снимок экрана совпадал с физическим разрешением при масштабировании."""
    if os.name != "nt":
        return
    try:
        ctypes.windll.shcore.SetProcessDpiAwareness(1)
    except Exception:
        try:
            ctypes.windll.user32.SetProcessDPIAware()
        except Exception:
            pass


def perform_action(action: str, client_ip: str) -> tuple[int, dict]:
    """Выполняет команду. Возвращает (HTTP-код, JSON-ответ)."""
    if action not in ACTIONS:
        return 400, {"ok": False, "error": "Неизвестная команда"}
    if action not in CONFIG.get("allowed_actions", list(ACTIONS)):
        return 403, {"ok": False, "error": "Команда отключена в настройках агента"}

    LOGGER.info("ACTION %s from %s (dry_run=%s)", action, client_ip, DRY_RUN)

    if action in ("shutdown", "restart"):
        delay = int(CONFIG.get("shutdown_delay", 15))
        verb = "/s" if action == "shutdown" else "/r"
        cmd = [
            "shutdown.exe", verb, "/t", str(delay),
            "/d", "p:0:0", "/c", "VCC: команда с телефона",
        ]
        if DRY_RUN:
            set_pending(action, delay)
            return 200, {
                "ok": True, "action": action, "delay": delay, "dry_run": True,
                "message": f"[тест] {ACTION_LABELS[action]} через {delay} с",
            }
        try:
            res = _run(cmd)
        except Exception as exc:
            LOGGER.exception("Ошибка запуска shutdown")
            return 500, {"ok": False, "error": f"Не удалось выполнить команду: {exc}"}
        if res.returncode != 0:
            LOGGER.error("shutdown вернул код %s: %s", res.returncode, (res.stderr or res.stdout or "").strip())
            return 500, {
                "ok": False,
                "error": "Windows не принял команду. Проверьте права пользователя и политики системы.",
            }
        set_pending(action, delay)
        return 200, {
            "ok": True, "action": action, "delay": delay,
            "message": f"{ACTION_LABELS[action]} через {delay} с",
        }

    if action == "cancel":
        if DRY_RUN:
            clear_pending()
            return 200, {"ok": True, "action": action, "dry_run": True, "message": "[тест] Отменено"}
        try:
            res = _run(["shutdown.exe", "/a"])
        except Exception as exc:
            LOGGER.exception("Ошибка отмены shutdown")
            return 500, {"ok": False, "error": f"Не удалось отменить: {exc}"}
        clear_pending()
        if res.returncode != 0:
            return 409, {"ok": False, "error": "Нет запланированного выключения"}
        return 200, {"ok": True, "action": action, "message": "Выключение отменено"}

    if action == "sleep":
        if DRY_RUN:
            return 200, {"ok": True, "action": action, "dry_run": True, "message": "[тест] Сон"}
        try:
            _start_sleep()
        except Exception as exc:
            LOGGER.exception("Ошибка перехода в сон")
            return 500, {"ok": False, "error": f"Не удалось усыпить ПК: {exc}"}
        return 200, {"ok": True, "action": action, "message": "ПК переходит в сон (или гибернацию)"}

    # lock
    if DRY_RUN:
        return 200, {"ok": True, "action": action, "dry_run": True, "message": "[тест] Блокировка"}
    try:
        res = _run(["rundll32.exe", "user32.dll,LockWorkStation"])
    except Exception as exc:
        LOGGER.exception("Ошибка блокировки")
        return 500, {"ok": False, "error": f"Не удалось заблокировать ПК: {exc}"}
    if res.returncode != 0:
        return 500, {"ok": False, "error": "Windows не смог заблокировать сеанс"}
    return 200, {"ok": True, "action": action, "message": "Компьютер заблокирован"}


def build_status() -> dict:
    nets = get_network_info()
    primary = next((n for n in nets if n.get("primary")), nets[0] if nets else None)
    return {
        "ok": True,
        "app": APP_ID,
        "version": VERSION,
        "name": socket.gethostname(),
        "os": platform.platform(),
        "uptime_sec": int(system_uptime()),
        "agent_uptime_sec": int(time.monotonic() - START_MONOTONIC),
        "time": iso_now(),
        "macs": nets,
        "primary_mac": primary["mac"] if primary else "",
        "broadcasts": sorted({n["broadcast"] for n in nets if n.get("broadcast")}),
        "pending": get_pending(),
        "actions": [a for a in ACTIONS if a in CONFIG.get("allowed_actions", list(ACTIONS))],
        "shutdown_delay": int(CONFIG.get("shutdown_delay", 15)),
        "screenshot": bool(CONFIG.get("screenshot_enabled", True)),
        "dry_run": DRY_RUN,
    }


# ---------------------------------------------------------------------------
# Авторизация
# ---------------------------------------------------------------------------

def _rate_limited(ip: str) -> bool:
    now = time.time()
    with FAILS_LOCK:
        arr = [t for t in FAILS.get(ip, []) if now - t < FAIL_WINDOW]
        FAILS[ip] = arr
        return len(arr) >= FAIL_LIMIT


def _note_fail(ip: str) -> None:
    with FAILS_LOCK:
        FAILS.setdefault(ip, []).append(time.time())


def _clear_fails(ip: str) -> None:
    with FAILS_LOCK:
        FAILS.pop(ip, None)


# ---------------------------------------------------------------------------
# HTTP-сервер
# ---------------------------------------------------------------------------

class VccHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def server_bind(self) -> None:
        # HTTPServer.server_bind() делает обратный DNS-запрос (getfqdn),
        # который на Windows может занимать 10-15 секунд. Нам он не нужен.
        socketserver.TCPServer.server_bind(self)
        host, port = self.server_address[:2]
        self.server_name = host
        self.server_port = port


class VccHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = f"VCC/{VERSION}"
    sys_version = ""

    # -- служебное ---------------------------------------------------------

    def handle(self) -> None:
        try:
            super().handle()
        except (ConnectionResetError, ConnectionAbortedError, BrokenPipeError):
            pass

    def log_message(self, fmt: str, *args) -> None:  # noqa: A003
        try:
            path = urlparse(self.path).path
        except Exception:
            path = "-"
        LOGGER.debug("%s %s %s", self.client_address[0], self.command, path)

    def _send(self, status: int, body: bytes, content_type: str,
              extra: dict | None = None) -> None:
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        for key, value in SECURITY_HEADERS.items():
            self.send_header(key, value)
        if extra:
            for key, value in extra.items():
                self.send_header(key, value)
        self.end_headers()
        if self.command != "HEAD":
            try:
                self.wfile.write(body)
            except (BrokenPipeError, ConnectionResetError):
                pass

    def _json(self, status: int, payload: dict, extra: dict | None = None) -> None:
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self._send(status, body, "application/json; charset=utf-8", extra)

    def _error(self, status: int, message: str, extra: dict | None = None) -> None:
        self._json(status, {"ok": False, "error": message}, extra)

    def _require_auth(self) -> bool:
        ip = self.client_address[0]
        if _rate_limited(ip):
            self._error(429, "Слишком много попыток. Подождите минуту.", {"Retry-After": "60"})
            return False
        supplied = (self.headers.get("X-VCC-Token") or "").strip()
        if not supplied:
            supplied = (self.headers.get("X-Auth-Token") or "").strip()
        if not supplied:
            auth = (self.headers.get("Authorization") or "").strip()
            if auth.lower().startswith("bearer "):
                supplied = auth[7:].strip()
        if not supplied:
            try:
                from urllib.parse import parse_qs
                supplied = (parse_qs(urlparse(self.path).query).get("token") or [""])[0].strip()
            except Exception:
                supplied = ""
        if supplied and secrets.compare_digest(supplied.upper().encode("utf-8"),
                                               str(CONFIG["token"]).encode("utf-8")):
            _clear_fails(ip)
            return True
        _note_fail(ip)
        self._error(401, "Неверный код доступа")
        return False

    def _screenshot(self) -> None:
        if not bool(CONFIG.get("screenshot_enabled", True)):
            self._error(403, "Снимок экрана отключён в config.json")
            return
        global SCREENSHOT_LAST
        with SCREENSHOT_LOCK:
            now = time.monotonic()
            if now - SCREENSHOT_LAST < SCREENSHOT_MIN_INTERVAL:
                self._error(429, "Слишком часто. Подождите секунду.", {"Retry-After": "1"})
                return
            SCREENSHOT_LAST = now
            try:
                data = capture_screenshot()
            except Exception as exc:
                LOGGER.warning("Не удалось сделать снимок экрана: %s", exc)
                self._error(500, "Не удалось сделать снимок экрана")
                return
        self._send(200, data, "image/jpeg")

    # -- GET ---------------------------------------------------------------

    def do_GET(self) -> None:  # noqa: N802
        try:
            path = unquote(urlparse(self.path).path)
            if path == "/api/ping":
                self._json(200, {
                    "ok": True, "app": APP_ID, "version": VERSION,
                    "name": socket.gethostname(), "auth": True,
                })
                return
            if path == "/api/status":
                if not self._require_auth():
                    return
                self._json(200, build_status())
                return
            if path == "/api/screenshot":
                if not self._require_auth():
                    return
                self._screenshot()
                return
            if path.startswith("/api/"):
                self._error(404, "Неизвестный метод API")
                return
            self._serve_static(path)
        except (BrokenPipeError, ConnectionResetError):
            pass
        except Exception:
            LOGGER.exception("Ошибка обработки GET %s", self.path)
            try:
                self._error(500, "Внутренняя ошибка агента")
            except Exception:
                pass

    def do_HEAD(self) -> None:  # noqa: N802
        self.do_GET()

    # -- POST --------------------------------------------------------------

    def do_POST(self) -> None:  # noqa: N802
        try:
            path = unquote(urlparse(self.path).path)
            if path != "/api/power":
                self._error(404, "Неизвестный метод API")
                return
            if not self._require_auth():
                return

            try:
                length = int(self.headers.get("Content-Length") or "0")
            except ValueError:
                length = 0
            if length <= 0 or length > 4096:
                self._error(400, "Пустой или слишком большой запрос")
                return
            raw = self.rfile.read(length)
            try:
                payload = json.loads(raw.decode("utf-8"))
            except Exception:
                self._error(400, "Некорректный JSON")
                return
            if not isinstance(payload, dict):
                self._error(400, "Ожидается JSON-объект")
                return
            action = str(payload.get("action", "")).strip().lower()
            status, result = perform_action(action, self.client_address[0])
            self._json(status, result)
        except (BrokenPipeError, ConnectionResetError):
            pass
        except Exception:
            LOGGER.exception("Ошибка обработки POST %s", self.path)
            try:
                self._error(500, "Внутренняя ошибка агента")
            except Exception:
                pass

    # -- статика -----------------------------------------------------------

    def _serve_static(self, url_path: str) -> None:
        rel = url_path.lstrip("/") or "index.html"
        if any(part.startswith(".") for part in Path(rel).parts):
            self._error(404, "Файл не найден")
            return
        candidate = (WEB_DIR / rel).resolve()
        try:
            candidate.relative_to(WEB_DIR)
        except ValueError:
            self._error(404, "Файл не найден")
            return
        if candidate.is_dir():
            candidate = candidate / "index.html"
        if not candidate.is_file():
            self._error(404, "Файл не найден")
            return

        try:
            data = candidate.read_bytes()
        except OSError:
            self._error(404, "Файл не найден")
            return

        suffix = candidate.suffix.lower()
        content_type = MIME_TYPES.get(suffix) or mimetypes.guess_type(candidate.name)[0] or "application/octet-stream"
        extra = {}
        name = candidate.name.lower()
        if name in ("index.html", "sw.js", "manifest.webmanifest"):
            extra["Cache-Control"] = "no-cache"
        else:
            extra["Cache-Control"] = "public, max-age=600"
        if suffix == ".html":
            extra["Content-Security-Policy"] = (
                "default-src 'self'; img-src 'self' data:; "
                "style-src 'self' 'unsafe-inline'; script-src 'self'; "
                "connect-src 'self'; manifest-src 'self'; "
                "base-uri 'none'; form-action 'self'"
            )
        if name == "sw.js":
            extra["Service-Worker-Allowed"] = "/"
        self._send(200, data, content_type, extra)


# ---------------------------------------------------------------------------
# Обнаружение в сети (для Android-приложения)
# ---------------------------------------------------------------------------

def discovery_loop(port: int, stop_event: threading.Event) -> None:
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        sock.bind(("0.0.0.0", DISCOVERY_PORT))
    except OSError as exc:
        LOGGER.warning("UDP %s занят, автопоиск работать не будет: %s", DISCOVERY_PORT, exc)
        sock.close()
        return
    sock.settimeout(1.0)
    LOGGER.info("Автопоиск VCC слушает UDP %s", DISCOVERY_PORT)
    while not stop_event.is_set():
        try:
            data, addr = sock.recvfrom(512)
        except socket.timeout:
            continue
        except OSError:
            break
        if data.strip() == DISCOVERY_REQUEST:
            reply = {
                "app": APP_ID,
                "version": VERSION,
                "name": socket.gethostname(),
                "port": port,
            }
            try:
                sock.sendto(json.dumps(reply, ensure_ascii=False).encode("utf-8"), addr)
            except OSError:
                pass
    sock.close()


# ---------------------------------------------------------------------------
# Запуск
# ---------------------------------------------------------------------------

def write_pairing(cfg: dict, nets: list[dict]) -> None:
    primary = next((n for n in nets if n.get("primary")), nets[0] if nets else None)
    ip = primary["ip"] if primary else local_ip()
    base = f"http://{ip}:{cfg['port']}"
    lines = [
        "VCC Agent — данные для подключения",
        "=" * 44,
        f"Компьютер : {socket.gethostname()}",
        f"Адрес     : {base}",
        f"Код       : {cfg['token']}",
        f"Ссылка    : {base}/#t={cfg['token']}",
        f"Порт      : {cfg['port']}",
    ]
    if primary:
        lines.append(f"MAC       : {primary['mac']}  ({primary['name']})")
        if primary.get("broadcast"):
            lines.append(f"Broadcast : {primary['broadcast']}")
    if len(nets) > 1:
        lines.append("")
        lines.append("Другие адреса:")
        for n in nets:
            lines.append(f"  {n['ip']:15s}  {n['mac']}  {n['name']}")
    lines += [
        "",
        "Откройте эту ссылку на телефоне или введите адрес и код",
        "в приложении VCC. Телефон должен быть в той же Wi-Fi сети.",
        "",
    ]
    try:
        PAIRING_PATH.write_text("\n".join(lines), encoding="utf-8-sig")
    except OSError as exc:
        LOGGER.warning("Не удалось записать pairing.txt: %s", exc)


def print_banner(cfg: dict, nets: list[dict]) -> None:
    primary = next((n for n in nets if n.get("primary")), nets[0] if nets else None)
    ip = primary["ip"] if primary else local_ip()
    base = f"http://{ip}:{cfg['port']}"
    out("")
    out("=" * 60)
    out(f"  {APP_NAME} {VERSION} — Virtual Computer Controller")
    out("=" * 60)
    out(f"  ПК        : {socket.gethostname()}")
    out(f"  Адрес     : {base}")
    out(f"  Код       : {cfg['token']}")
    out(f"  Ссылка    : {base}/#t={cfg['token']}")
    if primary:
        out(f"  MAC       : {primary['mac']}  ({primary['name']})")
    out(f"  Порт      : {cfg['port']}   Автопоиск UDP: {DISCOVERY_PORT}")
    if DRY_RUN:
        out("  РЕЖИМ ТЕСТА: команды не выполняются, только имитируются")
    out("=" * 60)
    out("  Не закрывайте это окно, если хотите управлять ПК.")
    out("  Автозапуск: install-autostart.ps1")
    out("")


def main() -> int:
    global CONFIG, DRY_RUN

    parser = argparse.ArgumentParser(description="VCC Agent — управление ПК с телефона")
    parser.add_argument("--port", type=int, default=None, help="порт HTTP (по умолчанию 8765)")
    parser.add_argument("--bind", default=None, help="адрес прослушивания (по умолчанию 0.0.0.0)")
    parser.add_argument("--dry-run", action="store_true", help="не выполнять команды, только имитировать")
    parser.add_argument("--no-discovery", action="store_true", help="отключить UDP-автопоиск")
    parser.add_argument("--verbose", action="store_true", help="подробный лог")
    args = parser.parse_args()

    CONFIG = load_config()
    set_dpi_awareness()
    if args.port is not None:
        CONFIG["port"] = min(65535, max(1024, int(args.port)))
    if args.bind:
        CONFIG["bind"] = args.bind
    DRY_RUN = bool(args.dry_run or os.environ.get("VCC_DRY_RUN") == "1")

    setup_logging(args.verbose)
    LOGGER.info("%s %s запускается (python %s, dry_run=%s)",
                APP_NAME, VERSION, platform.python_version(), DRY_RUN)

    try:
        server = VccHTTPServer((CONFIG["bind"], CONFIG["port"]), VccHandler)
    except OSError as exc:
        out("")
        out(f"Не удалось занять порт {CONFIG['port']}: {exc}")
        out("Возможно, VCC Agent уже запущен. Проверьте процессы Python.")
        LOGGER.error("Не удалось запустить сервер: %s", exc)
        return 2

    stop_event = threading.Event()
    if not args.no_discovery:
        threading.Thread(
            target=discovery_loop, args=(CONFIG["port"], stop_event),
            name="vcc-discovery", daemon=True,
        ).start()

    nets = get_network_info(force=True)
    write_pairing(CONFIG, nets)
    print_banner(CONFIG, nets)
    LOGGER.info("HTTP-сервер слушает %s:%s", CONFIG["bind"], CONFIG["port"])

    try:
        server.serve_forever(poll_interval=0.5)
    except KeyboardInterrupt:
        out("\nОстановка VCC Agent…")
    finally:
        stop_event.set()
        server.server_close()
        LOGGER.info("VCC Agent остановлен")
    return 0


if __name__ == "__main__":
    try:
        if sys.stdout is not None and hasattr(sys.stdout, "reconfigure"):
            sys.stdout.reconfigure(encoding="utf-8", errors="replace")
        if sys.stderr is not None and hasattr(sys.stderr, "reconfigure"):
            sys.stderr.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass
    sys.exit(main())
