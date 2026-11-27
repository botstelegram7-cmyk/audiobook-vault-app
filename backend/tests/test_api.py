"""End-to-end API tests (SQLite engine, bot schema, offline covers)."""
from __future__ import annotations

import pytest

DEVICE = "test-device-001"


async def test_healthz_reports_the_catalog(client) -> None:
    response = await client.get("/healthz")
    assert response.status_code == 200
    body = response.json()
    assert body["status"] == "ok"
    assert body["db"] == "sqlite"
    assert body["files"] == 4
    assert body["kinds"].get("audio") == 3
    assert body["kinds"].get("ebook") == 1


async def test_browse_returns_all_files_newest_first(client) -> None:
    response = await client.get("/api/v1/files")
    assert response.status_code == 200
    body = response.json()
    assert body["total"] == 4
    titles = [f["title"] for f in body["files"]]
    assert titles[0] == "Atomic Habits"  # newest created_at
    assert len(body["files"]) == 4
    # every card has what the app needs
    first = body["files"][0]
    for key in ("file_unique_id", "title", "author", "file_size", "duration",
                "tags", "streamable", "cover_url", "stream_url"):
        assert key in first


async def test_browse_pagination_and_kind_filter(client) -> None:
    page = await client.get("/api/v1/files", params={"limit": 2, "offset": 2})
    assert page.json()["total"] == 4
    assert len(page.json()["files"]) == 2

    audio = await client.get("/api/v1/files", params={"kind": "audio"})
    assert audio.json()["total"] == 3

    ebooks = await client.get("/api/v1/files", params={"kind": "ebook"})
    assert ebooks.json()["total"] == 1
    assert ebooks.json()["files"][0]["title"] == "Atomic Habits"


async def test_search_ranks_title_hits_first(client) -> None:
    # "alchemist" appears in the title of exactly one book - it must win
    response = await client.get("/api/v1/search", params={"q": "the alchemist"})
    body = response.json()
    assert body["files"][0]["title"] == "The Alchemist"
    assert body["total"] >= 1


async def test_search_partial_and_multi_word(client) -> None:
    # every word must match (bot semantics) - a stray word kills the match
    hit = await client.get("/api/v1/search", params={"q": "silent patient"})
    assert hit.json()["files"][0]["title"] == "The Silent Patient"

    partial = await client.get("/api/v1/search", params={"q": "emist"})  # alCHEMist
    assert any(f["title"] == "The Alchemist" for f in partial.json()["files"])

    miss = await client.get("/api/v1/search", params={"q": "nonexistent zzzz"})
    assert miss.json()["total"] == 0


async def test_search_kind_filter(client) -> None:
    response = await client.get("/api/v1/files", params={"q": "habits", "kind": "audio"})
    assert response.json()["total"] == 0
    response = await client.get("/api/v1/files", params={"q": "habits", "kind": "ebook"})
    assert response.json()["total"] == 1


async def test_file_detail_mints_a_stream_link(client) -> None:
    response = await client.get("/api/v1/files/AgAIf2")
    assert response.status_code == 200
    body = response.json()
    assert body["title"] == "The Alchemist"
    assert body["author"] == "Paulo Coelho"
    assert body["streamable"] is True
    assert body["stream_url"] == "https://vault-bot.example.com/stream?id=AgAIf2"
    assert body["cover_url"] == "https://example.com/cover/alchemist.jpg"
    assert body["resume_position_ms"] == 0

    # the stream link was minted in the bot's own collection
    from app.main import app as fastapi_app

    store = fastapi_app.state.store
    link = await store._db.execute(
        "SELECT created_at FROM stream_links WHERE file_unique_id = 'AgAIf2'"
    )
    row = await link.fetchone()
    assert row is not None and row[0]

    # the ebook is not streamable
    ebook = await client.get("/api/v1/files/AgAIf4")
    assert ebook.json()["streamable"] is False
    assert ebook.json()["stream_url"] == ""


async def test_file_detail_unknown_id_404(client) -> None:
    response = await client.get("/api/v1/files/AgAIfNope")
    assert response.status_code == 404


async def test_bookmark_roundtrip_and_device_scoping(client) -> None:
    save = await client.put(
        "/api/v1/bookmarks/AgAIf1",
        json={"position_ms": 123_456, "note": "before the reveal"},
        headers={"X-Device-Id": DEVICE},
    )
    assert save.status_code == 200
    assert save.json()["bookmark"]["position_ms"] == 123_456

    listed = await client.get("/api/v1/bookmarks", headers={"X-Device-Id": DEVICE})
    marks = listed.json()["bookmarks"]
    assert len(marks) == 1
    assert marks[0]["file_unique_id"] == "AgAIf1"
    assert marks[0]["title"] == "The Silent Patient"
    assert marks[0]["position_ms"] == 123_456

    # another device sees an empty list
    other = await client.get(
        "/api/v1/bookmarks", headers={"X-Device-Id": "some-other-device"}
    )
    assert other.json()["bookmarks"] == []

    # updating moves the position, not the row
    again = await client.put(
        "/api/v1/bookmarks/AgAIf1",
        json={"position_ms": 999_999},
        headers={"X-Device-Id": DEVICE},
    )
    assert again.json()["bookmark"]["position_ms"] == 999_999
    listed = await client.get("/api/v1/bookmarks", headers={"X-Device-Id": DEVICE})
    assert len(listed.json()["bookmarks"]) == 1

    # delete
    deleted = await client.delete(
        "/api/v1/bookmarks/AgAIf1", headers={"X-Device-Id": DEVICE}
    )
    assert deleted.json()["deleted"] is True
    listed = await client.get("/api/v1/bookmarks", headers={"X-Device-Id": DEVICE})
    assert listed.json()["bookmarks"] == []


async def test_bookmark_requires_device_id(client) -> None:
    response = await client.get("/api/v1/bookmarks")
    assert response.status_code == 400


async def test_resume_position_surfaces_in_detail(client) -> None:
    await client.put(
        "/api/v1/bookmarks/AgAIf3",
        json={"position_ms": 55_000},
        headers={"X-Device-Id": DEVICE},
    )
    detail = await client.get(
        "/api/v1/files/AgAIf3", headers={"X-Device-Id": DEVICE}
    )
    assert detail.json()["resume_position_ms"] == 55_000
    # without the device header there is no resume position
    anon = await client.get("/api/v1/files/AgAIf3")
    assert anon.json()["resume_position_ms"] == 0


async def test_cover_cache_is_used(client) -> None:
    from app.main import app as fastapi_app

    store = fastapi_app.state.store
    await store.set_cover_cache("AgAIf1", "https://example.com/cached.jpg")
    response = await client.get("/api/v1/files")
    row = next(f for f in response.json()["files"] if f["file_unique_id"] == "AgAIf1")
    assert row["cover_url"] == "https://example.com/cached.jpg"
