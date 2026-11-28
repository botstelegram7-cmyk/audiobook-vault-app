"""The Vault App data layer.

One async interface, two engines - mirroring the bot's own dual backend:

* :class:`MongoStore`  - the production case. Reads the bot's ``files``
  collection in the SAME MongoDB (``DATABASE_URL``) the bot uses, so the app
  always sees exactly what the bot has indexed. Search uses the same
  ranking the bot uses (title hit = 3, author = 2, anything else = 1).
* :class:`SqliteStore` - the local case (the bot's ``.sqlite3`` file).

App-owned data lives in its own collections/tables (``app_bookmarks``,
``app_covers``) - never mixed into the bot's.  The single shared write is
the 24h stream-link mint in the bot's ``stream_links`` collection, using
the bot's exact schema (``_id = file_unique_id``, ``created_at`` ISO).
"""
from __future__ import annotations

import functools
import json
import re
from datetime import UTC, datetime
from typing import Any, Protocol

STREAM_TTL_HOURS = 24  # must match the bot's streaming.py

FILE_FIELDS = (
    "file_unique_id",
    "file_id",
    "kind",
    "title",
    "author",
    "narrator",
    "series",
    "series_index",
    "file_name",
    "mime_type",
    "file_size",
    "duration",
    "language",
    "year",
    "tags",
    "description",
    "thumbnail_file_id",
    "source_chat_id",
    "source_chat_title",
    "source_username",
    "source_message_id",
    "source_link",
    "source_aliases",
    "uploader_id",
    "uploader_name",
    "cache_chat_id",
    "cache_message_id",
    "downloads",
    "search_blob",
    "created_at",
    "updated_at",
)

#: audio/video kinds the player can play (+ the bot's streamable rule)
AUDIO_KINDS = {"audio", "video", "archive"}

#: tags that are format labels, not genres - filtered out of the "genres" feed
KIND_LABEL_TAGS = {"audio", "audiobook", "ebook", "video", "book", "mp3", "m4b"}
STREAMABLE_EXTENSIONS = (
    ".mp3",
    ".m4a",
    ".m4b",
    ".aac",
    ".ogg",
    ".opus",
    ".flac",
    ".wav",
    ".wma",
    ".mp4",
    ".mkv",
    ".avi",
    ".mov",
    ".webm",
    ".m4v",
    ".3gp",
)


def now_iso() -> str:
    return datetime.now(UTC).isoformat()


#: covers older than this stop being served from the persistent cache
COVER_CACHE_TTL_DAYS = 30


def _cover_fresh(cached_at_raw: Any) -> bool:
    """True if a cached cover's timestamp is within the TTL."""
    try:
        cached_at = datetime.fromisoformat(str(cached_at_raw))
        if cached_at.tzinfo is None:
            cached_at = cached_at.replace(tzinfo=UTC)
    except (ValueError, TypeError, KeyError):
        return False
    return (datetime.now(UTC) - cached_at).days < COVER_CACHE_TTL_DAYS


def is_streamable(record: dict[str, Any]) -> bool:
    """Same rule as the bot: audio/video kinds, or a known audio extension."""
    kind = str(record.get("kind") or "")
    if kind in {"audio", "video"}:
        return True
    name = str(record.get("file_name") or "").lower()
    return any(name.endswith(ext) for ext in STREAMABLE_EXTENSIONS)


#: extensions the online reader can open (mirrors the bot's reader.is_readable)
READABLE_EXTENSIONS = (".epub", ".pdf")


def is_readable(record: dict[str, Any]) -> bool:
    """Same rule as the bot: an EPUB/PDF with a source message to fetch from.

    Exposed to the app so the detail screen can show a real **Read** action
    (and honestly hide it for audio-only files) instead of a fake one."""
    if not (record.get("source_chat_id") and record.get("source_message_id")):
        return False
    name = str(record.get("file_name") or "").lower()
    return any(name.endswith(ext) for ext in READABLE_EXTENSIONS)


