"""Native desktop window launcher using pywebview (Edge WebView2) + embedded FastAPI."""

from __future__ import annotations

import json
import os
import socket
import sys
import threading
import time
from pathlib import Path

import httpx
import uvicorn
import webview

from .api import create_app
from .config import get_default_data_dir


def _ensure_stdio() -> None:
    """Prevent crashes when running in PyInstaller --windowed mode (stdout/stderr is None)."""
    if sys.stdout is None:
        sys.stdout = open(os.devnull, "w", encoding="utf-8")
    if sys.stderr is None:
        sys.stderr = open(os.devnull, "w", encoding="utf-8")


def _pick_port(host: str, preferred: int = 8765) -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        try:
            s.bind((host, preferred))
            return preferred
        except OSError:
            s.bind((host, 0))
            return int(s.getsockname()[1])


def run_desktop(host: str = "127.0.0.1", preferred_port: int = 8765) -> int:
    """Start embedded FastAPI/libtorrent server and open native desktop window."""
    _ensure_stdio()

    port = _pick_port(host, preferred_port)
    pid_file = get_default_data_dir() / "turbotorrent.pid"
    pid_file.parent.mkdir(parents=True, exist_ok=True)
    pid_file.write_text(
        json.dumps({"pid": os.getpid(), "host": host, "port": port}),
        encoding="utf-8",
    )

    server_ref: dict[str, uvicorn.Server] = {}
    window_ref: dict[str, webview.Window] = {}

    def _request_stop() -> None:
        srv = server_ref.get("server")
        if srv is not None:
            srv.should_exit = True
        win = window_ref.get("window")
        if win is not None:
            try:
                win.destroy()
            except Exception:
                pass

    app = create_app(shutdown_cb=_request_stop)
    config = uvicorn.Config(
        app,
        host=host,
        port=port,
        log_level="warning",
        log_config=None,
    )
    server = uvicorn.Server(config)
    server_ref["server"] = server

    server_thread = threading.Thread(target=server.run, name="turbotorrent-uvicorn", daemon=True)
    server_thread.start()

    url = f"http://{host}:{port}"
    deadline = time.monotonic() + 12.0
    while time.monotonic() < deadline and server_thread.is_alive():
        try:
            r = httpx.get(f"{url}/api/status", timeout=0.5)
            if r.status_code == 200:
                break
        except Exception:
            time.sleep(0.1)

    window = webview.create_window(
        "TurboTorrent",
        url,
        width=1160,
        height=780,
        min_size=(820, 560),
        background_color="#0b101b",
    )
    window_ref["window"] = window

    def _on_closed() -> None:
        srv = server_ref.get("server")
        if srv is not None:
            srv.should_exit = True

    window.events.closed += _on_closed

    try:
        webview.start(gui="edgechromium")
    finally:
        server.should_exit = True
        server_thread.join(timeout=4.0)
        if pid_file.exists():
            try:
                pid_file.unlink()
            except Exception:
                pass
    return 0
