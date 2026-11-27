"""The Vault App API - FastAPI service.

A companion of the Telegram audiobook bot: it shares the bot's database
(the SAME MongoDB in production) and exposes the catalog to the Android
app.  Audio bytes never touch this service - the app streams directly from
the bot's ``/stream?id=…`` endpoint (this API only mints the 24h link).

Endpoints (prefix ``/api/v1``):

* ``GET    /files``            browse/search the catalog (title, author, …)
* ``GET    /files/{fid}``      one file + fresh stream url + cover + resume
* ``GET    /bookmarks``        this device's saved positions (X-Device-Id)
* ``PUT    /bookmarks/{fid}``  save/update a position
* ``DELETE /bookmarks/{fid}``  remove one
* ``GET    /stats``            catalog counters
* ``GET    /healthz``          Render health check (root level)
"""
from __future__ import annotations

import logging
from contextlib import asynccontextmanager
from typing import Any

from fastapi import FastAPI, Header, HTTPException, Query
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel, Field

from . import covers
from .config import load_settings
from .db import is_streamable, make_store

LOGGER = logging.getLogger("vault.app")

ORDER_WHITELIST = {"recent", "popular", "title", "author", "largest", "smallest"}


def _file_public(record: dict[str, Any]) -> dict[str, Any]:
    """The app-facing projection of a files document."""
    return {
        "file_unique_id": record.get("file_unique_id"),
        "title": record.get("title") or "",
        "author": record.get("author") or "",
        "narrator": record.get("narrator") or "",
        "kind": record.get("kind") or "other",
        "file_name": record.get("file_name") or "",
        "file_size": int(record.get("file_size") or 0),
        "duration": int(record.get("duration") or 0),
        "language": record.get("language") or "",
        "year": int(record.get("year") or 0) or None,
        "series": record.get("series") or "",
        "series_index": record.get("series_index") or "",
        "tags": record.get("tags") or [],
        "description": record.get("description") or "",
        "downloads": int(record.get("downloads") or 0),
        "streamable": is_streamable(record),
        "created_at": record.get("created_at") or "",
    }


def _stream_url(settings: Any, fid: str) -> str:
    from urllib.parse import quote

    return f"{settings.bot_base_url}/stream?id={quote(str(fid), safe='')}"


class BookmarkIn(BaseModel):
    position_ms: int = Field(ge=0)
    note: str = Field(default="", max_length=200)


@asynccontextmanager
async def lifespan(app: FastAPI):
    settings = load_settings()
    store = make_store(settings)
    try:
        await store.connect()
    except Exception as exc:
        LOGGER.exception("database connection failed: %s", exc)
        raise
    app.state.settings = settings
    app.state.store = store
    LOGGER.info(
        "Vault App API ready (backend=%s, bot=%s)", store.backend, settings.bot_base_url or "unconfigured"
    )
    try:
        yield
    finally:
        await store.close()


app = FastAPI(title="Vault App API", version="1.0.0", lifespan=lifespan)

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],  # the Android app sends no Origin; this eases web testing
    allow_methods=["*"],
    allow_headers=["*"],
)


def _device(device_id: str | None) -> str:
    """The device identity header, validated to a safe charset."""
    value = (device_id or "").strip()
    if not value or len(value) > 128 or any(ch in value for ch in ("|", "\x00", "\n")):
        raise HTTPException(status_code=400, detail="a valid X-Device-Id header is required")
    return value


@app.get("/healthz")
async def healthz() -> dict[str, Any]:
    store: Any = app.state.store
    try:
        stats = await store.stats()
    except Exception as exc:  # the DB is down - say so, don't 500-loop
        return {"status": "degraded", "db": "down", "error": str(exc)[:200]}
    return {"status": "ok", "db": store.backend, **stats}


@app.get("/api/v1/stats")
async def stats() -> dict[str, Any]:
    store: Any = app.state.store
    return await store.stats()


