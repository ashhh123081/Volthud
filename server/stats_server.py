#!/usr/bin/env python3
"""
VoltHUD PC Telemetry & Live Audio Server for Arch Linux.

Streams real-time CPU, GPU (NVIDIA + AMD iGPU), RAM, VRAM, thermals, fans,
storage, network, battery, top processes, master volume, active audio apps,
stereo L/R VU levels, and a 24-band FFT spectrum over TCP (JSON Lines).

Also supports UDP LAN auto-discovery and remote volume/mute control from
the VoltHUD Android tablet app.
"""

from __future__ import annotations

import argparse
import array
import cmath
import json
import math
import os
import platform
import random
import re
import shutil
import socket
import struct
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import Any

try:
    import psutil  # type: ignore
except ImportError:
    psutil = None

try:
    import pulsectl  # type: ignore
except ImportError:
    pulsectl = None


# ---------------------------------------------------------------------------
# Fast Pure-Python Radix-2 FFT (no numpy required)
# ---------------------------------------------------------------------------

FFT_SIZE = 512
SAMPLE_RATE = 22050
NUM_BANDS = 24

_HANN_WINDOW = [
    0.5 * (1.0 - math.cos(2.0 * math.pi * i / (FFT_SIZE - 1)))
    for i in range(FFT_SIZE)
]

_BIT_REV = [0] * FFT_SIZE
_BITS = int(math.log2(FFT_SIZE))
for _i in range(FFT_SIZE):
    _r = 0
    _x = _i
    for _ in range(_BITS):
        _r = (_r << 1) | (_x & 1)
        _x >>= 1
    _BIT_REV[_i] = _r

_TWIDDLES: list[list[complex]] = []
_size = 2
while _size <= FFT_SIZE:
    _half = _size // 2
    _TWIDDLES.append([cmath.exp(-2j * math.pi * k / _size) for k in range(_half)])
    _size <<= 1


def _build_band_bins(num_bands: int = NUM_BANDS) -> list[tuple[int, int]]:
    f_min = 42.0
    f_max = 9800.0
    nyquist = SAMPLE_RATE / 2.0
    max_bin = FFT_SIZE // 2 - 1
    edges = [
        f_min * ((f_max / f_min) ** (i / num_bands))
        for i in range(num_bands + 1)
    ]
    bins: list[tuple[int, int]] = []
    for i in range(num_bands):
        lo = max(1, int(round(edges[i] / nyquist * max_bin)))
        hi = max(lo + 1, int(round(edges[i + 1] / nyquist * max_bin)))
        hi = min(hi, max_bin + 1)
        bins.append((lo, hi))
    return bins


_BAND_BINS = _build_band_bins(NUM_BANDS)
# Slight treble lift so music fills the whole visualizer gracefully
_BAND_TILT = [0.85 + 0.55 * (i / (NUM_BANDS - 1)) for i in range(NUM_BANDS)]


def compute_fft_bands(mono_samples: list[float]) -> list[float]:
    buf = [0j] * FFT_SIZE
    for i in range(FFT_SIZE):
        buf[_BIT_REV[i]] = mono_samples[i] * _HANN_WINDOW[i]

    stage_size = 2
    for twiddles in _TWIDDLES:
        half = stage_size // 2
        for start in range(0, FFT_SIZE, stage_size):
            for k in range(half):
                u = buf[start + k]
                v = buf[start + k + half] * twiddles[k]
                buf[start + k] = u + v
                buf[start + k + half] = u - v
        stage_size <<= 1

    scale = 2.0 / (FFT_SIZE * 0.5)
    half_n = FFT_SIZE // 2
    mags = [abs(buf[i]) * scale for i in range(half_n)]

    out: list[float] = []
    for idx, (lo, hi) in enumerate(_BAND_BINS):
        if hi <= lo:
            val = mags[min(lo, half_n - 1)]
        else:
            # Blend max & mean for crisp yet full-bodied bars
            seg = mags[lo:hi]
            val = 0.65 * max(seg) + 0.35 * (sum(seg) / len(seg))
        val *= _BAND_TILT[idx]
        db = 20.0 * math.log10(max(val, 1e-6))
        # Map [-54 dB .. -4 dB] -> [0.0 .. 1.0]
        norm = (db + 54.0) / 50.0
        norm = max(0.0, min(1.0, norm))
        # Slight curve for punchy dynamics
        out.append(norm ** 1.15)
    return out


def amp_to_meter(val: float, floor_db: float = -54.0) -> float:
    if val <= 1e-6:
        return 0.0
    db = 20.0 * math.log10(val)
    return max(0.0, min(1.0, (db - floor_db) / (-floor_db)))


def read_text(path: Path) -> str | None:
    try:
        return path.read_text(encoding="utf-8", errors="ignore").strip()
    except OSError:
        return None


def read_float(path: Path) -> float | None:
    raw = read_text(path)
    if raw is None:
        return None
    try:
        return float(raw)
    except ValueError:
        return None


def get_lan_ip() -> str:
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            return s.getsockname()[0]
    except OSError:
        try:
            return socket.gethostbyname(socket.gethostname())
        except OSError:
            return "127.0.0.1"


def shorten_cpu_name(name: str) -> str:
    name = re.sub(r"\s+w/\s+.*$", "", name, flags=re.IGNORECASE)
    name = re.sub(r"\(R\)|\(TM\)|Processor|\d+-Core\s+", "", name, flags=re.IGNORECASE)
    name = re.sub(r"\s+", " ", name).strip()
    return name.replace("AMD ", "").replace("Intel Core ", "Core ")


def shorten_gpu_name(name: str) -> str:
    name = re.sub(r"^NVIDIA\s+GeForce\s+", "", name, flags=re.IGNORECASE)
    name = re.sub(r"\s+GPU$", "", name, flags=re.IGNORECASE)
    name = re.sub(r"\s+Max-Q.*$", "", name, flags=re.IGNORECASE)
    return re.sub(r"\s+", " ", name).strip()


