"""High-speed BitTorrent engine wrapping Rasterbar libtorrent."""

from __future__ import annotations

import json
import os
import threading
import time
from collections import deque
from pathlib import Path
from typing import Any

import httpx
import libtorrent as lt

from .config import (
    DEFAULT_BOOTSTRAP_NODES,
    PUBLIC_TRACKERS,
    AppSettings,
    get_default_data_dir,
    load_settings,
    save_settings,
)

STATE_LABELS = {
    lt.torrent_status.states.queued_for_checking: "queued",
    lt.torrent_status.states.checking_files: "checking",
    lt.torrent_status.states.downloading_metadata: "fetching_metadata",
    lt.torrent_status.states.downloading: "downloading",
    lt.torrent_status.states.finished: "finished",
    lt.torrent_status.states.seeding: "seeding",
    lt.torrent_status.states.allocating: "allocating",
    lt.torrent_status.states.checking_resume_data: "checking_resume",
}

ENC_POLICY_MAP = {
    "forced": 0,   # pe_forced
    "enabled": 1,  # pe_enabled
    "disabled": 2, # pe_disabled
}


def _info_hash_str(obj: Any) -> str:
    """Extract lowercase hex info-hash string across libtorrent 2.x objects."""
    if hasattr(obj, "info_hashes"):
        ih = obj.info_hashes
        try:
            best = ih.get_best()
            s = str(best)
            if s and set(s) != {"0"}:
                return s.lower()
        except Exception:
            pass
        try:
            if ih.has_v1():
                return str(ih.v1).lower()
            if ih.has_v2():
                return str(ih.v2).lower()
        except Exception:
            pass
    if hasattr(obj, "info_hash"):
        return str(obj.info_hash()).lower() if callable(obj.info_hash) else str(obj.info_hash).lower()
    return str(obj).lower()


def strip_v2_from_magnet(magnet_uri: str) -> str:
    """Return a v1-only magnet URI if the input is a hybrid magnet containing both btih and btmh."""
    uri = magnet_uri.strip()
    lower = uri.lower()
    if not lower.startswith("magnet:?") or "xt=urn:btih:" not in lower or "xt=urn:btmh:" not in lower:
        return uri
    query = uri[8:]
    kept = [part for part in query.split("&") if not part.lower().startswith("xt=urn:btmh:")]
    return "magnet:?" + "&".join(kept)


def build_libtorrent_settings(app_settings: AppSettings) -> dict[str, Any]:
    """Construct a libtorrent settings dictionary tailored for throughput."""
    pack: dict[str, Any] = dict(lt.default_settings())

    if app_settings.profile == "turbo":
        pack.update(lt.high_performance_seed())
        overrides = {
            "connections_limit": 1500,
            "connection_speed": 500,
            "max_out_request_queue": 1500,
            "max_allowed_in_request_queue": 2000,
            "max_peer_recv_buffer_size": 5 * 1024 * 1024,
            "max_queued_disk_bytes": 7 * 1024 * 1024,
            "send_buffer_watermark": 3 * 1024 * 1024,
            "send_buffer_low_watermark": 1024 * 1024,
            "send_buffer_watermark_factor": 150,
            "aio_threads": 12,
            "hashing_threads": 4,
            "checking_mem_usage": 1024,
            "active_downloads": 10,
            "active_seeds": 25,
            "active_limit": 2000,
            "active_tracker_limit": 2000,
            "active_dht_limit": 600,
            "mixed_mode_algorithm": 0,  # prefer TCP over uTP slowdown
            "announce_to_all_trackers": True,
            "announce_to_all_tiers": True,
            "request_timeout": 10,
            "peer_timeout": 20,
            "inactivity_timeout": 20,
            "close_redundant_connections": True,
            "no_atime_storage": True,
        }
    elif app_settings.profile == "balanced":
        overrides = {
            "connections_limit": 500,
            "connection_speed": 150,
            "max_out_request_queue": 600,
            "max_allowed_in_request_queue": 800,
            "aio_threads": 8,
            "hashing_threads": 2,
            "active_downloads": 5,
            "active_seeds": 10,
            "active_limit": 500,
            "mixed_mode_algorithm": 1,
            "announce_to_all_trackers": True,
            "announce_to_all_tiers": True,
        }
    else:  # eco
        overrides = {
            "connections_limit": 150,
            "connection_speed": 40,
            "max_out_request_queue": 250,
            "max_allowed_in_request_queue": 300,
            "aio_threads": 4,
            "hashing_threads": 1,
            "active_downloads": 2,
            "active_seeds": 3,
            "active_limit": 100,
            "mixed_mode_algorithm": 1,
            "announce_to_all_trackers": False,
            "announce_to_all_tiers": False,
        }

    for k, v in overrides.items():
        if k in pack:
            pack[k] = v

    enc_val = ENC_POLICY_MAP.get(app_settings.encryption, 1)
    user_overrides = {
        "download_rate_limit": app_settings.download_limit_kbps * 1024 if app_settings.download_limit_kbps > 0 else 0,
        "upload_rate_limit": app_settings.upload_limit_kbps * 1024 if app_settings.upload_limit_kbps > 0 else 0,
        "enable_dht": bool(app_settings.enable_dht),
        "enable_lsd": bool(app_settings.enable_lsd),
        "enable_upnp": bool(app_settings.enable_upnp),
        "enable_natpmp": bool(app_settings.enable_upnp),
        "dht_bootstrap_nodes": DEFAULT_BOOTSTRAP_NODES,
        "listen_interfaces": f"0.0.0.0:{app_settings.listen_port},[::]:{app_settings.listen_port}",
        "in_enc_policy": enc_val,
        "out_enc_policy": enc_val,
        "allowed_enc_level": 3,
        "user_agent": "TurboTorrent/1.0 (libtorrent)",
        "alert_mask": (
            lt.alert.category_t.status_notification
            | lt.alert.category_t.error_notification
            | lt.alert.category_t.storage_notification
            | lt.alert.category_t.stats_notification
        ),
    }

    for k, v in user_overrides.items():
        if k in pack:
            pack[k] = v

    return pack


