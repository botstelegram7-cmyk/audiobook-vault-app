"""The Vault App API - FastAPI service.

A companion of the Telegram audiobook bot: it shares the bot's database
(the SAME MongoDB in production) and exposes the catalog to the Android
app.  The app only ever talks to THIS one service: ``/stream?id=…`` here
proxies the bot's own Range-capable stream endpoint (after minting the
24h link in the bot's ``stream_links`` collection), so the phone needs a
single base url - the one this service is deployed at.

Endpoints (prefix ``/api/v1``):

* ``GET    /files``            browse/search the catalog (title, author, …)
* ``GET    /files/{fid}``      one file + fresh stream url + cover + resume
* ``GET    /bookmarks``        this device's saved positions (X-Device-Id)
* ``PUT    /bookmarks/{fid}``  save/update a position
* ``DELETE /bookmarks/{fid}``  remove one
* ``GET    /shelves``          home-page feeds: top series, authors, genres
* ``GET    /stats``            catalog counters
* ``GET    /stream?id=…``      audio bytes (Range-capable bot proxy)
* ``GET    /healthz``          DB-aware health check
* ``GET    /``                 banner (base url answers, instead of 404)
"""
from __future__ import annotations

import asyncio
import logging
from contextlib import asynccontextmanager
from typing import Any
from urllib.parse import quote

import httpx
from fastapi import FastAPI, Header, HTTPException, Query, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import RedirectResponse, StreamingResponse
from pydantic import BaseModel, Field

from . import covers
from .config import load_settings
from .db import is_readable, is_streamable, make_store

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
        "readable": is_readable(record),
        "created_at": record.get("created_at") or "",
    }


def _public_base(settings: Any, request: Request) -> str:
    """The public origin of THIS service.

    Explicit ``PUBLIC_BASE_URL`` wins (behind a reverse proxy where the
    request Host is an internal name); otherwise derive from the request.
    """
    explicit = getattr(settings, "public_base_url", "") or ""
    if explicit:
        return explicit.rstrip("/")
    return str(request.base_url).rstrip("/")


def _stream_url(settings: Any, request: Request, fid: str) -> str:
    """The audio url handed to the app - always THIS service's /stream.

    The phone therefore needs exactly one base url (the one it is already
    talking to for the API); the bot's own url stays a server-side secret.
    """
    return f"{_public_base(settings, request)}/stream?id={quote(str(fid), safe='')}"


# --------------------------------------------------------------------------- #
#  Background work (cover warm-up) - never blocks a response
# --------------------------------------------------------------------------- #
_BG_TASKS: set[asyncio.Task] = set()


def _background(coro) -> None:
    """Fire-and-forget: warm caches without delaying the response.

    The task set keeps a reference so the event loop doesn't GC a running
    task; finished tasks discard themselves.
    """
    task = asyncio.get_running_loop().create_task(coro)
    _BG_TASKS.add(task)
    task.add_done_callback(_BG_TASKS.discard)


async def _warm_cover(store: Any, row: dict[str, Any], bot_token: str) -> None:
    try:
        await covers.resolve_cover(store, row, bot_token=bot_token)
    except Exception:  # a background warm-up must never log-spam
        LOGGER.debug("cover warm-up failed for %s", row.get("file_unique_id"), exc_info=True)


async def _cached_cover(store: Any, row: dict[str, Any]) -> str | None:
    """Cover from the persistent cache only (one indexed read).

    A cached NEGATIVE ("we looked, no cover") is the same as no cover -
    both mean "let the client's on-demand endpoint decide later".
    """
    key = str(row.get("file_unique_id") or "")
    if not key:
        return None
    cached = await store.get_cover_cache(key)
    if cached in (None, covers.NEGATIVE):
        return None
    return cached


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