@app.get("/api/v1/files")
async def list_files(
    q: str = Query(default="", max_length=120),
    kind: str | None = Query(default=None, max_length=20),
    order: str = Query(default="recent"),
    limit: int = Query(default=30, ge=1, le=100),
    offset: int = Query(default=0, ge=0),
) -> dict[str, Any]:
    store: Any = app.state.store
    settings: Any = app.state.settings
    if order not in ORDER_WHITELIST:
        order = "recent"
    kind = (kind or "").strip().lower() or None
    rows = await store.search_files(q, kind=kind, order=order, limit=limit, offset=offset)
    total = await store.count_files(q, kind=kind)
    files = []
    for row in rows:
        item = _file_public(row)
        item["cover_url"] = await covers.resolve_cover(
            store, row, bot_token=settings.bot_token
        )
        item["stream_url"] = _stream_url(settings, row["file_unique_id"]) if (
            item["streamable"] and settings.bot_base_url
        ) else ""
        files.append(item)
    return {"total": total, "limit": limit, "offset": offset, "files": files}


@app.get("/api/v1/files/{file_unique_id}")
async def file_detail(
    file_unique_id: str,
    x_device_id: str | None = Header(default=None),
) -> dict[str, Any]:
    store: Any = app.state.store
    settings: Any = app.state.settings
    record = await store.get_file(file_unique_id)
    if record is None:
        raise HTTPException(status_code=404, detail="file not found")
    item = _file_public(record)
    item["cover_url"] = await covers.resolve_cover(store, record, bot_token=settings.bot_token)

    # resume position (this device) - the "continue listening" source
    resume_ms = 0
    if x_device_id:
        with_device = _device(x_device_id)
        for mark in await store.list_bookmarks(with_device):
            if mark.get("file_unique_id") == file_unique_id:
                resume_ms = int(mark.get("position_ms") or 0)
                break
    item["resume_position_ms"] = resume_ms

    if item["streamable"] and settings.bot_base_url:
        # mint/refresh the 24h stream link so the player URL is always fresh
        await store.ensure_stream_link(file_unique_id)
        item["stream_url"] = _stream_url(settings, file_unique_id)
    else:
        item["stream_url"] = ""
    return item


@app.get("/api/v1/search")
async def search(
    q: str = Query(min_length=1, max_length=120),
    kind: str | None = Query(default=None, max_length=20),
    limit: int = Query(default=30, ge=1, le=100),
) -> dict[str, Any]:
    """Convenience alias of /files?q=… for the app's search box."""
    return await list_files(q=q, kind=kind, order="recent", limit=limit, offset=0)


@app.get("/api/v1/bookmarks")
async def list_bookmarks(x_device_id: str | None = Header(default=None)) -> dict[str, Any]:
    store: Any = app.state.store
    device = _device(x_device_id)
    marks = await store.list_bookmarks(device)
    # attach current titles so the UI can render without a second round trip
    out: list[dict[str, Any]] = []
    for mark in marks:
        record = await store.get_file(str(mark.get("file_unique_id")))
        out.append(
            {
                **mark,
                "title": (record or {}).get("title") or mark.get("note") or "Unknown title",
                "author": (record or {}).get("author") or "",
                "kind": (record or {}).get("kind") or "",
                "file_size": int((record or {}).get("file_size") or 0),
                "duration": int((record or {}).get("duration") or 0),
                "cover_url": (
                    await covers.resolve_cover(
                        store, record, bot_token=app.state.settings.bot_token
                    )
                    if record
                    else None
                ),
                "streamable": is_streamable(record or {}),
            }
        )
    return {"bookmarks": out}


@app.put("/api/v1/bookmarks/{file_unique_id}")
async def save_bookmark(
    file_unique_id: str,
    body: BookmarkIn,
    x_device_id: str | None = Header(default=None),
) -> dict[str, Any]:
    store: Any = app.state.store
    device = _device(x_device_id)
    record = await store.get_file(file_unique_id)
    if record is None:
        raise HTTPException(status_code=404, detail="file not found")
    mark = await store.upsert_bookmark(device, file_unique_id, body.position_ms, body.note)
    return {"ok": True, "bookmark": mark}


@app.delete("/api/v1/bookmarks/{file_unique_id}")
async def delete_bookmark(
    file_unique_id: str,
    x_device_id: str | None = Header(default=None),
) -> dict[str, Any]:
    store: Any = app.state.store
    device = _device(x_device_id)
    removed = await store.delete_bookmark(device, file_unique_id)
    return {"ok": True, "deleted": removed}


def create_app() -> FastAPI:
    return app


if __name__ == "__main__":
    import uvicorn

    s = load_settings()
    uvicorn.run("app.main:app", host="0.0.0.0", port=s.port, log_level="info")
