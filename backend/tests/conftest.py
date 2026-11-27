"""Backend API tests.

They run the FULL FastAPI app against a real SQLite file with the bot's
exact ``files`` schema (plus sample audiobooks), so the query/ranking code
is exercised end-to-end.  Cover lookups are pinned offline; the Mongo store
gets the same queries translated by the bot itself in production.
"""
from __future__ import annotations

import asyncio
import json

import aiosqlite
import pytest
import pytest_asyncio

from app import covers
from app.main import app

SAMPLES = [
    {
        "file_unique_id": "AgAIf1",
        "file_id": "BAIf1",
        "kind": "audio",
        "title": "The Silent Patient",
        "author": "Alex Michaelides",
        "narrator": "",
        "series": "",
        "series_index": "",
        "file_name": "The Silent Patient (Alex Michaelides) [128kbps].m4b",
        "mime_type": "audio/mp4",
        "file_size": 2_500_000_000,
        "duration": 70_000,
        "language": "en",
        "year": 2019,
        "tags": json.dumps(["audiobook", "thriller"]),
        "description": "A famous artist's wife shoots him.",
        "thumbnail_file_id": "",
        "source_chat_id": "-1004346932544",
        "source_chat_title": "Audiobook Backup",
        "source_message_id": 10,
        "downloads": 42,
        "search_blob": "the silent patient alex michaelides audiobook thriller a famous artist's wife shoots him",
        "created_at": "2026-09-01T10:00:00+00:00",
        "updated_at": "2026-09-01T10:00:00+00:00",
    },
    {
        "file_unique_id": "AgAIf2",
        "file_id": "BAIf2",
        "kind": "audio",
        "title": "The Alchemist",
        "author": "Paulo Coelho",
        "narrator": "The Author",
        "series": "",
        "series_index": "",
        "file_name": "The Alchemist.m4b",
        "mime_type": "audio/mp4",
        "file_size": 380_000_000,
        "duration": 15_000,
        "language": "en",
        "year": 1988,
        "tags": json.dumps(["audiobook", "fiction"]),
        "description": "A shepherd travels to the Egyptian pyramids.",
        "thumbnail_file_id": "AQADthumb2",
        "source_chat_id": "-1004346932544",
        "source_chat_title": "Audiobook Backup",
        "source_message_id": 11,
        "downloads": 7,
        "search_blob": "the alchemist paulo coelho the author audiobook fiction a shepherd travels to the egyptian pyramids",
        "created_at": "2026-10-01T10:00:00+00:00",
        "updated_at": "2026-10-01T10:00:00+00:00",
    },
    {
        "file_unique_id": "AgAIf3",
        "file_id": "BAIf3",
        "kind": "audio",
        "title": "Dune",
        "author": "Frank Herbert",
        "narrator": "Scott Brick",
        "series": "Dune Chronicles",
        "series_index": "1",
        "file_name": "Dune (Book 1).mp3",
        "mime_type": "audio/mpeg",
        "file_size": 4_800_000_000,
        "duration": 220_000,
        "language": "en",
        "year": 1965,
        "tags": json.dumps(["audiobook", "scifi"]),
        "description": "The spice must flow.",
        "thumbnail_file_id": "",
        "source_chat_id": "-1004346932544",
        "source_chat_title": "Audiobook Backup",
        "source_message_id": 12,
        "downloads": 130,
        "search_blob": "dune frank herbert scott brick dune chronicles 1 audiobook scifi the spice must flow",
        "created_at": "2026-08-01T10:00:00+00:00",
        "updated_at": "2026-08-01T10:00:00+00:00",
    },
    {
        "file_unique_id": "AgAIf4",
        "file_id": "BAIf4",
        "kind": "ebook",
        "title": "Atomic Habits",
        "author": "James Clear",
        "narrator": "",
        "series": "",
        "series_index": "",
        "file_name": "Atomic Habits.epub",
        "mime_type": "application/epub+zip",
        "file_size": 1_500_000,
        "duration": 0,
        "language": "en",
        "year": 2018,
        "tags": json.dumps(["ebook", "self-help"]),
        "description": "Tiny changes, remarkable results.",
        "thumbnail_file_id": "",
        "source_chat_id": "-1004346932544",
        "source_chat_title": "Audiobook Backup",
        "source_message_id": 13,
        "downloads": 55,
        "search_blob": "atomic habits james clear ebook self-help tiny changes remarkable results",
        "created_at": "2026-10-15T10:00:00+00:00",
        "updated_at": "2026-10-15T10:00:00+00:00",
    },
]

FILES_DDL = """
CREATE TABLE IF NOT EXISTS files (
    file_unique_id   TEXT PRIMARY KEY,
    file_id          TEXT NOT NULL,
    kind             TEXT DEFAULT 'other',
    title            TEXT,
    author           TEXT,
    narrator         TEXT,
    series           TEXT,
    series_index     TEXT,
    file_name        TEXT,
    mime_type        TEXT,
    file_size        INTEGER DEFAULT 0,
    duration         INTEGER DEFAULT 0,
    language         TEXT,
    year             INTEGER,
    tags             TEXT,
    description      TEXT,
    thumbnail_file_id TEXT,
    source_chat_id   TEXT,
    source_chat_title TEXT,
    source_username  TEXT,
    source_message_id INTEGER,
    source_link      TEXT,
    source_aliases   TEXT,
    uploader_id      INTEGER,
    uploader_name    TEXT,
    cache_chat_id    TEXT,
    cache_message_id INTEGER,
    downloads        INTEGER DEFAULT 0,
    search_blob      TEXT,
    created_at       TEXT,
    updated_at       TEXT
);
CREATE TABLE IF NOT EXISTS stream_links (
    file_unique_id TEXT PRIMARY KEY,
    created_at     TEXT NOT NULL
);
"""


@pytest.fixture(scope="session")
def event_loop():
    loop = asyncio.new_event_loop()
    yield loop
    loop.close()


@pytest_asyncio.fixture
async def client(tmp_path, monkeypatch):
    db_path = str(tmp_path / "vault.sqlite3")
    async with aiosqlite.connect(db_path) as raw:
        await raw.executescript(FILES_DDL)
        for sample in SAMPLES:
            keys = ",".join(sample.keys())
            marks = ",".join("?" * len(sample))
            await raw.execute(
                f"INSERT INTO files ({keys}) VALUES ({marks})", tuple(sample.values())
            )
        await raw.commit()

    monkeypatch.setenv("SQLITE_DB_PATH", db_path)
    monkeypatch.setenv("DATABASE_URL", "")
    monkeypatch.setenv("BOT_BASE_URL", "https://vault-bot.example.com")
    monkeypatch.setenv("BOT_TOKEN", "")

    # covers: never touch the network in tests (the cache still works)
    async def fake_cover(store, record, *, bot_token=""):
        key = str(record.get("file_unique_id") or "")
        cached = await store.get_cover_cache(key)
        if cached == covers.NEGATIVE:
            return None
        if cached:
            return cached
        if key == "AgAIf2":
            return "https://example.com/cover/alchemist.jpg"
        return None

    monkeypatch.setattr(covers, "resolve_cover", fake_cover)

    from app.config import load_settings
    from app.db import make_store

    settings = load_settings()
    store = make_store(settings)
    await store.connect()

    app.state.settings = settings
    app.state.store = store

    from httpx import ASGITransport, AsyncClient

    transport = ASGITransport(app=app)
    async with AsyncClient(transport=transport, base_url="http://test") as ac:
        yield ac
    await store.close()