@app.get("/", include_in_schema=False)
async def root() -> dict[str, Any]:
    """A friendly banner so the bare base url doesn't answer ``404``.

    Render's default health check hits ``/`` too - it now gets a real
    answer (the DB-independent check itself lives at ``/healthz``).
    """
    return {
        "app": "Audiobook Vault API",
        "status": "ok",
        "docs": "/docs",
        "health": "/healthz",
        "catalog": "/api/v1/files",
        "home_feeds": "/api/v1/shelves",
    }


@app.get("/api/v1/stats")
async def stats() -> dict[str, Any]:
    store: Any = app.state.store
    return await store.stats()


@app.get("/api/v1/files")
async def list_files(
    request: Request,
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

    # One batched cover-cache read for the whole page (not one per row): this
    # keeps the page in a single Mongo round-trip regardless of page size, so
    # it returns fast even on a fully cold cache.  A miss is NOT warmed here -
    # the app's image loader fetches each VISIBLE card on demand via
    # /files/{id}/cover, which warms the cache lazily as cards appear.
    cover_map = await store.get_cover_caches(
        [str(r.get("file_unique_id") or "") for r in rows]
    )
    files = []
    for row in rows:
        item = _file_public(row)
        item["cover_url"] = cover_map.get(str(row.get("file_unique_id") or ""))
        item["stream_url"] = _stream_url(settings, request, row["file_unique_id"]) if (
            item["streamable"] and settings.bot_base_url
        ) else ""
        files.append(item)
    return {"total": total, "limit": limit, "offset": offset, "files": files}


@app.get("/api/v1/files/{file_unique_id}/cover")
async def file_cover(
    file_unique_id: str,
) -> Any:
    """On-demand cover: resolves (cache-first) and 302-redirects to the image.

    The app's image loader (Coil) points at this url when a list row has no
    cached cover yet: it follows the redirect and disk-caches the image, so
    a cover is fetched at most once per device and never blocks a list page.
    404 = no cover exists for this file (the client shows a placeholder).
    """
    store: Any = app.state.store
    settings: Any = app.state.settings
    record = await store.get_file(file_unique_id)
    if record is None:
        raise HTTPException(status_code=404, detail="file not found")
    url = await covers.resolve_cover(store, record, bot_token=settings.bot_token)
    if not url:
        raise HTTPException(status_code=404, detail="no cover")
    return RedirectResponse(url, status_code=302)


@app.get("/api/v1/files/{file_unique_id}/read")
async def file_read(
    request: Request,
    file_unique_id: str,
    ch: int = Query(default=0, ge=0),
) -> Any:
    """Proxy the bot's reader so the app keeps its single-base-url design.

    The bot renders EPUB chapters as styled HTML (``?ch=N``) and serves raw
    PDFs with Range support.  The phone never learns the bot's url; it only
    ever talks to this service.  Statuses are passed through so the app can
    show meaningful states (415 not readable online, 503 reader not
    configured, 502 source unreachable, …).
    """
    store: Any = app.state.store
    settings: Any = app.state.settings
    record = await store.get_file(file_unique_id)
    if record is None:
        raise HTTPException(status_code=404, detail="file not found")
    if not settings.bot_base_url:
        raise HTTPException(
            status_code=503, detail="reader not configured - set BOT_BASE_URL"
        )

    upstream_url = (
        f"{settings.bot_base_url}/read?id={quote(str(file_unique_id), safe='')}&ch={ch}"
    )
    upstream_headers = {"Range": request.headers["range"]} if "range" in request.headers else {}
    client = httpx.AsyncClient(
        follow_redirects=True,
        timeout=httpx.Timeout(30.0, read=300.0),
    )
    try:
        upstream = await client.send(
            client.build_request("GET", upstream_url, headers=upstream_headers),
            stream=True,
        )
    except httpx.HTTPError as exc:
        await client.aclose()
        raise HTTPException(
            status_code=502, detail=f"reader upstream failed: {exc.__class__.__name__}"
        )

    passthrough = (
        "content-type",
        "content-range",
        "accept-ranges",
        "content-length",
        "last-modified",
    )
    headers = {
        key: upstream.headers[key]
        for key in passthrough
        if upstream.headers.get(key)
    }
    # never let a bot-set cookie/encoding leak to the client
    headers.pop("content-encoding", None)

    async def pipe():
        try:
            async for chunk in upstream.aiter_bytes(1024 * 256):
                yield chunk
        finally:
            await upstream.aclose()
            await client.aclose()

    return StreamingResponse(
        pipe(), status_code=upstream.status_code, headers=headers
    )


@app.get("/api/v1/files/{file_unique_id}")
async def file_detail(
    file_unique_id: str,
    request: Request,
    x_device_id: str | None = Header(default=None),
) -> dict[str, Any]:
    store: Any = app.state.store
    settings: Any = app.state.settings
    record = await store.get_file(file_unique_id)
    if record is None:
        raise HTTPException(status_code=404, detail="file not found")
    item = _file_public(record)
    # cache-only cover (fast); the detail screen's loader also falls back to
    # /files/{id}/cover, and the miss is warmed in the background now.
    cover = await _cached_cover(store, record)
    item["cover_url"] = cover
    if cover is None:
        _background(_warm_cover(store, record, settings.bot_token))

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
        item["stream_url"] = _stream_url(settings, request, file_unique_id)
    else:
        item["stream_url"] = ""
    return item


@app.get("/api/v1/search")
async def search(
    request: Request,
    q: str = Query(min_length=1, max_length=120),
    kind: str | None = Query(default=None, max_length=20),
    limit: int = Query(default=30, ge=1, le=100),
) -> dict[str, Any]:
    """Convenience alias of /files?q=… for the app's search box."""
    return await list_files(
        request, q=q, kind=kind, order="recent", limit=limit, offset=0
    )


@app.get("/api/v1/shelves")
async def shelves(limit: int = Query(default=12, ge=1, le=50)) -> dict[str, Any]:
    """Home-page feeds: the top series ("your shelves"), authors and genres."""
    store: Any = app.state.store
    return await store.shelves(limit)


@app.get("/stream")
async def stream_media(
    request: Request,
    id: str = Query(min_length=1, max_length=128),
) -> Any:
    """Audio bytes - the app's ONLY audio url.

    Mints/refreshes the 24h link in the bot's ``stream_links`` collection,
    then proxies the bot's Range-capable ``/stream`` so seeking works.  The
    bot's real base url is a server-side secret and never reaches the app.
    """
    store: Any = app.state.store
    settings: Any = app.state.settings
    record = await store.get_file(id)
    if record is None:
        raise HTTPException(status_code=404, detail="file not found")
    if not is_streamable(record):
        raise HTTPException(status_code=415, detail="not streamable")
    if not settings.bot_base_url:
        raise HTTPException(status_code=503, detail="bot not configured")

    await store.ensure_stream_link(id)
    bot_url = f"{settings.bot_base_url}/stream?id={quote(str(id), safe='')}"

    upstream_headers = {"Range": request.headers["range"]} if "range" in request.headers else {}
    client = httpx.AsyncClient(
        follow_redirects=True,
        timeout=httpx.Timeout(30.0, read=900.0),  # long reads: big audiobooks
    )
    try:
        upstream = await client.send(
            client.build_request("GET", bot_url, headers=upstream_headers),
            stream=True,
        )
    except httpx.HTTPError as exc:
        await client.aclose()
        raise HTTPException(status_code=502, detail=f"upstream stream failed: {exc.__class__.__name__}")

    passthrough = ("content-type", "content-range", "accept-ranges", "content-length")
    headers = {
        key: upstream.headers[key]
        for key in passthrough
        if key in upstream.headers
    }
    headers.setdefault("accept-ranges", "bytes")

    async def pipe():
        try:
            async for chunk in upstream.aiter_bytes(1024 * 256):
                yield chunk
        finally:
            await upstream.aclose()
            await client.aclose()

    return StreamingResponse(
        pipe(), status_code=upstream.status_code, headers=headers
    )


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