def clean_file(doc: dict[str, Any] | None) -> dict[str, Any] | None:
    """Normalize a raw document/row to the public field set.

    ``_id`` is the file_unique_id in Mongo; tags come back as an array in
    Mongo and as a JSON string in SQLite - both are normalised to a list."""
    if doc is None:
        return None
    out: dict[str, Any] = {}
    for key in FILE_FIELDS:
        if key in doc and doc[key] is not None:
            out[key] = doc[key]
    if "file_unique_id" not in out:
        out["file_unique_id"] = str(doc.get("_id") or "")
    tags = out.get("tags")
    if isinstance(tags, str):
        try:
            tags = json.loads(tags) if tags.strip() else []
        except ValueError:
            tags = [t for t in (s.strip() for s in tags.split(",")) if t]
    out["tags"] = tags if isinstance(tags, list) else []
    for numeric in ("file_size", "duration", "year", "downloads"):
        if numeric in out:
            try:
                out[numeric] = int(out[numeric] or 0)
            except (TypeError, ValueError):
                out[numeric] = 0
    return out


def _terms(query: str) -> list[str]:
    return [term for term in (query or "").lower().split() if term][:6]


class Store(Protocol):
    backend: str

    async def connect(self) -> None: ...
    async def close(self) -> None: ...
    async def search_files(
        self,
        query: str,
        *,
        kind: str | None = None,
        order: str = "recent",
        limit: int = 30,
        offset: int = 0,
    ) -> list[dict[str, Any]]: ...
    async def count_files(self, query: str, *, kind: str | None = None) -> int: ...
    async def get_file(self, file_unique_id: str) -> dict[str, Any] | None: ...
    async def stats(self) -> dict[str, Any]: ...
    async def shelves(self, limit: int) -> dict[str, Any]: ...

    # stream links (shared with the bot - the bot's schema) -------------- #
    async def ensure_stream_link(self, file_unique_id: str) -> str: ...

    # app-owned: bookmarks ------------------------------------------------ #
    async def list_bookmarks(self, device_id: str) -> list[dict[str, Any]]: ...
    async def upsert_bookmark(
        self, device_id: str, file_unique_id: str, position_ms: int, note: str = ""
    ) -> dict[str, Any]: ...
    async def delete_bookmark(self, device_id: str, file_unique_id: str) -> bool: ...

    # app-owned: cover cache --------------------------------------------- #
    async def get_cover_cache(self, key: str) -> str | None: ...
    async def get_cover_caches(self, keys: list[str]) -> dict[str, str]: ...
    async def set_cover_cache(self, key: str, url: str) -> None: ...


# --------------------------------------------------------------------------- #
#  MongoDB
# --------------------------------------------------------------------------- #
SORT_SPECS: dict[str, list[tuple[str, int]]] = {
    "recent": [("created_at", -1)],
    "popular": [("downloads", -1), ("created_at", -1)],
    "title": [("title", 1)],
    "author": [("author", 1)],
    "largest": [("file_size", -1)],
    "smallest": [("file_size", 1)],
}


