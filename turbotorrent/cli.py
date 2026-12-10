"""CLI and server launcher for TurboTorrent."""

from __future__ import annotations

import argparse
import json
import os
import sys
import threading
import time
import webbrowser
from pathlib import Path

import httpx
import uvicorn

from .api import create_app
from .config import get_default_data_dir
from .desktop import run_desktop
from .engine import TorrentEngine


def _fmt_rate(bps: int) -> str:
    for unit in ("B/s", "KB/s", "MB/s", "GB/s"):
        if bps < 1024.0:
            return f"{bps:6.1f} {unit}"
        bps /= 1024.0
    return f"{bps:6.1f} TB/s"


def _pid_file_path() -> Path:
    return get_default_data_dir() / "turbotorrent.pid"


def cmd_stop() -> int:
    pid_file = _pid_file_path()
    if not pid_file.exists():
        print("No running TurboTorrent service PID file found.")
        return 0
    try:
        info = json.loads(pid_file.read_text(encoding="utf-8"))
        port = int(info.get("port", 8765))
        httpx.post(f"http://127.0.0.1:{port}/api/system/shutdown", timeout=3.0)
        print(f"Sent graceful shutdown request to port {port}.")
        return 0
    except Exception as exc:
        print(f"Failed to stop running service: {exc}")
        return 1


def cmd_serve(host: str, port: int, no_browser: bool) -> int:
    server_ref: dict[str, uvicorn.Server] = {}

    def _request_stop() -> None:
        srv = server_ref.get("server")
        if srv is not None:
            srv.should_exit = True

    app = create_app(shutdown_cb=_request_stop)
    config = uvicorn.Config(app, host=host, port=port, log_level="warning")
    server = uvicorn.Server(config)
    server_ref["server"] = server

    pid_file = _pid_file_path()
    pid_file.parent.mkdir(parents=True, exist_ok=True)
    pid_file.write_text(
        json.dumps({"pid": os.getpid(), "host": host, "port": port}),
        encoding="utf-8",
    )

    url = f"http://{host}:{port}"
    if not no_browser:
        threading.Timer(1.0, lambda: webbrowser.open(url)).start()
    print(f"TurboTorrent Web UI starting at {url}")
    try:
        server.run()
    finally:
        if pid_file.exists():
            try:
                pid_file.unlink()
            except Exception:
                pass
    return 0


def cmd_download(source: str, output_dir: str | None, sequential: bool) -> int:
    engine = TorrentEngine()
    try:
        src_path = Path(source)
        if src_path.exists() and src_path.is_file():
            ih = engine.add_torrent_bytes(src_path.read_bytes(), save_path=output_dir, sequential=sequential)
        else:
            ih = engine.add_torrent_url(source, save_path=output_dir, sequential=sequential)

        print(f"Downloading [{ih}] in {engine.settings.profile.upper()} mode...")
        while True:
            snap = engine.get_snapshot()
            matches = [t for t in snap["torrents"] if t["info_hash"] == ih]
            if not matches:
                break
            st = matches[0]
            line = (
                f"\r[{st['state']}] {st['progress']:5.1f}% | "
                f"DL: {_fmt_rate(st['download_rate'])} | "
                f"UL: {_fmt_rate(st['upload_rate'])} | "
                f"Peers: {st['num_peers']} | Seeds: {st['num_seeds']}   "
            )
            sys.stdout.write(line)
            sys.stdout.flush()
            if st["progress"] >= 100.0 and st["state"] in ("seeding", "finished"):
                print(f"\nCompleted: {st['name']} -> {st['save_path']}")
                break
            time.sleep(0.5)
    except KeyboardInterrupt:
        print("\nStopping and saving resume data...")
    finally:
        engine.shutdown()
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="turbotorrent", description="TurboTorrent High-Speed BitTorrent Client")
    sub = parser.add_subparsers(dest="command")

    gui_p = sub.add_parser("gui", help="Launch TurboTorrent as a standalone desktop window (default)")
    gui_p.add_argument("--host", default="127.0.0.1")
    gui_p.add_argument("--port", type=int, default=8765)

    serve_p = sub.add_parser("serve", help="Start the Web UI and API server for browser access")
    serve_p.add_argument("--host", default="127.0.0.1")
    serve_p.add_argument("--port", type=int, default=8765)
    serve_p.add_argument("--no-browser", action="store_true")

    dl_p = sub.add_parser("download", help="Download a magnet link or .torrent file in the terminal")
    dl_p.add_argument("source", help="Magnet URI, .torrent file path, or .torrent URL")
    dl_p.add_argument("-o", "--output", default=None, help="Output directory")
    dl_p.add_argument("--sequential", action="store_true", help="Download pieces sequentially")

    sub.add_parser("stop", help="Stop a running TurboTorrent service gracefully")

    args = parser.parse_args(argv)
    if args.command == "download":
        return cmd_download(args.source, args.output, args.sequential)
    if args.command == "stop":
        return cmd_stop()
    if args.command == "serve":
        return cmd_serve(
            getattr(args, "host", "127.0.0.1"),
            getattr(args, "port", 8765),
            getattr(args, "no_browser", False),
        )
    return run_desktop(
        getattr(args, "host", "127.0.0.1"),
        getattr(args, "port", 8765),
    )


if __name__ == "__main__":
    raise SystemExit(main())