# ---------------------------------------------------------------------------
# Hardware Telemetry Collector
# ---------------------------------------------------------------------------

class SystemCollector:
    def __init__(self, demo: bool = False) -> None:
        self.demo = demo
        self.hostname = socket.gethostname()
        self.kernel = platform.release().split("-")[0]
        self.cpu_name = self._detect_cpu_name()
        self.distro = self._detect_distro()
        self.hwmon_map = self._scan_hwmon()
        self.amdgpu_card = self._find_amdgpu_card()
        self.has_nvidia_smi = shutil.which("nvidia-smi") is not None
        self.has_playerctl = shutil.which("playerctl") is not None
        self.boot_time = psutil.boot_time() if psutil else time.time()

        self._lock = threading.Lock()
        self._latest: dict[str, Any] = {}
        self._last_net = psutil.net_io_counters() if psutil else None
        self._last_disk = psutil.disk_io_counters() if psutil else None
        self._last_io_t = time.monotonic()
        self._last_media_t = 0.0
        self._cached_media: dict[str, str] = {"title": "", "artist": "", "status": ""}
        self._stop = False
        self._demo_phase = 0.0

        # Warm up psutil CPU counters
        if psutil:
            psutil.cpu_percent(interval=None, percpu=True)
            for p in psutil.process_iter(["pid", "name"]):
                try:
                    p.cpu_percent(interval=None)
                except (psutil.NoSuchProcess, psutil.AccessDenied):
                    pass

        self._latest = self._collect_once()

    def _detect_cpu_name(self) -> str:
        raw = read_text(Path("/proc/cpuinfo")) or ""
        for line in raw.splitlines():
            if line.lower().startswith("model name") and ":" in line:
                return shorten_cpu_name(line.split(":", 1)[1].strip())
        return platform.processor() or "CPU"

    def _detect_distro(self) -> str:
        raw = read_text(Path("/etc/os-release")) or ""
        for line in raw.splitlines():
            if line.startswith("PRETTY_NAME="):
                return line.split("=", 1)[1].strip().strip('"')
        return "Linux"

    def _scan_hwmon(self) -> dict[str, list[Path]]:
        mapping: dict[str, list[Path]] = {}
        base = Path("/sys/class/hwmon")
        if not base.exists():
            return mapping
        for entry in sorted(base.iterdir()):
            name = read_text(entry / "name")
            if name:
                mapping.setdefault(name.lower(), []).append(entry)
        return mapping

    def _find_amdgpu_card(self) -> Path | None:
        base = Path("/sys/class/drm")
        if not base.exists():
            return None
        for entry in sorted(base.glob("card*/device")):
            if (entry / "gpu_busy_percent").exists():
                return entry
        return None

    def start(self) -> None:
        t = threading.Thread(target=self._loop, name="telemetry", daemon=True)
        t.start()

    def stop(self) -> None:
        self._stop = True

    def get(self) -> dict[str, Any]:
        with self._lock:
            return self._latest

    def _loop(self) -> None:
        while not self._stop:
            start = time.monotonic()
            try:
                snap = self._collect_once()
                with self._lock:
                    self._latest = snap
            except Exception as exc:  # noqa: BLE001
                print(f"[telemetry] error: {exc}", file=sys.stderr)
            elapsed = time.monotonic() - start
            time.sleep(max(0.15, 0.85 - elapsed))

    def _read_cpu_temp(self) -> float | None:
        for key in ("k10temp", "zenpower", "coretemp", "acpitz"):
            for hm in self.hwmon_map.get(key, []):
                val = read_float(hm / "temp1_input")
                if val is not None and 0 < val < 150000:
                    return round(val / 1000.0, 1)
        return None

    def _read_fans(self) -> list[dict[str, Any]]:
        # Prefer lenovo_wmi_other or hwmon entries that report live non-zero RPM
        candidates: list[list[dict[str, Any]]] = []
        order = sorted(
            self.hwmon_map.items(),
            key=lambda kv: (0 if "wmi" in kv[0] else 1, kv[0]),
        )
        for name, paths in order:
            for hm in paths:
                fans: list[dict[str, Any]] = []
                for fpath in sorted(hm.glob("fan*_input")):
                    rpm = read_float(fpath)
                    if rpm is None:
                        continue
                    idx_match = re.search(r"fan(\d+)_input", fpath.name)
                    idx = idx_match.group(1) if idx_match else "1"
                    max_rpm = read_float(hm / f"fan{idx}_max") or 5500.0
                    fans.append({
                        "label": f"FAN {idx}",
                        "rpm": int(round(rpm)),
                        "max": int(round(max_rpm)) if max_rpm > 0 else 5500,
                    })
                if fans:
                    if any(f["rpm"] > 0 for f in fans):
                        return fans[:4]
                    candidates.append(fans[:4])
        return candidates[0] if candidates else []

    def _read_extra_temps(self) -> dict[str, float]:
        temps: dict[str, float] = {}
        nvme_vals: list[float] = []
        for hm in self.hwmon_map.get("nvme", []):
            v = read_float(hm / "temp1_input")
            if v is not None and v > 0:
                nvme_vals.append(v / 1000.0)
        if nvme_vals:
            temps["nvme"] = round(max(nvme_vals), 1)

        dimm_vals: list[float] = []
        for hm in self.hwmon_map.get("spd5118", []):
            v = read_float(hm / "temp1_input")
            if v is not None and v > 0:
                dimm_vals.append(v / 1000.0)
        if dimm_vals:
            temps["ram"] = round(max(dimm_vals), 1)

        for key, paths in self.hwmon_map.items():
            if "phy" in key or "iwlwifi" in key or "wifi" in key:
                for hm in paths:
                    v = read_float(hm / "temp1_input")
                    if v is not None and v > 0:
                        temps["wifi"] = round(v / 1000.0, 1)
                        break
        return temps

    def _read_nvidia_gpu(self) -> dict[str, Any] | None:
        if not self.has_nvidia_smi:
            return None
        try:
            proc = subprocess.run(
                [
                    "nvidia-smi",
                    "--query-gpu=name,utilization.gpu,memory.used,memory.total,"
                    "temperature.gpu,power.draw,clocks.gr,clocks.mem,fan.speed",
                    "--format=csv,noheader,nounits",
                ],
                capture_output=True,
                text=True,
                timeout=1.5,
                check=False,
            )
            if proc.returncode != 0 or not proc.stdout.strip():
                return None
            line = proc.stdout.strip().splitlines()[0]
            parts = [p.strip() for p in line.split(",")]
            if len(parts) < 8:
                return None

            def num(s: str) -> float | None:
                if not s or "N/A" in s or "not supported" in s.lower():
                    return None
                try:
                    return float(s)
                except ValueError:
                    return None

            return {
                "name": shorten_gpu_name(parts[0]),
                "util": num(parts[1]) or 0.0,
                "vram_used": num(parts[2]) or 0.0,
                "vram_total": num(parts[3]) or 0.0,
                "temp": num(parts[4]),
                "power": num(parts[5]),
                "clock": num(parts[6]),
                "mem_clock": num(parts[7]),
                "fan": num(parts[8]) if len(parts) > 8 else None,
            }
        except (subprocess.SubprocessError, OSError):
            return None

    def _read_amd_igpu(self) -> dict[str, Any] | None:
        if not self.amdgpu_card:
            return None
        busy = read_float(self.amdgpu_card / "gpu_busy_percent")
        vram_used = read_float(self.amdgpu_card / "mem_info_vram_used")
        vram_total = read_float(self.amdgpu_card / "mem_info_vram_total")
        temp = None
        power = None
        freq = None
        for hm in self.hwmon_map.get("amdgpu", []):
            t = read_float(hm / "temp1_input")
            if t is not None:
                temp = round(t / 1000.0, 1)
            p = read_float(hm / "power1_average") or read_float(hm / "power1_input")
            if p is not None:
                power = round(p / 1_000_000.0, 1)
            f = read_float(hm / "freq1_input")
            if f is not None:
                freq = round(f / 1_000_000.0, 0)
            break
        return {
            "name": "Radeon iGPU",
            "util": round(busy or 0.0, 1),
            "vram_used": round((vram_used or 0.0) / (1024 * 1024), 0),
            "vram_total": round((vram_total or 0.0) / (1024 * 1024), 0),
            "temp": temp,
            "power": power,
            "clock": freq,
        }

    def _read_media(self) -> dict[str, str]:
        now = time.monotonic()
        if now - self._last_media_t < 2.0:
            return self._cached_media
        self._last_media_t = now
        if self.has_playerctl:
            try:
                proc = subprocess.run(
                    ["playerctl", "metadata", "--format", "{{status}}\t{{artist}}\t{{title}}"],
                    capture_output=True,
                    text=True,
                    timeout=0.8,
                    check=False,
                )
                if proc.returncode == 0 and proc.stdout.strip():
                    parts = proc.stdout.strip().split("\t")
                    self._cached_media = {
                        "status": parts[0] if len(parts) > 0 else "",
                        "artist": parts[1] if len(parts) > 1 else "",
                        "title": parts[2] if len(parts) > 2 else "",
                    }
                    return self._cached_media
            except (subprocess.SubprocessError, OSError):
                pass
        self._cached_media = {"title": "", "artist": "", "status": ""}
        return self._cached_media

    def _collect_demo(self) -> dict[str, Any]:
        self._demo_phase += 0.35
        ph = self._demo_phase
        cores = [
            round(max(4.0, min(98.0, 42.0 + 28.0 * math.sin(ph + i * 0.65) + random.uniform(-6, 6))), 1)
            for i in range(16)
        ]
        cpu_util = round(sum(cores) / len(cores), 1)
        gpu_util = round(max(12.0, min(99.0, 74.0 + 18.0 * math.sin(ph * 0.7))), 1)
        return {
            "host": self.hostname,
            "os": self.distro,
            "kernel": self.kernel,
            "ip": get_lan_ip(),
            "uptime": int(time.time() - self.boot_time),
            "cpu": {
                "name": self.cpu_name,
                "util": cpu_util,
                "cores": cores,
                "freq": round(3.85 + 0.8 * math.sin(ph * 0.5), 2),
                "freq_max": 5.10,
                "temp": round(68.0 + 9.0 * math.sin(ph * 0.3), 1),
                "load": [2.41, 2.08, 1.85],
                "procs": 284,
            },
            "gpu": {
                "name": "RTX 5060 Laptop",
                "util": gpu_util,
                "vram_used": 4120.0,
                "vram_total": 8151.0,
                "temp": round(71.5 + 6.0 * math.sin(ph * 0.4), 1),
                "power": round(48.0 + 22.0 * math.sin(ph * 0.7), 1),
                "clock": round(1740 + 280 * math.sin(ph * 0.6), 0),
                "mem_clock": 11001.0,
                "fan": None,
            },
            "igpu": {
                "name": "Radeon 780M",
                "util": round(14.0 + 8.0 * math.sin(ph * 0.5), 1),
                "vram_used": 512.0,
                "vram_total": 2048.0,
                "temp": 56.0,
                "power": 11.4,
                "clock": 1100.0,
            },
            "ram": {
                "used": 14.8,
                "total": 31.3,
                "pct": 47.3,
                "swap_used": 0.4,
                "swap_total": 8.0,
                "swap_pct": 5.0,
            },
            "temps": {"nvme": 52.0, "ram": 48.5, "wifi": 46.0},
            "fans": [
                {"label": "FAN 1", "rpm": int(3200 + 400 * math.sin(ph * 0.4)), "max": 5200},
                {"label": "FAN 2", "rpm": int(3150 + 380 * math.sin(ph * 0.4)), "max": 5200},
            ],
            "disk": {
                "used": 242.0,
                "total": 914.0,
                "pct": 26.5,
                "read_mb": round(max(0.0, 24.0 + 20.0 * math.sin(ph * 1.1)), 1),
                "write_mb": round(max(0.0, 8.5 + 7.0 * math.cos(ph * 0.9)), 1),
            },
            "net": {
                "rx_bps": int(abs(math.sin(ph * 0.8)) * 18_500_000),
                "tx_bps": int(abs(math.cos(ph * 0.6)) * 2_400_000),
                "iface": "wlan0",
            },
            "bat": {"pct": 94, "plugged": True, "status": "Charging", "power_w": 0.0},
            "media": {"status": "Playing", "artist": "Synthwave Radio", "title": "Midnight Telemetry"},
            "procs": [
                {"name": "Cyberpunk2077", "cpu": 184.2, "mem": 22.4},
                {"name": "firefox", "cpu": 24.6, "mem": 9.8},
                {"name": "Spotify", "cpu": 8.1, "mem": 3.2},
                {"name": "Discord", "cpu": 5.4, "mem": 4.1},
                {"name": "pipewire", "cpu": 2.9, "mem": 0.4},
            ],
        }

    def _collect_once(self) -> dict[str, Any]:
        if self.demo:
            return self._collect_demo()

        now = time.monotonic()
        dt = max(0.05, now - self._last_io_t)
        self._last_io_t = now

        # CPU
        cpu_util = 0.0
        cores: list[float] = []
        freq_cur = 0.0
        freq_max = 0.0
        load = [0.0, 0.0, 0.0]
        proc_count = 0
        if psutil:
            cores = [round(c, 1) for c in psutil.cpu_percent(interval=None, percpu=True)]
            cpu_util = round(sum(cores) / len(cores), 1) if cores else 0.0
            cf = psutil.cpu_freq()
            if cf:
                freq_cur = round(cf.current / 1000.0, 2)
                freq_max = round(cf.max / 1000.0, 2) if cf.max else 0.0
            try:
                load = [round(x, 2) for x in os.getloadavg()]
            except OSError:
                pass
            proc_count = len(psutil.pids())

        # Memory
        ram_info = {"used": 0.0, "total": 0.0, "pct": 0.0, "swap_used": 0.0, "swap_total": 0.0, "swap_pct": 0.0}
        if psutil:
            vm = psutil.virtual_memory()
            sm = psutil.swap_memory()
            gib = 1024.0 ** 3
            ram_info = {
                "used": round(vm.used / gib, 1),
                "total": round(vm.total / gib, 1),
                "pct": round(vm.percent, 1),
                "swap_used": round(sm.used / gib, 1),
                "swap_total": round(sm.total / gib, 1),
                "swap_pct": round(sm.percent, 1),
            }

        # Disk
        disk_info = {"used": 0.0, "total": 0.0, "pct": 0.0, "read_mb": 0.0, "write_mb": 0.0}
        if psutil:
            gib = 1024.0 ** 3
            try:
                du = psutil.disk_usage("/")
                disk_info["used"] = round(du.used / gib, 1)
                disk_info["total"] = round(du.total / gib, 1)
                disk_info["pct"] = round(du.percent, 1)
            except OSError:
                pass
            cur_disk = psutil.disk_io_counters()
            if cur_disk and self._last_disk:
                dr = max(0, cur_disk.read_bytes - self._last_disk.read_bytes)
                dw = max(0, cur_disk.write_bytes - self._last_disk.write_bytes)
                disk_info["read_mb"] = round(dr / dt / (1024.0 * 1024.0), 1)
                disk_info["write_mb"] = round(dw / dt / (1024.0 * 1024.0), 1)
            self._last_disk = cur_disk

        # Network
        net_info: dict[str, Any] = {"rx_bps": 0, "tx_bps": 0, "iface": ""}
        if psutil:
            cur_net = psutil.net_io_counters()
            if cur_net and self._last_net:
                net_info["rx_bps"] = int(max(0, cur_net.bytes_recv - self._last_net.bytes_recv) / dt)
                net_info["tx_bps"] = int(max(0, cur_net.bytes_sent - self._last_net.bytes_sent) / dt)
            self._last_net = cur_net
            # Detect active non-loopback iface
            stats = psutil.net_if_stats()
            best_if = ""
            for ifname, st in stats.items():
                if ifname == "lo" or ifname.startswith(("docker", "br-", "veth")):
                    continue
                if st.isup:
                    best_if = ifname
                    if ifname.startswith(("en", "eth", "wl")):
                        break
            net_info["iface"] = best_if

        # Battery
        bat_info: dict[str, Any] | None = None
        if psutil:
            bat = psutil.sensors_battery()
            if bat is not None:
                power_w = 0.0
                for hm in self.hwmon_map.get("BAT0".lower(), []):
                    pw = read_float(hm / "power1_input")
                    if pw is not None:
                        power_w = round(pw / 1_000_000.0, 1)
                bat_info = {
                    "pct": int(round(bat.percent)),
                    "plugged": bool(bat.power_plugged),
                    "status": "Charging" if bat.power_plugged and bat.percent < 99 else ("AC" if bat.power_plugged else "Battery"),
                    "power_w": power_w,
                }

        # Top processes (aggregate briefly, cheap!)
        procs: list[dict[str, Any]] = []
        if psutil:
            raw_procs: list[dict[str, Any]] = []
            for p in psutil.process_iter(["name", "cpu_percent", "memory_percent"]):
                try:
                    info = p.info
                    cp = info.get("cpu_percent") or 0.0
                    mp = info.get("memory_percent") or 0.0
                    if cp < 0.2 and mp < 0.5:
                        continue
                    raw_procs.append({
                        "name": (info.get("name") or "?")[:22],
                        "cpu": round(float(cp), 1),
                        "mem": round(float(mp), 1),
                    })
                except (psutil.NoSuchProcess, psutil.AccessDenied):
                    continue
            raw_procs.sort(key=lambda x: (x["cpu"], x["mem"]), reverse=True)
            procs = raw_procs[:5]

        return {
            "host": self.hostname,
            "os": self.distro,
            "kernel": self.kernel,
            "ip": get_lan_ip(),
            "uptime": int(max(0, time.time() - self.boot_time)),
            "cpu": {
                "name": self.cpu_name,
                "util": cpu_util,
                "cores": cores,
                "freq": freq_cur,
                "freq_max": freq_max,
                "temp": self._read_cpu_temp(),
                "load": load,
                "procs": proc_count,
            },
            "gpu": self._read_nvidia_gpu(),
            "igpu": self._read_amd_igpu(),
            "ram": ram_info,
            "temps": self._read_extra_temps(),
            "fans": self._read_fans(),
            "disk": disk_info,
            "net": net_info,
            "bat": bat_info,
            "media": self._read_media(),
            "procs": procs,
        }