class MongoStore:
    backend = "mongodb"

    def __init__(self, uri: str, *, database: str = "audiobook_vault") -> None:
        self.uri = uri
        self.database_name = database
        self._client: Any = None
        self._db: Any = None
        self.latency_ms = 0.0

    @property
    def db(self) -> Any:
        if self._db is None:
            raise RuntimeError("connect() must be awaited first")
        return self._db

    async def connect(self) -> None:
        if self._db is not None:
            return
        import time

        from pymongo import AsyncMongoClient

        # small pool - this is a companion service, not the bot
        self._client = AsyncMongoClient(
            self.uri,
            serverSelectionTimeoutMS=8000,
            maxPoolSize=5,
            minPoolSize=0,
            heartbeatFrequencyMS=30000,
        )
        started = time.perf_counter()
        await self._client.admin.command("ping")
        self.latency_ms = (time.perf_counter() - started) * 1000
        self._db = self._client[self.database_name]
        await self._ensure_indexes()

    async def _ensure_indexes(self) -> None:
        files = self.db["files"]
        await files.create_index([("created_at", -1)])
        await files.create_index([("downloads", -1), ("created_at", -1)])
        await files.create_index([("kind", 1)])
        await self.db["app_bookmarks"].create_index([("device_id", 1), ("updated_at", -1)])
        await self.db["stream_links"].create_index([("created_at", 1)])

    async def close(self) -> None:
        if self._client is not None:
            # async pymongo: close() is a coroutine
            await self._client.close()
            self._client = None
            self._db = None

    # -- files ------------------------------------------------------------ #
    def _match_filter(self, kind: str | None) -> dict[str, Any]:
        return {"kind": kind} if kind else {}

    def _terms_query(self, terms: list[str]) -> dict[str, Any]:
        """Query-level filter for search terms.

        Deliberately query operators (``$or``/``$regex``) - the
        ``$regexMatch`` aggregation expression used before was removed in
        MongoDB 8.0, which broke search on modern clusters.
        """
        return {
            "$or": [
                {"search_blob": {"$regex": re.escape(term), "$options": "i"}}
                for term in terms
            ]
        }

    def _score_doc(self, doc: dict[str, Any], terms: list[str]) -> int:
        """Relevance score: title hit > author hit > catalog hit, per term."""
        title = str(doc.get("title") or "").lower()
        author = str(doc.get("author") or "").lower()
        blob = str(doc.get("search_blob") or "").lower()
        score = 0
        for term in terms:
            pattern = re.escape(term.lower())
            if re.search(pattern, title):
                score += 3
            if re.search(pattern, author):
                score += 2
            if re.search(pattern, blob):
                score += 1
        return score

    async def search_files(
        self,
        query: str,
        *,
        kind: str | None = None,
        order: str = "recent",
        limit: int = 30,
        offset: int = 0,
    ) -> list[dict[str, Any]]:
        terms = _terms(query)
        base = self._match_filter(kind)
        if terms:
            # Filter in the DB, rank in Python: the match is a plain query
            # (every Mongo version), the score is the title/author/catalog
            # weighting from _score_doc.  24k docs is small enough.
            cursor = self.db["files"].find({**base, **self._terms_query(terms)})
            matched: list[dict[str, Any]] = [doc async for doc in cursor]
            sort_spec = SORT_SPECS.get(order, SORT_SPECS["recent"])

            def _cmp(a: tuple[int, dict], b: tuple[int, dict]) -> int:
                if a[0] != b[0]:
                    return -1 if a[0] > b[0] else 1
                for field_name, direction in sort_spec:
                    va, vb = a[1].get(field_name), b[1].get(field_name)
                    va = "" if va is None else va
                    vb = "" if vb is None else vb
                    if va == vb:
                        continue
                    result = -1 if va < vb else 1
                    return result if direction == 1 else -result
                return 0

            scored = [((self._score_doc(doc, terms), doc)) for doc in matched]
            scored.sort(key=functools.cmp_to_key(_cmp))
            docs = [doc for _, doc in scored[max(0, offset) : max(0, offset) + max(1, limit)]]
        else:
            pipeline = [
                {"$match": base},
                {"$sort": dict(SORT_SPECS.get(order, SORT_SPECS["recent"]))},
                {"$skip": max(0, offset)},
                {"$limit": max(1, limit)},
            ]
            cursor = await self.db["files"].aggregate(pipeline)
            docs = [doc async for doc in cursor]
        return [clean_file(doc) for doc in docs]

    async def count_files(self, query: str, *, kind: str | None = None) -> int:
        terms = _terms(query)
        match = self._match_filter(kind)
        if terms:
            match = {**match, **self._terms_query(terms)}
        return int(await self.db["files"].count_documents(match))

    async def get_file(self, file_unique_id: str) -> dict[str, Any] | None:
        key = str(file_unique_id or "")
        doc = await self.db["files"].find_one({"_id": key})
        if doc is None:
            try:
                from bson import ObjectId

                if ObjectId.is_valid(key):
                    doc = await self.db["files"].find_one({"_id": ObjectId(key)})
            except ImportError:  # pragma: no cover
                pass
        return clean_file(doc)

    async def stats(self) -> dict[str, Any]:
        total = await self.db["files"].count_documents({})
        kinds: dict[str, int] = {}
        cursor = await self.db["files"].aggregate([{"$group": {"_id": "$kind", "n": {"$sum": 1}}}])
        async for row in cursor:
            kinds[str(row.get("_id") or "other")] = int(row.get("n") or 0)
        downloads = await self.db["files"].aggregate(
            [{"$group": {"_id": None, "n": {"$sum": "$downloads"}}}]
        )
        total_downloads = 0
        async for row in downloads:
            total_downloads = int(row.get("n") or 0)
        return {
            "files": int(total),
            "kinds": kinds,
            "downloads": total_downloads,
            "db_latency_ms": round(self.latency_ms, 1),
            "backend": self.backend,
        }

    async def shelves(self, limit: int) -> dict[str, Any]:
        """Home-page feeds: top series ("shelves"), authors, and genres (tags)."""

        def _rows(rows: list[dict[str, Any]]) -> list[dict[str, Any]]:
            return [
                {"name": str(r["_id"]), "count": int(r.get("n") or 0)}
                for r in rows
                if r.get("_id") not in (None, "")
            ]

        # NOTE: async pymongo's aggregate() is a coroutine - it must be
        # awaited before async-for (unlike find(), which returns the cursor).
        series_rows: list[dict[str, Any]] = []
        cursor = await self.db["files"].aggregate(
            [
                {"$match": {"series": {"$nin": ["", None]}}},
                {"$group": {"_id": "$series", "n": {"$sum": 1}, "newest": {"$max": "$created_at"}}},
                {"$sort": {"n": -1, "newest": -1}},
                {"$limit": limit},
            ]
        )
        async for r in cursor:
            series_rows.append(r)

        author_rows: list[dict[str, Any]] = []
        cursor = await self.db["files"].aggregate(
            [
                {"$match": {"author": {"$nin": ["", None]}}},
                {"$group": {"_id": "$author", "n": {"$sum": 1}}},
                {"$sort": {"n": -1}},
                {"$limit": limit},
            ]
        )
        async for r in cursor:
            author_rows.append(r)

        # The bot stores tags as a JSON *string* in Mongo (same schema as its
        # SQLite), so $unwind would crash - count in Python, like the SQLite
        # path does.  Projecting 24k short strings is trivial.
        genre_counts: dict[str, int] = {}
        cursor = self.db["files"].find(
            {"tags": {"$nin": ["", None]}}, {"tags": 1}
        )
        async for doc in cursor:
            tags = clean_file({"tags": doc.get("tags")}).get("tags") or []
            for tag in tags:
                name = str(tag).strip().lower()
                if name and name not in KIND_LABEL_TAGS:
                    genre_counts[name] = genre_counts.get(name, 0) + 1
        genre_rows = sorted(
            ({"name": k, "count": v} for k, v in genre_counts.items()),
            key=lambda r: r["count"],
            reverse=True,
        )[:limit]

        return {
            "series": _rows(series_rows),
            "authors": _rows(author_rows),
            "genres": genre_rows,
        }

    # -- stream links (bot schema) ---------------------------------------- #
    async def ensure_stream_link(self, file_unique_id: str) -> str:
        stamp = now_iso()
        await self.db["stream_links"].update_one(
            {"_id": file_unique_id}, {"$set": {"created_at": stamp}}, upsert=True
        )
        return stamp

    # -- bookmarks ---------------------------------------------------------- #
    async def list_bookmarks(self, device_id: str) -> list[dict[str, Any]]:
        cursor = (
            self.db["app_bookmarks"]
            .find({"device_id": device_id})
            .sort("updated_at", -1)
            .limit(500)
        )
        docs: list[dict[str, Any]] = []
        async for doc in cursor:
            doc.pop("_id", None)
            docs.append(doc)
        return docs

    async def upsert_bookmark(
        self, device_id: str, file_unique_id: str, position_ms: int, note: str = ""
    ) -> dict[str, Any]:
        stamp = now_iso()
        key = f"{device_id}|{file_unique_id}"
        await self.db["app_bookmarks"].update_one(
            {"_id": key},
            {
                "$set": {
                    "device_id": device_id,
                    "file_unique_id": file_unique_id,
                    "position_ms": int(position_ms),
                    "note": str(note or ""),
                    "updated_at": stamp,
                },
                "$setOnInsert": {"created_at": stamp},
            },
            upsert=True,
        )
        doc = await self.db["app_bookmarks"].find_one({"_id": key})
        if doc is not None:
            doc.pop("_id", None)
        return doc or {}

    async def delete_bookmark(self, device_id: str, file_unique_id: str) -> bool:
        result = await self.db["app_bookmarks"].delete_one(
            {"_id": f"{device_id}|{file_unique_id}"}
        )
        return int(getattr(result, "deleted_count", 0) or 0) > 0

    # -- cover cache --------------------------------------------------------- #
    async def get_cover_cache(self, key: str) -> str | None:
        doc = await self.db["app_covers"].find_one({"_id": key})
        if doc is None:
            return None
        if not _cover_fresh(doc.get("cached_at")):
            return None
        url = str(doc.get("url") or "")
        return url or None

    async def get_cover_caches(self, keys: list[str]) -> dict[str, str]:
        """Batch read - one query for a whole page (avoids N round-trips)."""
        clean = [k for k in dict.fromkeys(keys) if k]
        if not clean:
            return {}
        out: dict[str, str] = {}
        cursor = self.db["app_covers"].find({"_id": {"$in": clean}})
        async for doc in cursor:
            if not _cover_fresh(doc.get("cached_at")):
                continue
            url = str(doc.get("url") or "")
            if url:
                out[str(doc.get("_id"))] = url
        return out

    async def set_cover_cache(self, key: str, url: str) -> None:
        await self.db["app_covers"].update_one(
            {"_id": key}, {"$set": {"url": url, "cached_at": now_iso()}}, upsert=True
        )


