"""Configuration, speed profiles, and public tracker presets for TurboTorrent."""

from __future__ import annotations

import json
import os
import sys
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Literal

SpeedProfile = Literal["turbo", "balanced", "eco"]
EncryptionMode = Literal["enabled", "forced", "disabled"]

DEFAULT_BOOTSTRAP_NODES = (
    "router.bittorrent.com:6881,"
    "router.utorrent.com:6881,"
    "dht.transmissionbt.com:6881,"
    "dht.libtorrent.org:25401"
)

# Curated open public trackers (used only when user enables auto-boost or clicks Boost Trackers,
# and strictly skipped for private torrents).
PUBLIC_TRACKERS: list[str] = [
    "udp://tracker.opentrackr.org:1337/announce",
    "udp://open.stealth.si:80/announce",
    "udp://tracker.torrent.eu.org:451/announce",
    "udp://exodus.desync.com:6969/announce",
    "udp://tracker.moeking.me:6969/announce",
    "udp://explodie.org:6969/announce",
    "udp://tracker1.bt.moack.co.kr:80/announce",
    "udp://open.demonii.com:1337/announce",
    "https://tracker.tamersunion.org:443/announce",
    "https://tracker.gbitt.info:443/announce",
    "http://tracker.opentrackr.org:1337/announce",
    "udp://tracker.bittor.pw:1337/announce",
]


@dataclass
class AppSettings:
    """Persistent user and engine settings."""

    download_dir: str = str(Path.home() / "Downloads")
    profile: SpeedProfile = "turbo"
    download_limit_kbps: int = 0  # 0 = unlimited
    upload_limit_kbps: int = 0  # 0 = unlimited
    listen_port: int = 6881
    encryption: EncryptionMode = "enabled"
    enable_dht: bool = True
    enable_lsd: bool = True
    enable_upnp: bool = True
    auto_boost_trackers: bool = True
    seed_after_complete: bool = True

    def to_dict(self) -> dict:
        return asdict(self)

    @classmethod
    def from_dict(cls, data: dict) -> "AppSettings":
        defaults = asdict(cls())
        merged = {k: data.get(k, v) for k, v in defaults.items()}
        if merged["profile"] not in ("turbo", "balanced", "eco"):
            merged["profile"] = "turbo"
        if merged["encryption"] not in ("enabled", "forced", "disabled"):
            merged["encryption"] = "enabled"
        merged["download_limit_kbps"] = max(0, int(merged["download_limit_kbps"] or 0))
        merged["upload_limit_kbps"] = max(0, int(merged["upload_limit_kbps"] or 0))
        merged["listen_port"] = max(1024, min(65535, int(merged["listen_port"] or 6881)))
        return cls(**merged)


def get_default_data_dir() -> Path:
    """Return persistent data directory (safe for both source and PyInstaller .exe)."""
    if getattr(sys, "frozen", False):
        base = Path(os.environ.get("LOCALAPPDATA", str(Path.home())))
        return base / "TurboTorrent" / "data"
    return Path(__file__).resolve().parent.parent / "data"


def load_settings(settings_path: Path) -> AppSettings:
    """Load settings from JSON file or return defaults."""
    if settings_path.exists():
        try:
            raw = json.loads(settings_path.read_text(encoding="utf-8"))
            if isinstance(raw, dict):
                return AppSettings.from_dict(raw)
        except Exception:
            pass
    return AppSettings()


def save_settings(settings: AppSettings, settings_path: Path) -> None:
    """Persist settings to disk."""
    settings_path.parent.mkdir(parents=True, exist_ok=True)
    settings_path.write_text(
        json.dumps(settings.to_dict(), indent=2),
        encoding="utf-8",
    )

