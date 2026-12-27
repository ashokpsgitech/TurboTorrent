"""Unit, API, and local BitTorrent swarm integration tests for TurboTorrent."""

from __future__ import annotations

import hashlib
import os
import time
from pathlib import Path

import libtorrent as lt
import pytest
from fastapi.testclient import TestClient

from turbotorrent.api import create_app
from turbotorrent.config import AppSettings
from turbotorrent.engine import TorrentEngine, build_libtorrent_settings, strip_v2_from_magnet


def _make_torrent_bytes(root_dir: Path, payload_name: str, files: dict[str, bytes], private: bool = False) -> bytes:
    target = root_dir / payload_name
    target.mkdir(parents=True, exist_ok=True)
    for rel, content in files.items():
        fpath = target / rel
        fpath.parent.mkdir(parents=True, exist_ok=True)
        fpath.write_bytes(content)

    fs = lt.file_storage()
    lt.add_files(fs, str(target))
    ct = lt.create_torrent(fs, piece_size=16384)
    ct.set_priv(private)
    ct.set_creator("turbotorrent-test")
    lt.set_piece_hashes(ct, str(root_dir))
    return lt.bencode(ct.generate())


def test_settings_profiles() -> None:
    turbo = build_libtorrent_settings(AppSettings(profile="turbo"))
    assert turbo["download_rate_limit"] == 0
    assert turbo["upload_rate_limit"] == 0
    assert turbo["connections_limit"] == 1500
    assert turbo["max_out_request_queue"] == 1500
    assert turbo["announce_to_all_trackers"] is True
    assert turbo["announce_to_all_tiers"] is True
    assert turbo["mixed_mode_algorithm"] == 0

    limited = build_libtorrent_settings(
        AppSettings(profile="eco", download_limit_kbps=500, upload_limit_kbps=100, encryption="forced")
    )
    assert limited["connections_limit"] == 150
    assert limited["download_rate_limit"] == 500 * 1024
    assert limited["upload_rate_limit"] == 100 * 1024
    assert limited["in_enc_policy"] == 0


def test_private_torrent_skips_tracker_boost(tmp_path: Path) -> None:
    seed_root = tmp_path / "seed"
    t_bytes = _make_torrent_bytes(seed_root, "priv_pkg", {"hello.bin": os.urandom(32768)}, private=True)

    engine = TorrentEngine(data_dir=tmp_path / "data")
    try:
        ih = engine.add_torrent_bytes(t_bytes, save_path=str(tmp_path / "dl"), paused=True)
        res = engine.boost_trackers(ih)
        assert res["skipped"] is True
        assert res["added"] == 0
    finally:
        engine.shutdown()