# ---------------------------------------------------------------------------
# Audio Monitor (PipeWire / PulseAudio via parec + pulsectl/pactl)
# ---------------------------------------------------------------------------

class AudioMonitor:
    def __init__(self, enabled: bool = True, demo: bool = False) -> None:
        self.enabled = enabled
        self.demo = demo
        self._stop = False
        self._lock = threading.Lock()
        self._meta_lock = threading.Lock()
        self._has_pactl = shutil.which("pactl") is not None
        self._has_parec = shutil.which("parec") is not None
        self._demo_phase = 0.0
        self._demo_vol = 68

        self._state: dict[str, Any] = {
            "volume": 0,
            "muted": False,
            "sink": "No audio",
            "rms": 0.0,
            "rms_l": 0.0,
            "rms_r": 0.0,
            "peak": 0.0,
            "peak_l": 0.0,
            "peak_r": 0.0,
            "db": -60.0,
            "bands": [0.0] * NUM_BANDS,
            "apps": [],
            "playing": False,
        }

        self._sink_name = ""
        self._sink_desc = ""
        self._volume = 0
        self._muted = False
        self._apps: list[str] = []
        self._smooth_bands = [0.0] * NUM_BANDS
        self._smooth_rms_l = 0.0
        self._smooth_rms_r = 0.0
        self._smooth_peak_l = 0.0
        self._smooth_peak_r = 0.0
        self._last_parec_proc: subprocess.Popen[bytes] | None = None
        self._pulse_ctl_lock = threading.Lock()

    def start(self) -> None:
        if not self.enabled:
            return
        if self.demo:
            threading.Thread(target=self._demo_loop, name="audio-demo", daemon=True).start()
            return
        threading.Thread(target=self._meta_loop, name="audio-meta", daemon=True).start()
        threading.Thread(target=self._capture_loop, name="audio-cap", daemon=True).start()

    def stop(self) -> None:
        self._stop = True
        if self._last_parec_proc and self._last_parec_proc.poll() is None:
            self._last_parec_proc.terminate()

    def get(self) -> dict[str, Any]:
        with self._lock:
            return dict(self._state)

    # -- Volume control API (called from TCP command handler) --

    def set_volume(self, value: int) -> None:
        vol = max(0, min(150, int(value)))
        if self.demo:
            self._demo_vol = vol
            with self._lock:
                self._state["volume"] = vol
            return
        self._apply_volume(vol)

    def delta_volume(self, delta: int) -> None:
        if self.demo:
            self.set_volume(self._demo_vol + int(delta))
            return
        with self._meta_lock:
            cur = self._volume
        self._apply_volume(max(0, min(150, cur + int(delta))))

    def toggle_mute(self) -> None:
        if self.demo:
            with self._lock:
                self._state["muted"] = not self._state["muted"]
            return
        with self._pulse_ctl_lock:
            if pulsectl:
                try:
                    with pulsectl.Pulse("volthud-ctl") as pulse:
                        sink = pulse.get_sink_by_name(pulse.server_info().default_sink_name)
                        new_mute = not bool(sink.mute)
                        pulse.mute(sink, new_mute)
                        with self._meta_lock:
                            self._muted = new_mute
                        with self._lock:
                            self._state["muted"] = new_mute
                        return
                except Exception:  # noqa: BLE001
                    pass
            if self._has_pactl:
                subprocess.run(
                    ["pactl", "set-sink-mute", "@DEFAULT_SINK@", "toggle"],
                    timeout=1.5,
                    check=False,
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                )
                self._refresh_meta_once()

    def _apply_volume(self, vol_pct: int) -> None:
        with self._pulse_ctl_lock:
            if pulsectl:
                try:
                    with pulsectl.Pulse("volthud-ctl") as pulse:
                        sink = pulse.get_sink_by_name(pulse.server_info().default_sink_name)
                        pulse.volume_set_all_chans(sink, vol_pct / 100.0)
                        with self._meta_lock:
                            self._volume = vol_pct
                        with self._lock:
                            self._state["volume"] = vol_pct
                        return
                except Exception:  # noqa: BLE001
                    pass
            if self._has_pactl:
                subprocess.run(
                    ["pactl", "set-sink-volume", "@DEFAULT_SINK@", f"{vol_pct}%"],
                    timeout=1.5,
                    check=False,
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                )
                with self._meta_lock:
                    self._volume = vol_pct
                with self._lock:
                    self._state["volume"] = vol_pct

    # -- Metadata polling (volume, mute, sink name, active apps) --

    def _refresh_meta_once(self) -> None:
        sink_name = ""
        sink_desc = ""
        vol = 0
        muted = False
        apps: list[str] = []

        if pulsectl:
            try:
                with pulsectl.Pulse("volthud-meta") as pulse:
                    sink_name = pulse.server_info().default_sink_name
                    sink = pulse.get_sink_by_name(sink_name)
                    sink_desc = (sink.description or sink_name).strip()
                    vol = int(round(pulse.volume_get_all_chans(sink) * 100))
                    muted = bool(sink.mute)
                    seen: set[str] = set()
                    for si in pulse.sink_input_list():
                        if getattr(si, "corked", False):
                            continue
                        props = getattr(si, "proplist", {}) or {}
                        app = (
                            props.get("application.name")
                            or props.get("media.name")
                            or si.name
                            or ""
                        ).strip()
                        if app and app.lower() not in seen:
                            seen.add(app.lower())
                            apps.append(app[:20])
                with self._meta_lock:
                    self._sink_name = sink_name
                    self._sink_desc = self._short_sink(sink_desc)
                    self._volume = vol
                    self._muted = muted
                    self._apps = apps[:6]
                with self._lock:
                    self._state["volume"] = vol
                    self._state["muted"] = muted
                    self._state["sink"] = self._sink_desc
                    self._state["apps"] = self._apps
                return
            except Exception:  # noqa: BLE001
                pass

        if self._has_pactl:
            try:
                p_sink = subprocess.run(["pactl", "get-default-sink"], capture_output=True, text=True, timeout=1.0, check=False)
                sink_name = p_sink.stdout.strip()
                p_vol = subprocess.run(["pactl", "get-sink-volume", "@DEFAULT_SINK@"], capture_output=True, text=True, timeout=1.0, check=False)
                m = re.search(r"(\d+)%", p_vol.stdout)
                if m:
                    vol = int(m.group(1))
                p_mute = subprocess.run(["pactl", "get-sink-mute", "@DEFAULT_SINK@"], capture_output=True, text=True, timeout=1.0, check=False)
                muted = "yes" in p_mute.stdout.lower()
                sink_desc = self._short_sink(sink_name)
                with self._meta_lock:
                    self._sink_name = sink_name
                    self._sink_desc = sink_desc
                    self._volume = vol
                    self._muted = muted
                with self._lock:
                    self._state["volume"] = vol
                    self._state["muted"] = muted
                    self._state["sink"] = sink_desc
            except (subprocess.SubprocessError, OSError):
                pass

    @staticmethod
    def _short_sink(desc: str) -> str:
        desc = re.sub(r"^alsa_output\.", "", desc)
        desc = desc.replace(".analog-stereo", "").replace(".hdmi-stereo", " HDMI")
        desc = desc.replace("_", " ").strip()
        return desc[:34] if desc else "Default Output"

    def _meta_loop(self) -> None:
        while not self._stop:
            self._refresh_meta_once()
            time.sleep(0.35)

    # -- Live audio monitor capture (parec) --

    def _capture_loop(self) -> None:
        if not self._has_parec:
            print("[audio] parec not found; live visualizer disabled", file=sys.stderr)
            return

        frame_bytes = FFT_SIZE * 2 * 2  # FFT_SIZE stereo frames * 2 bytes (s16le)
        while not self._stop:
            with self._meta_lock:
                sink_name = self._sink_name
            if not sink_name:
                time.sleep(0.5)
                continue

            monitor = f"{sink_name}.monitor"
            cmd = [
                "parec",
                "--raw",
                "--format=s16le",
                f"--rate={SAMPLE_RATE}",
                "--channels=2",
                f"--device={monitor}",
                "--latency-msec=25",
            ]
            try:
                proc = subprocess.Popen(
                    cmd,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.DEVNULL,
                    bufsize=frame_bytes * 2,
                )
                self._last_parec_proc = proc
                assert proc.stdout is not None
                active_sink = sink_name
                print(f"[audio] monitoring {monitor}")

                while not self._stop:
                    with self._meta_lock:
                        cur_sink = self._sink_name
                    if cur_sink and cur_sink != active_sink:
                        # Output device changed; restart parec on new monitor
                        break

                    raw = proc.stdout.read(frame_bytes)
                    if not raw or len(raw) < frame_bytes:
                        break

                    samples = array.array("h")
                    samples.frombytes(raw)
                    if sys.byteorder != "little":
                        samples.byteswap()

                    inv = 1.0 / 32768.0
                    sum_sq_l = 0.0
                    sum_sq_r = 0.0
                    peak_l = 0.0
                    peak_r = 0.0
                    mono = [0.0] * FFT_SIZE

                    for i in range(FFT_SIZE):
                        li = samples[i * 2] * inv
                        ri = samples[i * 2 + 1] * inv
                        sum_sq_l += li * li
                        sum_sq_r += ri * ri
                        al = abs(li)
                        ar = abs(ri)
                        if al > peak_l:
                            peak_l = al
                        if ar > peak_r:
                            peak_r = ar
                        mono[i] = 0.5 * (li + ri)

                    rms_l = math.sqrt(sum_sq_l / FFT_SIZE)
                    rms_r = math.sqrt(sum_sq_r / FFT_SIZE)
                    rms_raw = 0.5 * (rms_l + rms_r)
                    db = 20.0 * math.log10(max(rms_raw, 1e-6))

                    m_rms_l = amp_to_meter(rms_l)
                    m_rms_r = amp_to_meter(rms_r)
                    m_peak_l = amp_to_meter(peak_l)
                    m_peak_r = amp_to_meter(peak_r)

                    # Fast attack, smooth release
                    self._smooth_rms_l = max(m_rms_l, self._smooth_rms_l * 0.78 + m_rms_l * 0.22)
                    self._smooth_rms_r = max(m_rms_r, self._smooth_rms_r * 0.78 + m_rms_r * 0.22)
                    self._smooth_peak_l = max(m_peak_l, self._smooth_peak_l * 0.88)
                    self._smooth_peak_r = max(m_peak_r, self._smooth_peak_r * 0.88)

                    raw_bands = compute_fft_bands(mono)
                    for i, b in enumerate(raw_bands):
                        prev = self._smooth_bands[i]
                        if b >= prev:
                            self._smooth_bands[i] = prev * 0.22 + b * 0.78
                        else:
                            self._smooth_bands[i] = prev * 0.72 + b * 0.28

                    with self._meta_lock:
                        vol = self._volume
                        muted = self._muted
                        sink_desc = self._sink_desc
                        apps = list(self._apps)

                    with self._lock:
                        self._state = {
                            "volume": vol,
                            "muted": muted,
                            "sink": sink_desc,
                            "rms": round(0.5 * (self._smooth_rms_l + self._smooth_rms_r), 3),
                            "rms_l": round(self._smooth_rms_l, 3),
                            "rms_r": round(self._smooth_rms_r, 3),
                            "peak": round(max(self._smooth_peak_l, self._smooth_peak_r), 3),
                            "peak_l": round(self._smooth_peak_l, 3),
                            "peak_r": round(self._smooth_peak_r, 3),
                            "db": round(max(-60.0, min(0.0, db)), 1),
                            "bands": [round(x, 3) for x in self._smooth_bands],
                            "apps": apps,
                            "playing": rms_raw > 0.002 or len(apps) > 0,
                        }

                proc.terminate()
                try:
                    proc.wait(timeout=1.0)
                except subprocess.TimeoutExpired:
                    proc.kill()
            except Exception as exc:  # noqa: BLE001
                print(f"[audio] capture error: {exc}", file=sys.stderr)
            time.sleep(0.6)

    def _demo_loop(self) -> None:
        while not self._stop:
            self._demo_phase += 0.19
            ph = self._demo_phase
            beat = max(0.0, math.sin(ph * 1.9)) ** 3
            bands: list[float] = []
            for i in range(NUM_BANDS):
                freq_norm = i / (NUM_BANDS - 1)
                bass = beat * (1.0 - freq_norm) * 0.85
                mid = (0.35 + 0.35 * math.sin(ph * 0.9 + i * 0.55)) * math.exp(-((freq_norm - 0.42) ** 2) / 0.14)
                high = (0.25 + 0.3 * math.sin(ph * 2.3 + i * 0.9)) * (freq_norm ** 1.2)
                val = max(0.04, min(1.0, bass + mid + high + random.uniform(-0.04, 0.05)))
                bands.append(round(val, 3))
            rms = round(min(0.95, 0.28 + 0.52 * beat + random.uniform(-0.04, 0.04)), 3)
            with self._lock:
                muted = bool(self._state["muted"])
                self._state = {
                    "volume": self._demo_vol,
                    "muted": muted,
                    "sink": "Arctis Nova Pro",
                    "rms": 0.0 if muted else rms,
                    "rms_l": 0.0 if muted else round(min(1.0, rms * 1.03), 3),
                    "rms_r": 0.0 if muted else round(max(0.0, rms * 0.96), 3),
                    "peak": 0.0 if muted else round(min(1.0, rms + 0.12), 3),
                    "peak_l": 0.0 if muted else round(min(1.0, rms + 0.14), 3),
                    "peak_r": 0.0 if muted else round(min(1.0, rms + 0.10), 3),
                    "db": -60.0 if muted else round(-36.0 + rms * 32.0, 1),
                    "bands": [0.0] * NUM_BANDS if muted else bands,
                    "apps": ["Spotify", "Discord"],
                    "playing": not muted,
                }
            time.sleep(0.04)