# --------------------------------------------------------------------------- #
#  SQLite (the bot's local .sqlite3 file)
# --------------------------------------------------------------------------- #
SORT_SQL = {
    "recent": "created_at DESC",
    "popular": "downloads DESC, created_at DESC",
    "title": "LOWER(COALESCE(title, '')) ASC",
    "author": "LOWER(COALESCE(author, '')) ASC",
    "largest": "file_size DESC",
    "smallest": "file_size ASC",
}

BOOKMARKS_DDL = """
CREATE TABLE IF NOT EXISTS app_bookmarks (
    device_id      TEXT NOT NULL,
    file_unique_id TEXT NOT NULL,
    position_ms    INTEGER DEFAULT 0,
    note           TEXT DEFAULT '',
    created_at     TEXT,
    updated_at     TEXT,
    PRIMARY KEY (device_id, file_unique_id)
);
"""

COVERS_DDL = """
CREATE TABLE IF NOT EXISTS app_covers (
    key        TEXT PRIMARY KEY,
    url        TEXT NOT NULL,
    cached_at  TEXT NOT NULL
);
"""


class SqliteStore:
    backend = "sqlite"

    def __init__(self, path: str) -> None:
        self.path = path
        self._db: Any = None

    async def connect(self) -> None:
        if self._db is not None:
            return
        import os

        import aiosqlite

        if self.path != ":memory:":
            os.makedirs(os.path.dirname(os.path.abspath(self.path)), exist_ok=True)
        self._db = await aiosqlite.connect(self.path)
        self._db.row_factory = aiosqlite.Row
        await self._db.execute("PRAGMA busy_timeout = 5000")
        # additive tables only - the bot's schema is untouched
        await self._db.execute(BOOKMARKS_DDL)
        await self._db.execute(COVERS_DDL)
        await self._db.commit()

    async def close(self) -> None:
        if self._db is not None:
            await self._db.close()
            self._db = None

    async def _rows(self, sql: str, params: tuple = ()) -> list[dict[str, Any]]:
        cursor = await self._db.execute(sql, params)
        rows = await cursor.fetchall()
        await cursor.close()
        return [clean_file(dict(row)) for row in rows]

    async def search_files(
        self,
        query: str,
        *,
        kind: str | None = None,
        order: str = "recent",
        limit: int = 30,
        offset: int = 0,
    ) -> list[dict[str, Any]]:
        terms = _terms(query)
        clauses: list[str] = []
        params: list[Any] = []
        if kind:
            clauses.append("kind = ?")
            params.append(kind)
        if terms:
            clauses.extend(["search_blob LIKE ?"] * len(terms))
            params.extend([f"%{t}%" for t in terms])
        sql = "SELECT * FROM files"
        if clauses:
            sql += " WHERE " + " AND ".join(clauses)
        if terms:
            # same ranking as the bot: title = 3, author = 2, blob = 1
            score = " + ".join(
                "(CASE WHEN LOWER(COALESCE(title,'')) LIKE ? THEN 3 ELSE 0 END"
                " + CASE WHEN LOWER(COALESCE(author,'')) LIKE ? THEN 2 ELSE 0 END"
                " + CASE WHEN search_blob LIKE ? THEN 1 ELSE 0 END)"
                for _ in terms
            )
            sql += f" ORDER BY {score} DESC, {SORT_SQL.get(order, 'created_at DESC')}"
            params.extend(p for t in terms for p in (f"%{t}%", f"%{t}%", f"%{t}%"))
        else:
            sql += f" ORDER BY {SORT_SQL.get(order, 'created_at DESC')}"
        sql += " LIMIT ? OFFSET ?"
        params.extend([limit, offset])
        return await self._rows(sql, tuple(params))

    async def count_files(self, query: str, *, kind: str | None = None) -> int:
        terms = _terms(query)
        clauses: list[str] = []
        params: list[Any] = []
        if kind:
            clauses.append("kind = ?")
            params.append(kind)
        if terms:
            clauses.extend(["search_blob LIKE ?"] * len(terms))
            params.extend([f"%{t}%" for t in terms])
        sql = "SELECT COUNT(*) FROM files"
        if clauses:
            sql += " WHERE " + " AND ".join(clauses)
        cursor = await self._db.execute(sql, tuple(params))
        row = await cursor.fetchone()
        await cursor.close()
        return int(row[0]) if row else 0

    async def get_file(self, file_unique_id: str) -> dict[str, Any] | None:
        cursor = await self._db.execute(
            "SELECT * FROM files WHERE file_unique_id = ?", (str(file_unique_id),)
        )
        row = await cursor.fetchone()
        await cursor.close()
        return clean_file(dict(row)) if row is not None else None

    async def stats(self) -> dict[str, Any]:
        cursor = await self._db.execute("SELECT COUNT(*), COALESCE(SUM(downloads), 0) FROM files")
        row = await cursor.fetchone()
        await cursor.close()
        total, downloads = int(row[0]), int(row[1])
        cursor = await self._db.execute("SELECT kind, COUNT(*) FROM files GROUP BY kind")
        kinds_rows = await cursor.fetchall()
        await cursor.close()
        return {
            "files": total,
            "kinds": {str(k) or "other": int(n) for k, n in kinds_rows},
            "downloads": downloads,
            "db_latency_ms": 0.0,
            "backend": self.backend,
        }

    async def shelves(self, limit: int) -> dict[str, Any]:
        """Home-page feeds: top series ("shelves"), authors, and genres (tags)."""
        cursor = await self._db.execute(
            "SELECT series, COUNT(*) n, MAX(created_at) newest FROM files "
            "WHERE COALESCE(series,'') != '' GROUP BY series "
            "ORDER BY n DESC, newest DESC LIMIT ?",
            (limit,),
        )
        series_rows = await cursor.fetchall()
        await cursor.close()

        cursor = await self._db.execute(
            "SELECT author, COUNT(*) n FROM files "
            "WHERE COALESCE(author,'') != '' GROUP BY author "
            "ORDER BY n DESC LIMIT ?",
            (limit,),
        )
        author_rows = await cursor.fetchall()
        await cursor.close()

        # tags arrive as a JSON array string; count them in Python
        cursor = await self._db.execute(
            "SELECT tags FROM files WHERE COALESCE(tags,'') != ''"
        )
        tag_rows = await cursor.fetchall()
        await cursor.close()
        genre_counts: dict[str, int] = {}
        for (raw,) in tag_rows:
            tags = clean_file({"tags": str(raw)}).get("tags") or []
            for tag in tags:
                name = str(tag).strip().lower()
                if name and name not in KIND_LABEL_TAGS:
                    genre_counts[name] = genre_counts.get(name, 0) + 1
        genre_rows = sorted(
            ({"name": k, "count": v} for k, v in genre_counts.items()),
            key=lambda r: r["count"],
            reverse=True,
        )[:limit]

        return {
            "series": [
                {"name": str(s), "count": int(n)} for s, n, _ in series_rows if s
            ],
            "authors": [{"name": str(a), "count": int(n)} for a, n in author_rows if a],
            "genres": genre_rows,
        }

    # -- stream links (bot schema) ---------------------------------------- #
    async def ensure_stream_link(self, file_unique_id: str) -> str:
        stamp = now_iso()
        await self._db.execute(
            """INSERT INTO stream_links (file_unique_id, created_at) VALUES (?, ?)
               ON CONFLICT(file_unique_id) DO UPDATE SET created_at = excluded.created_at""",
            (str(file_unique_id), stamp),
        )
        await self._db.commit()
        return stamp

    # -- bookmarks ---------------------------------------------------------- #
    async def list_bookmarks(self, device_id: str) -> list[dict[str, Any]]:
        cursor = await self._db.execute(
            "SELECT * FROM app_bookmarks WHERE device_id = ? ORDER BY updated_at DESC LIMIT 500",
            (device_id,),
        )
        rows = await cursor.fetchall()
        await cursor.close()
        return [dict(row) for row in rows]

    async def upsert_bookmark(
        self, device_id: str, file_unique_id: str, position_ms: int, note: str = ""
    ) -> dict[str, Any]:
        stamp = now_iso()
        await self._db.execute(
            """INSERT INTO app_bookmarks
                 (device_id, file_unique_id, position_ms, note, created_at, updated_at)
               VALUES (?, ?, ?, ?, ?, ?)
               ON CONFLICT(device_id, file_unique_id)
               DO UPDATE SET position_ms = excluded.position_ms,
                             note = excluded.note,
                             updated_at = excluded.updated_at""",
            (device_id, str(file_unique_id), int(position_ms), str(note or ""), stamp, stamp),
        )
        await self._db.commit()
        cursor = await self._db.execute(
            "SELECT * FROM app_bookmarks WHERE device_id = ? AND file_unique_id = ?",
            (device_id, str(file_unique_id)),
        )
        row = await cursor.fetchone()
        await cursor.close()
        return dict(row) if row is not None else {}

    async def delete_bookmark(self, device_id: str, file_unique_id: str) -> bool:
        cursor = await self._db.execute(
            "DELETE FROM app_bookmarks WHERE device_id = ? AND file_unique_id = ?",
            (device_id, str(file_unique_id)),
        )
        await self._db.commit()
        return int(cursor.rowcount or 0) > 0

    # -- cover cache --------------------------------------------------------- #
    async def get_cover_cache(self, key: str) -> str | None:
        cursor = await self._db.execute(
            "SELECT url, cached_at FROM app_covers WHERE key = ?", (key,)
        )
        row = await cursor.fetchone()
        await cursor.close()
        if row is None or not _cover_fresh(row["cached_at"]):
            return None
        return str(row["url"] or "") or None

    async def get_cover_caches(self, keys: list[str]) -> dict[str, str]:
        """Batch read - one query for a whole page (avoids N round-trips)."""
        clean = [k for k in dict.fromkeys(keys) if k]
        if not clean:
            return {}
        ph = ",".join("?" for _ in clean)
        cursor = await self._db.execute(
            f"SELECT key, url, cached_at FROM app_covers WHERE key IN ({ph})", clean
        )
        rows = await cursor.fetchall()
        await cursor.close()
        out: dict[str, str] = {}
        for row in rows:
            if not _cover_fresh(row["cached_at"]):
                continue
            url = str(row["url"] or "")
            if url:
                out[str(row["key"])] = url
        return out

    async def set_cover_cache(self, key: str, url: str) -> None:
        await self._db.execute(
            """INSERT INTO app_covers (key, url, cached_at) VALUES (?, ?, ?)
               ON CONFLICT(key) DO UPDATE SET url = excluded.url, cached_at = excluded.cached_at""",
            (key, url, now_iso()),
        )
        await self._db.commit()


def make_store(settings: Any) -> MongoStore | SqliteStore:
    """The right engine for the configured DATABASE_URL (mirrors the bot)."""
    if settings.backend == "mongodb":
        return MongoStore(settings.database_url, database=settings.database_name)
    return SqliteStore(settings.sqlite_db_path)