def _bin_pieces(pieces: list[bool], bins: int = 120) -> list[float]:
    """Compress piece boolean array into fixed bins (0.0..1.0 completion per bin)."""
    total = len(pieces)
    if total == 0:
        return []
    if total <= bins:
        return [1.0 if p else 0.0 for p in pieces]
    result: list[float] = []
    step = total / bins
    for i in range(bins):
        start = int(i * step)
        end = max(start + 1, int((i + 1) * step))
        chunk = pieces[start:end]
        result.append(round(sum(1 for x in chunk if x) / len(chunk), 3))
    return result


class TorrentEngine:
    """Thread-safe BitTorrent session manager with persistence and live telemetry."""

    def __init__(self, data_dir: Path | None = None, start_loop: bool = True) -> None:
        self.data_dir = Path(data_dir) if data_dir else get_default_data_dir()
        self.torrents_dir = self.data_dir / "torrents"
        self.resume_dir = self.data_dir / "resume"
        self.settings_path = self.data_dir / "settings.json"

        self.torrents_dir.mkdir(parents=True, exist_ok=True)
        self.resume_dir.mkdir(parents=True, exist_ok=True)

        self.settings = load_settings(self.settings_path)
        Path(self.settings.download_dir).mkdir(parents=True, exist_ok=True)

        self._lock = threading.RLock()
        self._stop_event = threading.Event()
        self._meta_store: dict[str, dict[str, Any]] = {}
        self._errors: dict[str, str] = {}
        self._dht_nodes: int = 0
        self._session_recv_bytes: int = 0
        self._session_sent_bytes: int = 0
        self._speed_history: deque[dict[str, Any]] = deque(maxlen=60)

        self._metric_indices = {
            m.name: m.value_index
            for m in lt.session_stats_metrics()
            if m.name in ("dht.dht_nodes", "net.recv_payload_bytes", "net.sent_payload_bytes")
        }

        lt_pack = build_libtorrent_settings(self.settings)
        self.session = lt.session(lt.session_params(lt_pack))

        self._restore_saved_torrents()

        self._worker: threading.Thread | None = None
        if start_loop:
            self._worker = threading.Thread(target=self._run_loop, name="turbotorrent-loop", daemon=True)
            self._worker.start()

    # ------------------------------------------------------------------
    # Persistence & restoration
    # ------------------------------------------------------------------
    def _meta_path(self, info_hash: str) -> Path:
        return self.torrents_dir / f"{info_hash}.json"

    def _torrent_file_path(self, info_hash: str) -> Path:
        return self.torrents_dir / f"{info_hash}.torrent"

    def _resume_file_path(self, info_hash: str) -> Path:
        return self.resume_dir / f"{info_hash}.fastresume"

    def _save_meta(self, info_hash: str) -> None:
        meta = self._meta_store.get(info_hash)
        if meta is not None:
            self._meta_path(info_hash).write_text(json.dumps(meta, indent=2), encoding="utf-8")

    def _restore_saved_torrents(self) -> None:
        for meta_file in sorted(self.torrents_dir.glob("*.json")):
            try:
                meta = json.loads(meta_file.read_text(encoding="utf-8"))
                info_hash = meta.get("info_hash") or meta_file.stem
                save_path = meta.get("save_path") or self.settings.download_dir
                Path(save_path).mkdir(parents=True, exist_ok=True)

                params: lt.add_torrent_params | None = None
                resume_file = self._resume_file_path(info_hash)
                torrent_file = self._torrent_file_path(info_hash)

                if resume_file.exists():
                    try:
                        params = lt.read_resume_data(resume_file.read_bytes())
                    except Exception:
                        params = None

                if params is None:
                    if torrent_file.exists():
                        params = lt.add_torrent_params()
                        params.ti = lt.torrent_info(str(torrent_file))
                    elif meta.get("magnet_uri"):
                        params = lt.parse_magnet_uri(meta["magnet_uri"])

                if params is None:
                    continue

                if torrent_file.exists() and params.ti is None:
                    try:
                        params.ti = lt.torrent_info(str(torrent_file))
                    except Exception:
                        pass

                params.save_path = save_path
                if meta.get("paused"):
                    params.flags &= ~lt.torrent_flags.auto_managed
                    params.flags |= lt.torrent_flags.paused
                else:
                    params.flags |= lt.torrent_flags.auto_managed
                    params.flags &= ~lt.torrent_flags.paused

                if meta.get("sequential"):
                    params.flags |= lt.torrent_flags.sequential_download

                self._meta_store[info_hash] = meta
                self.session.async_add_torrent(params)
            except Exception:
                continue

    # ------------------------------------------------------------------
    # Background alert & telemetry loop
    # ------------------------------------------------------------------
    def _run_loop(self) -> None:
        last_stats = 0.0
        last_resume_save = time.monotonic()
        while not self._stop_event.is_set():
            try:
                self.session.wait_for_alert(500)
                self._drain_alerts()

                now = time.monotonic()
                if now - last_stats >= 1.0:
                    self.session.post_session_stats()
                    self._record_speed_point()
                    last_stats = now

                if now - last_resume_save >= 30.0:
                    self._trigger_save_resume_all()
                    last_resume_save = now
            except Exception:
                time.sleep(0.2)

    def _record_speed_point(self) -> None:
        with self._lock:
            dl = 0
            ul = 0
            for h in self.session.get_torrents():
                if not h.is_valid():
                    continue
                st = h.status()
                dl += int(st.download_payload_rate)
                ul += int(st.upload_payload_rate)
            self._speed_history.append(
                {
                    "ts": int(time.time()),
                    "down": dl,
                    "up": ul,
                }
            )

    def _drain_alerts(self) -> None:
        alerts = self.session.pop_alerts()
        for alert in alerts:
            if isinstance(alert, lt.session_stats_alert):
                vals = alert.values
                if "dht.dht_nodes" in self._metric_indices:
                    self._dht_nodes = int(vals[self._metric_indices["dht.dht_nodes"]])
                if "net.recv_payload_bytes" in self._metric_indices:
                    self._session_recv_bytes = int(vals[self._metric_indices["net.recv_payload_bytes"]])
                if "net.sent_payload_bytes" in self._metric_indices:
                    self._session_sent_bytes = int(vals[self._metric_indices["net.sent_payload_bytes"]])

            elif isinstance(alert, lt.save_resume_data_alert):
                h = alert.handle
                if h.is_valid():
                    ih = _info_hash_str(h)
                    try:
                        buf = lt.write_resume_data_buf(alert.params)
                        self._resume_file_path(ih).write_bytes(bytes(buf))
                    except Exception:
                        pass

            elif isinstance(alert, lt.metadata_received_alert):
                h = alert.handle
                if h.is_valid():
                    ih = _info_hash_str(h)
                    self._on_metadata_received(h, ih)

            elif isinstance(alert, lt.torrent_finished_alert):
                h = alert.handle
                if h.is_valid():
                    ih = _info_hash_str(h)
                    try:
                        h.save_resume_data()
                    except Exception:
                        pass
                    if not self.settings.seed_after_complete:
                        self.pause_torrent(ih)

            elif isinstance(alert, lt.torrent_error_alert):
                h = alert.handle
                if h.is_valid():
                    ih = _info_hash_str(h)
                    msg = alert.error.message()
                    if self._maybe_trigger_v1_fallback(ih, msg):
                        continue
                    self._errors[ih] = msg

    def _maybe_trigger_v1_fallback(self, info_hash: str, error_msg: str) -> bool:
        """Automatically fall back to v1-only when a hybrid magnet has mismatched v1/v2 metadata."""
        low = (error_msg or "").lower()
        if not any(tok in low for tok in ("v1 and v2", "same data", "mismatching")):
            return False
        with self._lock:
            meta = self._meta_store.get(info_hash)
            if not meta or meta.get("v1_fallback_attempted"):
                return False
            magnet_uri = meta.get("magnet_uri", "")
            v1_uri = strip_v2_from_magnet(magnet_uri)
            if not v1_uri or v1_uri == magnet_uri:
                return False
            meta["v1_fallback_attempted"] = True
            self._save_meta(info_hash)
            save_path = meta.get("save_path")
            sequential = bool(meta.get("sequential", False))
            paused = bool(meta.get("paused", False))

        def _do_fallback() -> None:
            try:
                with self._lock:
                    if self._find_handle(info_hash) is not None:
                        self.remove_torrent(info_hash, delete_files=False)
                    new_ih = self.add_magnet(v1_uri, save_path=save_path, sequential=sequential, paused=paused)
                    if new_ih in self._meta_store:
                        self._meta_store[new_ih]["v1_fallback_attempted"] = True
                        self._save_meta(new_ih)
            except Exception as exc:
                self._errors[info_hash] = f"{error_msg} (v1 fallback failed: {exc})"

        threading.Thread(target=_do_fallback, name="turbotorrent-v1-fallback", daemon=True).start()
        return True

    def _on_metadata_received(self, handle: lt.torrent_handle, info_hash: str) -> None:
        try:
            ti = handle.torrent_file()
            if ti is None:
                return
            ct = lt.create_torrent(ti)
            torrent_bytes = lt.bencode(ct.generate())
            self._torrent_file_path(info_hash).write_bytes(torrent_bytes)
            with self._lock:
                meta = self._meta_store.setdefault(info_hash, {"info_hash": info_hash})
                meta["name"] = ti.name()
                self._save_meta(info_hash)
            if self.settings.auto_boost_trackers and not ti.priv():
                self._append_public_trackers(handle)
            handle.save_resume_data()
        except Exception:
            pass

    def _trigger_save_resume_all(self) -> None:
        for h in self.session.get_torrents():
            if h.is_valid():
                try:
                    st = h.status()
                    if st.has_metadata:
                        h.save_resume_data()
                except Exception:
                    pass

    def _find_handle(self, info_hash: str) -> lt.torrent_handle | None:
        target = info_hash.lower().strip()
        for h in self.session.get_torrents():
            if h.is_valid() and _info_hash_str(h) == target:
                return h
        return None

    def _append_public_trackers(self, handle: lt.torrent_handle) -> int:
        existing = {t["url"] for t in handle.trackers()}
        added = 0
        tier = len(existing)
        for url in PUBLIC_TRACKERS:
            if url not in existing:
                handle.add_tracker({"url": url, "tier": tier})
                existing.add(url)
                added += 1
        if added > 0:
            try:
                handle.force_reannounce()
                handle.force_dht_announce()
            except Exception:
                pass
        return added

    # ------------------------------------------------------------------
    # Public torrent operations
    # ------------------------------------------------------------------
    def add_magnet(
        self,
        magnet_uri: str,
        save_path: str | None = None,
        sequential: bool = False,
        paused: bool = False,
    ) -> str:
        magnet_uri = magnet_uri.strip()
        if not magnet_uri.lower().startswith("magnet:?"):
            raise ValueError("Invalid magnet URI: must start with 'magnet:?'")

        params = lt.parse_magnet_uri(magnet_uri)
        target_dir = Path(save_path or self.settings.download_dir)
        target_dir.mkdir(parents=True, exist_ok=True)
        params.save_path = str(target_dir)

        if sequential:
            params.flags |= lt.torrent_flags.sequential_download
        if paused:
            params.flags &= ~lt.torrent_flags.auto_managed
            params.flags |= lt.torrent_flags.paused
        else:
            params.flags |= lt.torrent_flags.auto_managed
            params.flags &= ~lt.torrent_flags.paused

        ih = _info_hash_str(params)
        if not ih or set(ih) == {"0"}:
            raise ValueError("Magnet URI does not contain a valid info-hash")

        with self._lock:
            existing = self._find_handle(ih)
            if existing is not None:
                return ih

            if self.settings.auto_boost_trackers:
                trackers = list(params.trackers)
                for tr in PUBLIC_TRACKERS:
                    if tr not in trackers:
                        trackers.append(tr)
                params.trackers = trackers

            self._meta_store[ih] = {
                "info_hash": ih,
                "name": params.name or ih,
                "magnet_uri": magnet_uri,
                "save_path": str(target_dir),
                "sequential": bool(sequential),
                "paused": bool(paused),
                "added_at": int(time.time()),
            }
            self._save_meta(ih)
            handle = self.session.add_torrent(params)
            return _info_hash_str(handle)

    def add_torrent_bytes(
        self,
        data: bytes,
        save_path: str | None = None,
        sequential: bool = False,
        paused: bool = False,
    ) -> str:
        if not data:
            raise ValueError("Empty .torrent file")

        ti = lt.torrent_info(data)
        target_dir = Path(save_path or self.settings.download_dir)
        target_dir.mkdir(parents=True, exist_ok=True)

        params = lt.add_torrent_params()
        params.ti = ti
        params.save_path = str(target_dir)
        if sequential:
            params.flags |= lt.torrent_flags.sequential_download
        if paused:
            params.flags &= ~lt.torrent_flags.auto_managed
            params.flags |= lt.torrent_flags.paused
        else:
            params.flags |= lt.torrent_flags.auto_managed
            params.flags &= ~lt.torrent_flags.paused

        ih = _info_hash_str(ti)
        with self._lock:
            existing = self._find_handle(ih)
            if existing is not None:
                return ih

            self._torrent_file_path(ih).write_bytes(data)
            self._meta_store[ih] = {
                "info_hash": ih,
                "name": ti.name(),
                "magnet_uri": lt.make_magnet_uri(ti),
                "save_path": str(target_dir),
                "sequential": bool(sequential),
                "paused": bool(paused),
                "added_at": int(time.time()),
            }
            self._save_meta(ih)
            handle = self.session.add_torrent(params)
            if self.settings.auto_boost_trackers and not ti.priv():
                self._append_public_trackers(handle)
            return ih

    def add_torrent_url(
        self,
        url: str,
        save_path: str | None = None,
        sequential: bool = False,
        paused: bool = False,
    ) -> str:
        url = url.strip()
        if url.lower().startswith("magnet:?"):
            return self.add_magnet(url, save_path=save_path, sequential=sequential, paused=paused)
        if not (url.lower().startswith("http://") or url.lower().startswith("https://")):
            raise ValueError("URL must be a magnet:? link or http(s):// .torrent URL")
        resp = httpx.get(url, follow_redirects=True, timeout=20.0)
        resp.raise_for_status()
        return self.add_torrent_bytes(resp.content, save_path=save_path, sequential=sequential, paused=paused)

    def pause_torrent(self, info_hash: str) -> None:
        with self._lock:
            h = self._find_handle(info_hash)
            if h is None:
                raise KeyError(f"Torrent not found: {info_hash}")
            h.unset_flags(lt.torrent_flags.auto_managed)
            h.pause()
            ih = _info_hash_str(h)
            if ih in self._meta_store:
                self._meta_store[ih]["paused"] = True
                self._save_meta(ih)

    def resume_torrent(self, info_hash: str) -> None:
        with self._lock:
            h = self._find_handle(info_hash)
            if h is None:
                raise KeyError(f"Torrent not found: {info_hash}")
            h.set_flags(lt.torrent_flags.auto_managed)
            h.resume()
            ih = _info_hash_str(h)
            self._errors.pop(ih, None)
            if ih in self._meta_store:
                self._meta_store[ih]["paused"] = False
                self._save_meta(ih)

    def recheck_torrent(self, info_hash: str) -> None:
        with self._lock:
            h = self._find_handle(info_hash)
            if h is None:
                raise KeyError(f"Torrent not found: {info_hash}")
            h.force_recheck()

    def set_sequential(self, info_hash: str, enabled: bool) -> None:
        with self._lock:
            h = self._find_handle(info_hash)
            if h is None:
                raise KeyError(f"Torrent not found: {info_hash}")
            if enabled:
                h.set_flags(lt.torrent_flags.sequential_download)
            else:
                h.unset_flags(lt.torrent_flags.sequential_download)
            ih = _info_hash_str(h)
            if ih in self._meta_store:
                self._meta_store[ih]["sequential"] = bool(enabled)
                self._save_meta(ih)

    def set_file_priorities(self, info_hash: str, priorities: dict[int, int]) -> None:
        with self._lock:
            h = self._find_handle(info_hash)
            if h is None:
                raise KeyError(f"Torrent not found: {info_hash}")
            ti = h.torrent_file()
            if ti is None:
                raise ValueError("Metadata not downloaded yet")
            num_files = ti.num_files()
            for idx, prio in priorities.items():
                if 0 <= int(idx) < num_files:
                    clamped = max(0, min(7, int(prio)))
                    h.file_priority(int(idx), clamped)

    def boost_trackers(self, info_hash: str) -> dict[str, Any]:
        with self._lock:
            h = self._find_handle(info_hash)
            if h is None:
                raise KeyError(f"Torrent not found: {info_hash}")
            ti = h.torrent_file()
            if ti is not None and ti.priv():
                return {"added": 0, "skipped": True, "reason": "Private torrent: external trackers disabled"}
            added = self._append_public_trackers(h)
            return {"added": added, "skipped": False}

    def get_open_target_path(self, info_hash: str) -> tuple[Path, Path]:
        """Return (best_target_path, save_folder) for Explorer selection."""
        with self._lock:
            h = self._find_handle(info_hash)
            if h is None:
                raise KeyError(f"Torrent not found: {info_hash}")
            ih = _info_hash_str(h)
            st = h.status()
            save_path_str = st.save_path or self._meta_store.get(ih, {}).get("save_path", "") or self.settings.download_dir
            base = Path(save_path_str)
            ti = h.torrent_file()
            if ti is not None:
                fs = ti.layout() if hasattr(ti, "layout") else ti.files()
                real_paths: list[Path] = []
                for idx in range(fs.num_files()):
                    if fs.file_flags(idx) & lt.file_storage.flag_pad_file:
                        continue
                    real_paths.append(base / fs.file_path(idx))
                if len(real_paths) == 1 and real_paths[0].exists():
                    return real_paths[0], base
                if ti.name():
                    named = base / ti.name()
                    if named.exists():
                        return named, base
                if real_paths and real_paths[0].exists():
                    return real_paths[0], base
            return base, base

    def remove_torrent(self, info_hash: str, delete_files: bool = False) -> None:
        with self._lock:
            h = self._find_handle(info_hash)
            if h is None:
                raise KeyError(f"Torrent not found: {info_hash}")
            ih = _info_hash_str(h)

            files_to_delete: list[Path] = []
            torrent_subdir: Path | None = None
            save_path_str = ""
            if delete_files:
                try:
                    h.unset_flags(lt.torrent_flags.auto_managed)
                    h.pause()
                except Exception:
                    pass
                try:
                    st = h.status()
                    save_path_str = st.save_path or self._meta_store.get(ih, {}).get("save_path", "")
                    ti = h.torrent_file()
                    if ti is not None and save_path_str:
                        base = Path(save_path_str)
                        fs = ti.layout() if hasattr(ti, "layout") else ti.files()
                        for idx in range(fs.num_files()):
                            files_to_delete.append(base / fs.file_path(idx))
                        if fs.num_files() > 1 and ti.name():
                            torrent_subdir = base / ti.name()
                        files_to_delete.append(base / f".{ih}.parts")
                    elif save_path_str:
                        base = Path(save_path_str)
                        files_to_delete.append(base / f".{ih}.parts")
                except Exception:
                    pass

            flags = lt.options_t.delete_files if delete_files else 0
            self.session.remove_torrent(h, flags)
            self._meta_store.pop(ih, None)
            self._errors.pop(ih, None)
            for p in (self._meta_path(ih), self._torrent_file_path(ih), self._resume_file_path(ih)):
                if p.exists():
                    try:
                        p.unlink()
                    except Exception:
                        pass
            if delete_files and (files_to_delete or torrent_subdir is not None):
                base_dir = Path(save_path_str) if save_path_str else None
                for _ in range(8):
                    remaining = [fp for fp in files_to_delete if fp.exists() and fp.is_file()]
                    if not remaining:
                        break
                    for fp in remaining:
                        try:
                            fp.unlink()
                        except Exception:
                            pass
                    time.sleep(0.15)
                if torrent_subdir is not None and torrent_subdir.exists() and torrent_subdir.is_dir():
                    for root, dirs, _files in os.walk(torrent_subdir, topdown=False):
                        for d in dirs:
                            dp = Path(root) / d
                            try:
                                if not any(dp.iterdir()):
                                    dp.rmdir()
                            except Exception:
                                pass
                    try:
                        if base_dir is None or torrent_subdir.resolve() != base_dir.resolve():
                            if not any(torrent_subdir.iterdir()):
                                torrent_subdir.rmdir()
                    except Exception:
                        pass

    # ------------------------------------------------------------------
    # Settings
    # ------------------------------------------------------------------
    def update_settings(self, updates: dict[str, Any]) -> AppSettings:
        with self._lock:
            merged = self.settings.to_dict()
            merged.update(updates)
            new_settings = AppSettings.from_dict(merged)
            Path(new_settings.download_dir).mkdir(parents=True, exist_ok=True)
            self.settings = new_settings
            save_settings(self.settings, self.settings_path)
            self.session.apply_settings(build_libtorrent_settings(self.settings))
            return self.settings

    # ------------------------------------------------------------------
    # Telemetry & inspection
    # ------------------------------------------------------------------
    def _serialize_status(self, h: lt.torrent_handle) -> dict[str, Any]:
        st = h.status()
        ih = _info_hash_str(h)
        meta = self._meta_store.get(ih, {})
        is_paused = bool(st.flags & lt.torrent_flags.paused) and not bool(st.flags & lt.torrent_flags.auto_managed)
        state_name = "paused" if is_paused else STATE_LABELS.get(st.state, str(st.state))
        down_rate = int(st.download_payload_rate)
        up_rate = int(st.upload_payload_rate)
        remaining = max(0, int(st.total_wanted) - int(st.total_wanted_done))
        eta = int(remaining / down_rate) if down_rate > 0 and remaining > 0 else None
        total_up = int(st.all_time_upload)
        total_down = max(1, int(st.all_time_download))
        ratio = round(total_up / total_down, 2) if st.all_time_download > 0 else 0.0

        ti = h.torrent_file()
        is_private = bool(ti.priv()) if ti is not None else False
        piece_count = ti.num_pieces() if ti is not None else 0

        err = self._errors.get(ih) or (st.errc.message() if st.errc and st.errc.value() != 0 else "")

        return {
            "info_hash": ih,
            "name": st.name or meta.get("name") or ih,
            "state": state_name,
            "paused": is_paused,
            "progress": round(float(st.progress) * 100.0, 2),
            "download_rate": down_rate,
            "upload_rate": up_rate,
            "total_wanted": int(st.total_wanted),
            "total_wanted_done": int(st.total_wanted_done),
            "all_time_upload": total_up,
            "all_time_download": int(st.all_time_download),
            "ratio": ratio,
            "num_peers": int(st.num_peers),
            "num_seeds": int(st.num_seeds),
            "list_peers": int(st.list_peers),
            "list_seeds": int(st.list_seeds),
            "eta_seconds": eta,
            "sequential": bool(st.flags & lt.torrent_flags.sequential_download),
            "has_metadata": bool(st.has_metadata),
            "is_private": is_private,
            "piece_count": piece_count,
            "save_path": st.save_path,
            "added_at": meta.get("added_at", int(st.added_time)),
            "error": err,
        }

    def get_snapshot(self) -> dict[str, Any]:
        with self._lock:
            torrents = []
            total_down = 0
            total_up = 0
            active_count = 0
            for h in self.session.get_torrents():
                if not h.is_valid():
                    continue
                item = self._serialize_status(h)
                torrents.append(item)
                total_down += item["download_rate"]
                total_up += item["upload_rate"]
                if not item["paused"] and item["state"] in ("downloading", "seeding", "fetching_metadata", "checking"):
                    active_count += 1

            torrents.sort(key=lambda x: x["added_at"], reverse=True)
            return {
                "global": {
                    "download_rate": total_down,
                    "upload_rate": total_up,
                    "dht_nodes": self._dht_nodes,
                    "listen_port": self.session.listen_port(),
                    "active_torrents": active_count,
                    "total_torrents": len(torrents),
                    "session_recv_bytes": self._session_recv_bytes,
                    "session_sent_bytes": self._session_sent_bytes,
                    "profile": self.settings.profile,
                    "speed_history": list(self._speed_history),
                },
                "torrents": torrents,
                "settings": self.settings.to_dict(),
            }

    def get_torrent_details(self, info_hash: str) -> dict[str, Any]:
        with self._lock:
            h = self._find_handle(info_hash)
            if h is None:
                raise KeyError(f"Torrent not found: {info_hash}")
            summary = self._serialize_status(h)
            st = h.status()
            ti = h.torrent_file()

            files: list[dict[str, Any]] = []
            if ti is not None:
                fs = ti.layout() if hasattr(ti, "layout") else ti.files()
                file_progress = h.file_progress()
                file_prios = h.get_file_priorities()
                for idx in range(fs.num_files()):
                    if fs.file_flags(idx) & lt.file_storage.flag_pad_file:
                        continue
                    size = int(fs.file_size(idx))
                    done = int(file_progress[idx]) if idx < len(file_progress) else 0
                    prio = int(file_prios[idx]) if idx < len(file_prios) else 1
                    files.append(
                        {
                            "index": idx,
                            "path": fs.file_path(idx),
                            "size": size,
                            "done": done,
                            "progress": round((done / size) * 100.0, 2) if size > 0 else 100.0,
                            "priority": prio,
                        }
                    )

            peers: list[dict[str, Any]] = []
            for p in h.get_peer_info():
                ip, port = p.ip
                conn_type = "uTP" if (p.flags & lt.peer_info.utp_socket) else "TCP"
                encrypted = bool(p.flags & lt.peer_info.rc4_encrypted or p.flags & lt.peer_info.plaintext_encrypted)
                peers.append(
                    {
                        "address": f"{ip}:{port}",
                        "client": p.client or "Unknown",
                        "down_rate": int(p.down_speed),
                        "up_rate": int(p.up_speed),
                        "progress": round(float(p.progress) * 100.0, 1),
                        "connection": conn_type,
                        "encrypted": encrypted,
                        "seed": bool(p.flags & lt.peer_info.seed),
                    }
                )
            peers.sort(key=lambda x: x["down_rate"] + x["up_rate"], reverse=True)

            trackers: list[dict[str, Any]] = []
            for tr in h.trackers():
                eps = tr.get("endpoints", [])
                msg = ""
                status = "idle"
                for ep in eps:
                    for info in ep.get("info_hashes", []):
                        if info.get("message"):
                            msg = info["message"]
                        if info.get("fails", 0) > 0:
                            status = "error"
                        elif info.get("last_sent", 0) > 0:
                            status = "working"
                trackers.append(
                    {
                        "url": tr.get("url", ""),
                        "tier": tr.get("tier", 0),
                        "status": status,
                        "message": msg,
                    }
                )

            piece_bins = _bin_pieces(list(st.pieces), bins=120) if st.has_metadata else []

            return {
                "summary": summary,
                "files": files,
                "peers": peers[:100],
                "trackers": trackers,
                "piece_bins": piece_bins,
                "piece_length": ti.piece_length() if ti is not None else 0,
            }

    # ------------------------------------------------------------------
    # Lifecycle
    # ------------------------------------------------------------------
    def shutdown(self) -> None:
        self._stop_event.set()
        if self._worker and self._worker.is_alive():
            self._worker.join(timeout=2.0)

        with self._lock:
            pending = 0
            for h in self.session.get_torrents():
                if h.is_valid():
                    try:
                        if h.status().has_metadata:
                            h.save_resume_data()
                            pending += 1
                    except Exception:
                        pass
            deadline = time.monotonic() + 2.0
            while pending > 0 and time.monotonic() < deadline:
                self.session.wait_for_alert(200)
                for alert in self.session.pop_alerts():
                    if isinstance(alert, lt.save_resume_data_alert):
                        pending -= 1
                        if alert.handle.is_valid():
                            ih = _info_hash_str(alert.handle)
                            try:
                                buf = lt.write_resume_data_buf(alert.params)
                                self._resume_file_path(ih).write_bytes(bytes(buf))
                            except Exception:
                                pass
                    elif isinstance(alert, lt.save_resume_data_failed_alert):
                        pending -= 1