# ---------------------------------------------------------------------------
# Networking: UDP Auto-Discovery + TCP JSON-Lines Stream
# ---------------------------------------------------------------------------

class VoltHudServer:
    def __init__(
        self,
        bind: str,
        port: int,
        discover_port: int,
        fps: int,
        collector: SystemCollector,
        audio: AudioMonitor,
    ) -> None:
        self.bind = bind
        self.port = port
        self.discover_port = discover_port
        self.fps = max(5, min(60, fps))
        self.collector = collector
        self.audio = audio
        self._stop = False
        self._clients: set[socket.socket] = set()
        self._clients_lock = threading.Lock()
        self._server_sock: socket.socket | None = None

    def start(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            sock.bind((self.bind, self.port))
        except OSError as exc:
            sock.close()
            if exc.errno == 98:
                print(
                    f"[volthud] Port {self.port} is already in use.\n"
                    f"  Check what's using it:  ss -tlnp | grep {self.port}\n"
                    f"  Stop an old server:     pkill -f server/stats_server.py\n"
                    f"  Or pick another port:   ./run_server.sh --port 8770",
                    file=sys.stderr,
                )
                sys.exit(1)
            raise
        sock.listen(8)
        sock.settimeout(1.0)
        self._server_sock = sock

        self.collector.start()
        self.audio.start()

        threading.Thread(target=self._udp_discovery_loop, name="udp-discover", daemon=True).start()
        threading.Thread(target=self._udp_broadcast_loop, name="udp-beacon", daemon=True).start()
        threading.Thread(target=self._broadcast_loop, name="tcp-stream", daemon=True).start()

        lan_ip = get_lan_ip()
        print("=" * 56)
        print("  VoltHUD PC Telemetry & Audio Server")
        print(f"  Listening : {self.bind}:{self.port}  (LAN IP: {lan_ip})")
        print(f"  Discovery : UDP port {self.discover_port}")
        print(f"  Stream FPS: {self.fps} Hz  |  Mode: {'DEMO' if self.collector.demo else 'LIVE'}")
        print("  Open VoltHUD on your Android tablet to auto-connect!")
        print("=" * 56)

        try:
            while not self._stop:
                try:
                    conn, addr = sock.accept()
                except socket.timeout:
                    continue
                except OSError:
                    break
                conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                conn.settimeout(1.0)
                print(f"[net] tablet connected: {addr[0]}:{addr[1]}")
                with self._clients_lock:
                    self._clients.add(conn)
                threading.Thread(target=self._client_reader, args=(conn, addr), daemon=True).start()
        finally:
            self.stop()

    def stop(self) -> None:
        self._stop = True
        self.collector.stop()
        self.audio.stop()
        if self._server_sock:
            try:
                self._server_sock.close()
            except OSError:
                pass
        with self._clients_lock:
            for c in list(self._clients):
                try:
                    c.close()
                except OSError:
                    pass
            self._clients.clear()

    def _beacon_payload(self) -> bytes:
        return json.dumps({
            "type": "volthud",
            "name": self.collector.hostname,
            "ip": get_lan_ip(),
            "port": self.port,
        }, separators=(",", ":")).encode("utf-8")

    def _udp_discovery_loop(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            sock.bind(("0.0.0.0", self.discover_port))
        except OSError as exc:
            print(f"[discover] could not bind UDP {self.discover_port}: {exc}", file=sys.stderr)
            return
        sock.settimeout(1.0)
        while not self._stop:
            try:
                data, addr = sock.recvfrom(1024)
            except socket.timeout:
                continue
            except OSError:
                break
            if b"VOLTHUD_DISCOVER" in data:
                try:
                    sock.sendto(self._beacon_payload(), addr)
                except OSError:
                    pass
        sock.close()

    def _udp_broadcast_loop(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        while not self._stop:
            try:
                sock.sendto(self._beacon_payload(), ("255.255.255.255", self.discover_port))
            except OSError:
                pass
            time.sleep(2.0)
        sock.close()

    def _client_reader(self, conn: socket.socket, addr: tuple[str, int]) -> None:
        buf = b""
        try:
            while not self._stop:
                try:
                    chunk = conn.recv(2048)
                except socket.timeout:
                    continue
                if not chunk:
                    break
                buf += chunk
                while b"\n" in buf:
                    line, buf = buf.split(b"\n", 1)
                    if not line.strip():
                        continue
                    self._handle_command(conn, line)
        except OSError:
            pass
        finally:
            with self._clients_lock:
                self._clients.discard(conn)
            try:
                conn.close()
            except OSError:
                pass
            print(f"[net] tablet disconnected: {addr[0]}:{addr[1]}")

    def _handle_command(self, conn: socket.socket, raw: bytes) -> None:
        try:
            msg = json.loads(raw.decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            return
        cmd = msg.get("cmd")
        if cmd == "vol_set":
            self.audio.set_volume(int(msg.get("value", 0)))
        elif cmd == "vol_delta":
            self.audio.delta_volume(int(msg.get("value", 0)))
        elif cmd == "mute_toggle":
            self.audio.toggle_mute()
        elif cmd == "ping":
            pong = (json.dumps({"type": "pong", "t": msg.get("t", 0)}) + "\n").encode("utf-8")
            try:
                conn.sendall(pong)
            except OSError:
                pass

    def _broadcast_loop(self) -> None:
        interval = 1.0 / self.fps
        last_sys_push = 0.0
        while not self._stop:
            start = time.monotonic()
            with self._clients_lock:
                clients = list(self._clients)

            if clients:
                now = time.monotonic()
                include_sys = (now - last_sys_push) >= 0.75
                packet: dict[str, Any] = {
                    "type": "frame",
                    "ts": int(time.time() * 1000),
                    "audio": self.audio.get(),
                }
                if include_sys:
                    packet["sys"] = self.collector.get()
                    last_sys_push = now

                payload = (json.dumps(packet, separators=(",", ":")) + "\n").encode("utf-8")
                dead: list[socket.socket] = []
                for c in clients:
                    try:
                        c.sendall(payload)
                    except OSError:
                        dead.append(c)
                if dead:
                    with self._clients_lock:
                        for c in dead:
                            self._clients.discard(c)
                            try:
                                c.close()
                            except OSError:
                                pass

            elapsed = time.monotonic() - start
            time.sleep(max(0.005, interval - elapsed))


def main() -> None:
    parser = argparse.ArgumentParser(description="VoltHUD Arch Linux PC stats & audio server")
    parser.add_argument("--bind", default="0.0.0.0", help="Bind address (default: 0.0.0.0)")
    parser.add_argument("--port", type=int, default=8765, help="TCP stream port (default: 8765)")
    parser.add_argument("--discover-port", type=int, default=8766, help="UDP discovery port (default: 8766)")
    parser.add_argument("--fps", type=int, default=25, help="Audio visualizer stream FPS (default: 25)")
    parser.add_argument("--no-audio", action="store_true", help="Disable audio capture/volume polling")
    parser.add_argument("--demo", action="store_true", help="Send realistic simulated stats & audio")
    args = parser.parse_args()

    collector = SystemCollector(demo=args.demo)
    audio = AudioMonitor(enabled=not args.no_audio, demo=args.demo)
    server = VoltHudServer(
        bind=args.bind,
        port=args.port,
        discover_port=args.discover_port,
        fps=args.fps,
        collector=collector,
        audio=audio,
    )
    try:
        server.start()
    except KeyboardInterrupt:
        print("\n[volthud] shutting down...")
        server.stop()


if __name__ == "__main__":
    main()