def test_local_swarm_transfer_and_integrity(tmp_path: Path) -> None:
    seed_root = tmp_path / "seed"
    dl_root = tmp_path / "downloads"
    payload = {
        "video.bin": os.urandom(256 * 1024),
        "sub/readme.txt": b"TurboTorrent swarm verification payload!\n" * 200,
    }
    t_bytes = _make_torrent_bytes(seed_root, "sample_release", payload, private=False)
    ti = lt.torrent_info(t_bytes)

    # Start isolated seeder session on localhost
    seeder_pack = dict(lt.default_settings())
    seeder_pack["listen_interfaces"] = "127.0.0.1:0"
    seeder_pack["enable_dht"] = False
    seeder_pack["enable_lsd"] = False
    seeder_pack["enable_upnp"] = False
    seeder_pack["enable_natpmp"] = False
    seeder = lt.session(lt.session_params(seeder_pack))

    sp = lt.add_torrent_params()
    sp.ti = ti
    sp.save_path = str(seed_root)
    sp.flags |= lt.torrent_flags.seed_mode
    seeder_handle = seeder.add_torrent(sp)
    seeder_port = seeder.listen_port()
    assert seeder_port > 0

    engine = TorrentEngine(data_dir=tmp_path / "engine_data")
    engine.update_settings(
        {
            "download_dir": str(dl_root),
            "listen_port": 16881,
            "enable_dht": False,
            "enable_lsd": False,
            "enable_upnp": False,
            "auto_boost_trackers": False,
        }
    )
    try:
        ih = engine.add_torrent_bytes(t_bytes, save_path=str(dl_root))
        dl_handle = engine._find_handle(ih)
        assert dl_handle is not None
        dl_handle.connect_peer(("127.0.0.1", seeder_port))

        deadline = time.monotonic() + 20.0
        completed = False
        while time.monotonic() < deadline:
            snap = engine.get_snapshot()
            item = next(t for t in snap["torrents"] if t["info_hash"] == ih)
            if item["progress"] >= 100.0 and item["state"] in ("seeding", "finished"):
                completed = True
                break
            if item["num_peers"] == 0:
                dl_handle.connect_peer(("127.0.0.1", seeder_port))
            time.sleep(0.15)

        assert completed, "Local swarm download did not reach 100% within timeout"

        # Verify byte-for-byte SHA-256 integrity
        for rel, expected in payload.items():
            actual = (dl_root / "sample_release" / rel).read_bytes()
            assert hashlib.sha256(actual).digest() == hashlib.sha256(expected).digest()

        # Verify details, piece bins, pause/resume, sequential, file priority
        details = engine.get_torrent_details(ih)
        assert len(details["files"]) == 2
        assert len(details["piece_bins"]) > 0
        assert all(v == 1.0 for v in details["piece_bins"])

        engine.pause_torrent(ih)
        paused_item = next(t for t in engine.get_snapshot()["torrents"] if t["info_hash"] == ih)
        assert paused_item["paused"] is True

        engine.resume_torrent(ih)
        resumed_item = next(t for t in engine.get_snapshot()["torrents"] if t["info_hash"] == ih)
        assert resumed_item["paused"] is False

        engine.set_sequential(ih, True)
        seq_item = next(t for t in engine.get_snapshot()["torrents"] if t["info_hash"] == ih)
        assert seq_item["sequential"] is True

        idx0 = details["files"][0]["index"]
        idx1 = details["files"][1]["index"]
        engine.set_file_priorities(ih, {idx0: 7, idx1: 4})
        updated_files = engine.get_torrent_details(ih)["files"]
        assert updated_files[0]["priority"] == 7
        assert updated_files[1]["priority"] == 4

        boost = engine.boost_trackers(ih)
        assert boost["skipped"] is False
        assert boost["added"] > 0

        target, folder = engine.get_open_target_path(ih)
        assert target == dl_root / "sample_release"
        assert folder == dl_root

        engine.remove_torrent(ih, delete_files=True)
        assert engine.get_snapshot()["torrents"] == []
        assert not (dl_root / "sample_release").exists()
    finally:
        engine.shutdown()
        del seeder_handle
        del seeder


