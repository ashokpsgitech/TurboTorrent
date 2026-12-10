"""FastAPI + WebSocket backend for TurboTorrent."""

from __future__ import annotations

import asyncio
import os
import signal
import subprocess
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any, Callable

from fastapi import FastAPI, File, Form, HTTPException, UploadFile, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse, HTMLResponse
from pydantic import BaseModel

from .engine import TorrentEngine

STATIC_DIR = Path(__file__).resolve().parent / "static"


class MagnetRequest(BaseModel):
    uri: str
    save_path: str | None = None
    sequential: bool = False
    paused: bool = False


class SequentialRequest(BaseModel):
    enabled: bool


class FilePrioritiesRequest(BaseModel):
    priorities: dict[int, int]


class SettingsUpdateRequest(BaseModel):
    download_dir: str | None = None
    profile: str | None = None
    download_limit_kbps: int | None = None
    upload_limit_kbps: int | None = None
    listen_port: int | None = None
    encryption: str | None = None
    enable_dht: bool | None = None
    enable_lsd: bool | None = None
    enable_upnp: bool | None = None
    auto_boost_trackers: bool | None = None
    seed_after_complete: bool | None = None


def create_app(
    engine: TorrentEngine | None = None,
    shutdown_cb: Callable[[], None] | None = None,
) -> FastAPI:
    """Create FastAPI application bound to a TorrentEngine instance."""
    owns_engine = engine is None
    shared_engine = engine

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        nonlocal shared_engine
        if shared_engine is None:
            shared_engine = TorrentEngine()
        app.state.engine = shared_engine
        try:
            yield
        finally:
            if owns_engine and shared_engine is not None:
                shared_engine.shutdown()

    app = FastAPI(title="TurboTorrent", version="1.0.0", lifespan=lifespan)

    def get_engine() -> TorrentEngine:
        eng = getattr(app.state, "engine", None) or shared_engine
        if eng is None:
            raise HTTPException(status_code=503, detail="Engine not initialized")
        return eng

    @app.get("/", response_class=HTMLResponse)
    async def index() -> FileResponse:
        return FileResponse(STATIC_DIR / "index.html")

    @app.get("/api/status")
    async def get_status() -> dict[str, Any]:
        return get_engine().get_snapshot()

    @app.post("/api/torrents/magnet")
    async def add_magnet(req: MagnetRequest) -> dict[str, Any]:
        eng = get_engine()
        try:
            ih = eng.add_torrent_url(
                req.uri,
                save_path=req.save_path or None,
                sequential=req.sequential,
                paused=req.paused,
            )
            return {"ok": True, "info_hash": ih}
        except Exception as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

    @app.post("/api/torrents/upload")
    async def upload_torrent(
        file: UploadFile = File(...),
        save_path: str | None = Form(default=None),
        sequential: bool = Form(default=False),
        paused: bool = Form(default=False),
    ) -> dict[str, Any]:
        eng = get_engine()
        try:
            content = await file.read()
            ih = eng.add_torrent_bytes(
                content,
                save_path=save_path or None,
                sequential=sequential,
                paused=paused,
            )
            return {"ok": True, "info_hash": ih}
        except Exception as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

    @app.get("/api/torrents/{info_hash}/details")
    async def torrent_details(info_hash: str) -> dict[str, Any]:
        try:
            return get_engine().get_torrent_details(info_hash)
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc

    @app.post("/api/torrents/{info_hash}/pause")
    async def pause_torrent(info_hash: str) -> dict[str, Any]:
        try:
            get_engine().pause_torrent(info_hash)
            return {"ok": True}
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc

    @app.post("/api/torrents/{info_hash}/resume")
    async def resume_torrent(info_hash: str) -> dict[str, Any]:
        try:
            get_engine().resume_torrent(info_hash)
            return {"ok": True}
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc

    @app.post("/api/torrents/{info_hash}/recheck")
    async def recheck_torrent(info_hash: str) -> dict[str, Any]:
        try:
            get_engine().recheck_torrent(info_hash)
            return {"ok": True}
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc

    @app.post("/api/torrents/{info_hash}/sequential")
    async def set_sequential(info_hash: str, req: SequentialRequest) -> dict[str, Any]:
        try:
            get_engine().set_sequential(info_hash, req.enabled)
            return {"ok": True}
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc

    @app.post("/api/torrents/{info_hash}/boost-trackers")
    async def boost_trackers(info_hash: str) -> dict[str, Any]:
        try:
            return get_engine().boost_trackers(info_hash)
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc

    @app.post("/api/torrents/{info_hash}/files/priority")
    async def set_file_priority(info_hash: str, req: FilePrioritiesRequest) -> dict[str, Any]:
        try:
            get_engine().set_file_priorities(info_hash, req.priorities)
            return {"ok": True}
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

    @app.delete("/api/torrents/{info_hash}")
    async def remove_torrent(info_hash: str, delete_files: bool = False) -> dict[str, Any]:
        try:
            get_engine().remove_torrent(info_hash, delete_files=delete_files)
            return {"ok": True}
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc

    @app.post("/api/torrents/{info_hash}/open-folder")
    async def open_folder(info_hash: str) -> dict[str, Any]:
        try:
            target, folder = get_engine().get_open_target_path(info_hash)
            if os.name == "nt":
                if target.exists() and target.resolve() != folder.resolve():
                    subprocess.Popen(["explorer", "/select,", str(target.resolve())])
                elif folder.exists():
                    os.startfile(str(folder.resolve()))
            return {"ok": True, "path": str(target if target.exists() else folder)}
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc

    @app.get("/api/settings")
    async def get_settings() -> dict[str, Any]:
        return get_engine().settings.to_dict()

    @app.post("/api/settings")
    async def update_settings(req: SettingsUpdateRequest) -> dict[str, Any]:
        updates = {k: v for k, v in req.model_dump().items() if v is not None}
        updated = get_engine().update_settings(updates)
        return {"ok": True, "settings": updated.to_dict()}

    @app.post("/api/system/shutdown")
    async def shutdown_service() -> dict[str, Any]:
        loop = asyncio.get_running_loop()

        def _trigger_stop() -> None:
            if shutdown_cb is not None:
                shutdown_cb()
            else:
                os.kill(os.getpid(), signal.SIGTERM)

        loop.call_later(0.15, _trigger_stop)
        return {"ok": True, "message": "TurboTorrent service stopping"}

    @app.websocket("/ws/status")
    async def ws_status(websocket: WebSocket) -> None:
        await websocket.accept()
        eng = get_engine()
        try:
            while True:
                await websocket.send_json(eng.get_snapshot())
                await asyncio.sleep(1.0)
        except WebSocketDisconnect:
            return
        except Exception:
            return

    return app

