"""Mongo integration tests.

The production store is Mongo (the bot's own database), where ``tags`` are
stored as a JSON *string* and the async pymongo API is used.  The SQLite
suite in test_api.py exercises the same endpoints but a different driver,
so driver-specific bugs (e.g. a missing ``await`` on ``aggregate()``) only
show up here.

Run with a local MongoDB:

    VAULT_TEST_MONGO=mongodb://127.0.0.1:27017 pytest tests/test_mongo.py
"""
from __future__ import annotations

import os

import pytest
import pytest_asyncio

from app import covers
from app.main import app

from .conftest import SAMPLES

MONGO_URI = os.environ.get("VAULT_TEST_MONGO", "")

pytestmark = pytest.mark.skipif(
    not MONGO_URI,
    reason="VAULT_TEST_MONGO not set (point it at a local MongoDB to run)",
)


@pytest_asyncio.fixture
async def mongo_client(monkeypatch):
    import uuid

    from app.config import load_settings
    from app.db import MongoStore

    # fresh database per run so tests never see each other's data
    db_name = f"vault_test_{uuid.uuid4().hex[:10]}"
    uri = f"{MONGO_URI.rstrip('/')}/{db_name}"
    store = MongoStore(uri, database=db_name)
    await store.connect()

    # the bot keys its Mongo files docs with _id = file_unique_id
    docs = [dict(s, _id=s["file_unique_id"]) for s in SAMPLES]
    await store.db["files"].insert_many(docs)
    # the bot also maintains a unique index on the field itself
    await store.db["files"].create_index("file_unique_id", unique=True)

    monkeypatch.setenv("DATABASE_URL", uri)
    monkeypatch.setenv("DATABASE_NAME", db_name)
    settings = load_settings()

    # covers: never touch the network in tests (the cache still works)
    async def fake_cover(store_, record, *, bot_token=""):
        key = str(record.get("file_unique_id") or "")
        cached = await store_.get_cover_cache(key)
        if cached == covers.NEGATIVE:
            return None
        if cached:
            return cached
        if key == "AgAIf2":
            return "https://example.com/cover/alchemist.jpg"
        return None

    import app.main as main_module

    original = main_module.covers.resolve_cover
    main_module.covers.resolve_cover = fake_cover

    app.state.settings = settings
    app.state.store = store

    from httpx import ASGITransport, AsyncClient

    transport = ASGITransport(app=app)
    async with AsyncClient(transport=transport, base_url="http://test") as ac:
        yield ac, store
    await store.close()
    main_module.covers.resolve_cover = original
    # clean up the scratch database
    from pymongo import AsyncMongoClient

    client = AsyncMongoClient(MONGO_URI, serverSelectionTimeoutMS=5000)
    await client.drop_database(db_name)
    await client.close()


async def test_shelves_with_json_string_tags(mongo_client):
    """The production crash: tags are JSON strings in Mongo.

    series/author aggregations need the awaited async cursor, and genre
    counting must parse the JSON string (an $unwind would crash).
    """
    ac, store = mongo_client
    # direct store call - the layer that crashed in production
    shelves = await store.shelves(12)
    assert {s["name"] for s in shelves["series"]} == {"Dune Chronicles"}
    names = {a["name"]: a["count"] for a in shelves["authors"]}
    assert names.get("Alex Michaelides") == 1
    assert names.get("Paulo Coelho") == 1
    genres = {g["name"] for g in shelves["genres"]}
    assert "thriller" in genres and "scifi" in genres

    # and through the endpoint the app actually calls
    res = await ac.get("/api/v1/shelves", params={"limit": 12})
    assert res.status_code == 200, res.text
    body = res.json()
    assert body["series"] == [{"name": "Dune Chronicles", "count": 1}]
    assert body["authors"] and body["genres"]