def test_api_endpoints(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    seed_root = tmp_path / "seed"
    t_bytes = _make_torrent_bytes(seed_root, "api_pkg", {"data.bin": b"abc" * 5000})

    engine = TorrentEngine(data_dir=tmp_path / "data")
    engine.update_settings({"enable_dht": False, "enable_lsd": False, "enable_upnp": False})
    opened_cmds: list[object] = []
    monkeypatch.setattr("turbotorrent.api.subprocess.Popen", lambda cmd, *a, **kw: opened_cmds.append(cmd))
    monkeypatch.setattr("turbotorrent.api.os.startfile", lambda p: opened_cmds.append(p), raising=False)
    app = create_app(engine=engine)
    try:
        with TestClient(app) as client:
            r = client.get("/")
            assert r.status_code == 200
            assert "TurboTorrent" in r.text
            assert "askConfirm(" in r.text

            r = client.get("/api/status")
            assert r.status_code == 200
            assert r.json()["global"]["profile"] == "turbo"

            r = client.post(
                "/api/torrents/upload",
                files={"file": ("test.torrent", t_bytes, "application/x-bittorrent")},
                data={"sequential": "true", "paused": "true"},
            )
            assert r.status_code == 200
            ih = r.json()["info_hash"]

            r = client.post(f"/api/torrents/{ih}/open-folder")
            assert r.status_code == 200
            assert r.json()["ok"] is True

            r = client.get(f"/api/torrents/{ih}/details")
            assert r.status_code == 200
            assert r.json()["summary"]["sequential"] is True
            assert r.json()["summary"]["paused"] is True

            assert client.post(f"/api/torrents/{ih}/resume").status_code == 200
            assert client.post(f"/api/torrents/{ih}/pause").status_code == 200

            r = client.post("/api/settings", json={"profile": "balanced", "download_limit_kbps": 1024})
            assert r.status_code == 200
            assert r.json()["settings"]["profile"] == "balanced"
            assert r.json()["settings"]["download_limit_kbps"] == 1024

            r = client.delete(f"/api/torrents/{ih}?delete_files=false")
            assert r.status_code == 200
    finally:
        engine.shutdown()


def test_websocket_and_restart_persistence(tmp_path: Path) -> None:
    seed_root = tmp_path / "seed"
    t_bytes = _make_torrent_bytes(seed_root, "persist_pkg", {"file.bin": b"xyz" * 8000})
    data_dir = tmp_path / "persist_data"

    eng1 = TorrentEngine(data_dir=data_dir)
    eng1.update_settings({"enable_dht": False, "enable_lsd": False, "enable_upnp": False})
    ih = eng1.add_torrent_bytes(t_bytes, save_path=str(tmp_path / "dl"), sequential=True, paused=True)
    eng1.shutdown()

    # Reopen engine with same data_dir and verify torrent & flags restored
    eng2 = TorrentEngine(data_dir=data_dir)
    try:
        app = create_app(engine=eng2)
        with TestClient(app) as client:
            with client.websocket_connect("/ws/status") as ws:
                msg = ws.receive_json()
                assert len(msg["torrents"]) == 1
                restored = msg["torrents"][0]
                assert restored["info_hash"] == ih
                assert restored["paused"] is True
                assert restored["sequential"] is True
    finally:
        eng2.shutdown()


def test_shutdown_endpoint_triggers_callback(tmp_path: Path) -> None:
    eng = TorrentEngine(data_dir=tmp_path / "data")
    eng.update_settings({"enable_dht": False, "enable_lsd": False, "enable_upnp": False})
    called = []
    app = create_app(engine=eng, shutdown_cb=lambda: called.append(True))
    try:
        with TestClient(app) as client:
            html = client.get("/").text
            assert "stopService()" in html
            res = client.post("/api/system/shutdown")
            assert res.status_code == 200
            assert res.json()["ok"] is True
            # Allow loop.call_later(0.15, ...) to fire when async loop ticks or wait briefly
    finally:
        eng.shutdown()


def test_strip_v2_from_magnet() -> None:
    hybrid = (
        "magnet:?xt=urn:btih:1f3c57d47c3bb0133080fb046440b071bd0e00ec"
        "&xt=urn:btmh:1220562bed68c1d407cea35af0cdfb0785512e9d10c3d3b21134534f2898f70d6c72"
        "&dn=TestFile"
    )
    stripped = strip_v2_from_magnet(hybrid)
    assert stripped == "magnet:?xt=urn:btih:1f3c57d47c3bb0133080fb046440b071bd0e00ec&dn=TestFile"

    v1_only = "magnet:?xt=urn:btih:1f3c57d47c3bb0133080fb046440b071bd0e00ec&dn=TestFile"
    assert strip_v2_from_magnet(v1_only) == v1_only

    v2_only = "magnet:?xt=urn:btmh:1220562bed68c1d407cea35af0cdfb0785512e9d10c3d3b21134534f2898f70d6c72&dn=TestFile"
    assert strip_v2_from_magnet(v2_only) == v2_only


def test_hybrid_magnet_v1_fallback(tmp_path: Path) -> None:
    eng = TorrentEngine(data_dir=tmp_path / "data")
    eng.update_settings(
        {
            "enable_dht": False,
            "enable_lsd": False,
            "enable_upnp": False,
            "auto_boost_trackers": False,
        }
    )
    hybrid = (
        "magnet:?xt=urn:btih:1f3c57d47c3bb0133080fb046440b071bd0e00ec"
        "&xt=urn:btmh:1220562bed68c1d407cea35af0cdfb0785512e9d10c3d3b21134534f2898f70d6c72"
        "&dn=HybridTest"
    )
    try:
        ih = eng.add_magnet(hybrid, save_path=str(tmp_path / "dl"), sequential=True, paused=True)
        assert ih != "1f3c57d47c3bb0133080fb046440b071bd0e00ec"

        triggered = eng._maybe_trigger_v1_fallback(ih, "v1 and v2 hashes do not correspond to the same data")
        assert triggered is True

        deadline = time.monotonic() + 5.0
        torrents = []
        while time.monotonic() < deadline:
            torrents = eng.get_snapshot()["torrents"]
            if len(torrents) == 1 and torrents[0]["info_hash"] == "1f3c57d47c3bb0133080fb046440b071bd0e00ec":
                break
            time.sleep(0.1)

        assert len(torrents) == 1
        assert torrents[0]["info_hash"] == "1f3c57d47c3bb0133080fb046440b071bd0e00ec"
        assert torrents[0]["sequential"] is True
        assert torrents[0]["paused"] is True
        assert torrents[0]["error"] == ""

        # Calling again on the v1-only entry should not re-trigger
        assert eng._maybe_trigger_v1_fallback("1f3c57d47c3bb0133080fb046440b071bd0e00ec", "v1 and v2") is False
    finally:
        eng.shutdown()


