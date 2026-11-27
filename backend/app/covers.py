"""Cover resolution for app cards.

Order (first hit wins, cached 30 days in the app's own ``app_covers``):

1. the file's own Telegram thumbnail (``thumbnail_file_id``) - for audio
   with embedded album art this IS the cover; needs ``BOT_TOKEN``;
2. Google Books (``imageLinks``) - clean public CDN, no token;
3. Open Library (``cover_i``).

Every failure degrades to ``None`` - the app then draws a titled
placeholder.  The API must stay fast, so each step has a short timeout and
the whole chain never blocks the response for more than a few seconds.
"""
from __future__ import annotations

import asyncio
import logging
import re
from typing import Any

import httpx

LOGGER = logging.getLogger(__name__)

NEGATIVE = "__none__"  # cached "no cover found" marker (7-day TTL)

TIMEOUT = httpx.Timeout(6.0)
# Wall-clock budget for the WHOLE external chain (telegram -> google -> OL).
# A list page resolves many covers, so a single file must never stall it.
CHAIN_BUDGET = 8.0

GOOGLE_BOOKS = "https://www.googleapis.com/books/v1/volumes"
OPEN_LIBRARY = "https://openlibrary.org/search.json"
TELEGRAM_API = "https://api.telegram.org"


def _quote(value: str) -> str:
    from urllib.parse import quote_plus

    return quote_plus(value)


async def _telegram_cover(client: httpx.AsyncClient, token: str, file_id: str) -> str | None:
    """Resolve a small Telegram file (thumbnail) to its public file url."""
    if not file_id or len(file_id) < 10:
        return None
    try:
        response = await client.get(
            f"{TELEGRAM_API}/bot{token}/getFile", params={"file_id": file_id}
        )
        data = response.json()
        if not data.get("ok"):
            return None
        path = str((data.get("result") or {}).get("file_path") or "")
        return f"{TELEGRAM_API}/file/bot{token}/{path}" if path else None
    except Exception as exc:
        LOGGER.debug("telegram cover failed: %s", exc)
        return None


async def _google_books_cover(
    client: httpx.AsyncClient, title: str, author: str
) -> str | None:
    query = f'intitle:"{title}"'
    if author:
        query += f' inauthor:"{author}"'
    try:
        response = await client.get(
            GOOGLE_BOOKS,
            params={"q": query, "maxResults": "4", "printType": "books"},
        )
        data = response.json()
        for item in data.get("items") or []:
            links = (item.get("volumeInfo") or {}).get("imageLinks") or {}
            for key in ("thumbnail", "smallThumbnail"):
                url = str(links.get(key) or "")
                if url:
                    return url
    except Exception as exc:
        LOGGER.debug("google books cover failed: %s", exc)
    return None


async def _open_library_cover(client: httpx.AsyncClient, title: str, author: str) -> str | None:
    params: dict[str, str] = {"title": title, "limit": "6", "fields": "cover_i,title,author_name"}
    if author:
        params["author"] = author
    try:
        response = await client.get(OPEN_LIBRARY, params=params)
        data = response.json()
        for doc in data.get("docs") or []:
            cover = doc.get("cover_i")
            if cover:
                return f"https://covers.openlibrary.org/b/id/{cover}-M.jpg"
    except Exception as exc:
        LOGGER.debug("open library cover failed: %s", exc)
    return None


def _looks_like_html(url: str) -> bool:
    return bool(re.search(r"\.(html?|php)(\?|$)", url, re.IGNORECASE))


async def resolve_cover(
    store: Any, record: dict[str, Any], *, bot_token: str = ""
) -> str | None:
    """The best cover url for one file, with a persistent cache.

    ``record`` is a cleaned files document (title, author, file_unique_id,
    thumbnail_file_id, …)."""
    key = str(record.get("file_unique_id") or "")
    if not key:
        return None
    cached = await store.get_cover_cache(key)
    if cached == NEGATIVE:
        return None
    if cached:
        return cached

    title = re.sub(r"\s+", " ", str(record.get("title") or "")).strip()
    author = re.sub(r"\s+", " ", str(record.get("author") or "")).strip()

    async def _chain() -> str | None:
        async with httpx.AsyncClient(timeout=TIMEOUT, follow_redirects=True) as client:
            found: str | None = None
            if bot_token and record.get("thumbnail_file_id"):
                found = await _telegram_cover(
                    client, bot_token, str(record["thumbnail_file_id"])
                )
            if not found and title:
                found = await _google_books_cover(client, title, author)
            if not found and title:
                found = await _open_library_cover(client, title, author)
            return found

    # The list endpoint resolves up to 30 covers per page - the chain must
    # have a hard wall-clock budget, or a cold cache makes the API stall.
    try:
        found = await asyncio.wait_for(_chain(), timeout=CHAIN_BUDGET)
    except asyncio.TimeoutError:
        # No cover *yet*: return None but do NOT cache a negative, so the
        # next request can retry the chain.
        return None

    if found and _looks_like_html(found):
        found = None
    if found:
        await store.set_cover_cache(key, found)
    else:
        await store.set_cover_cache(key, NEGATIVE)
    return found