async def test_files_endpoints_against_mongo(mongo_client):
    ac, store = mongo_client
    res = await ac.get("/api/v1/files", params={"order": "recent", "limit": 10, "offset": 0})
    assert res.status_code == 200, res.text
    body = res.json()
    assert body["total"] == 4
    titles = [f["title"] for f in body["files"]]
    # newest first
    assert titles[0] == "Atomic Habits"
    # every row carries the app's fields (Gson model compatibility)
    first = body["files"][0]
    for field in (
        "file_unique_id", "title", "author", "narrator", "kind", "file_name",
        "file_size", "duration", "language", "year", "series", "series_index",
        "tags", "description", "downloads", "streamable", "created_at",
        "cover_url", "stream_url",
    ):
        assert field in first, f"missing field {field}"
    # tags came back as a LIST (JSON string parsed by the store)
    assert isinstance(first["tags"], list)

    # search + kind filter
    res = await ac.get("/api/v1/files", params={"q": "dune", "limit": 10})
    assert res.status_code == 200
    assert res.json()["total"] == 1
    res = await ac.get("/api/v1/files", params={"kind": "ebook", "limit": 10})
    assert res.status_code == 200
    assert res.json()["total"] == 1

    # detail
    res = await ac.get("/api/v1/files/AgAIf3", headers={"X-Device-Id": "test-device"})
    assert res.status_code == 200, res.text
    assert res.json()["title"] == "Dune"


async def test_search_ranking_against_mongo(mongo_client):
    """Search must work on MongoDB 8.0 (no $regexMatch) and rank by relevance.

    'dune' hits the Dune title (3 pts) + search_blob (1 pt); 'coelho' hits
    the Alchemist author (2 pts) + search_blob (1 pt).  Dune wins.
    """
    ac, store = mongo_client
    res = await ac.get("/api/v1/files", params={"q": "dune", "limit": 10})
    assert res.status_code == 200, res.text
    body = res.json()
    assert body["total"] >= 1
    assert body["files"][0]["title"] == "Dune"

    res = await ac.get("/api/v1/files", params={"q": "coelho", "limit": 10})
    assert res.status_code == 200, res.text
    assert res.json()["files"][0]["title"] == "The Alchemist"

    # multi-word query: both terms must be found (any-term match)
    res = await ac.get("/api/v1/files", params={"q": "the author", "limit": 10})
    assert res.status_code == 200, res.text
    assert res.json()["total"] >= 1

    # no match at all
    res = await ac.get("/api/v1/files", params={"q": "zzzznotthere", "limit": 10})
    assert res.status_code == 200, res.text
    assert res.json()["total"] == 0


async def test_stats_bookmarks_covers_stream_links_mongo(mongo_client):
    ac, store = mongo_client
    # stats
    res = await ac.get("/api/v1/stats")
    assert res.status_code == 200
    body = res.json()
    assert body["files"] == 4
    assert body["kinds"].get("audio") == 3
    assert body["backend"] == "mongodb"

    # bookmarks CRUD (device-scoped)
    res = await ac.get("/api/v1/bookmarks", headers={"X-Device-Id": "dev-1"})
    assert res.status_code == 200
    assert res.json()["bookmarks"] == []
    res = await ac.put(
        "/api/v1/bookmarks/AgAIf3",
        headers={"X-Device-Id": "dev-1"},
        json={"position_ms": 1234, "note": ""},
    )
    assert res.status_code == 200, res.text
    res = await ac.get("/api/v1/bookmarks", headers={"X-Device-Id": "dev-1"})
    assert len(res.json()["bookmarks"]) == 1
    # a different device sees nothing (scoping works on Mongo too)
    res = await ac.get("/api/v1/bookmarks", headers={"X-Device-Id": "dev-2"})
    assert res.json()["bookmarks"] == []
    res = await ac.delete("/api/v1/bookmarks/AgAIf3", headers={"X-Device-Id": "dev-1"})
    assert res.status_code == 200

    # cover cache
    await store.set_cover_cache("AgAIf2", "https://example.com/cached.jpg")
    assert await store.get_cover_cache("AgAIf2") == "https://example.com/cached.jpg"
    await store.set_cover_cache("AgAIf4", covers.NEGATIVE)
    assert await store.get_cover_cache("AgAIf4") == covers.NEGATIVE

    # stream link minting (bot schema)
    stamp = await store.ensure_stream_link("AgAIf3")
    assert stamp
    link = await store.db["stream_links"].find_one({"_id": "AgAIf3"})
    assert link is not None
    assert link["created_at"] == stamp
