"""End-to-end API tests (SQLite engine, bot schema, offline covers)."""
from __future__ import annotations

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
    # the app only ever gets THIS service's /stream - never the bot's url
    assert body["stream_url"] == "http://test/stream?id=AgAIf2"
    # cold cache: the detail must NOT block on cover resolution - the app
    # falls back to /files/{id}/cover (covered by test_file_cover_endpoint)
    assert body["cover_url"] is None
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


async def test_file_cover_endpoint_redirects_or_404s(client) -> None:
    # AgAIf2 ("The Alchemist") resolves to a cover via the (faked) chain
    response = await client.get("/api/v1/files/AgAIf2/cover")
    assert response.status_code == 302
    assert response.headers["location"] == "https://example.com/cover/alchemist.jpg"

    # a file with no cover anywhere -> 404 (client shows a placeholder)
    missing = await client.get("/api/v1/files/AgAIf4/cover")
    assert missing.status_code == 404

    # unknown file -> 404 as well
    unknown = await client.get("/api/v1/files/doesnotexist/cover")
    assert unknown.status_code == 404

    # a cached negative (we looked, none exists) is also a 404
    from app import covers
    from app.main import app as fastapi_app

    store = fastapi_app.state.store
    await store.set_cover_cache("AgAIf4", covers.NEGATIVE)
    negative = await client.get("/api/v1/files/AgAIf4/cover")
    assert negative.status_code == 404


async def test_shelves_returns_series_authors_and_genres(client) -> None:
    response = await client.get("/api/v1/shelves")
    assert response.status_code == 200
    body = response.json()

    # the "Dune Chronicles" series (1 book) is the only series
    assert body["series"] == [{"name": "Dune Chronicles", "count": 1}]

    # every sample has an author; each appears once
    authors = {a["name"] for a in body["authors"]}
    assert authors == {
        "Alex Michaelides",
        "Paulo Coelho",
        "Frank Herbert",
        "James Clear",
    }

    # "audiobook" is a format label, not a genre - it must be filtered out
    genres = {g["name"] for g in body["genres"]}
    assert "audiobook" not in genres
    assert "thriller" in genres
    assert "scifi" in genres
    assert "fiction" in genres
    assert "self-help" in genres


async def test_stream_proxies_the_bot_with_range(client, monkeypatch) -> None:
    """/stream mints the link, then pipes the bot's Range response through."""
    import app.main as main

    requested: dict = {}

    class FakeUpstream:
        status_code = 206
        headers = {
            "content-type": "audio/mp4",
            "content-range": "bytes 0-1023/380000000",
            "accept-ranges": "bytes",
        }

        async def aiter_bytes(self, size):  # noqa: ANN001
            yield b"CHUNK1"
            yield b"CHUNK2"

        async def aclose(self):
            pass

    class FakeClient:
        def __init__(self, *args, **kwargs):
            pass

        def build_request(self, method, url, headers=None):
            requested["method"] = method
            requested["url"] = url
            requested["headers"] = headers or {}
            return ("GET", url)

        async def send(self, request, stream=False):
            assert stream is True
            return FakeUpstream()

        async def aclose(self):
            pass

    monkeypatch.setattr(main.httpx, "AsyncClient", FakeClient)

    response = await client.get(
        "/stream?id=AgAIf2", headers={"range": "bytes=0-1023"}
    )
    assert response.status_code == 206
    assert response.headers["content-range"] == "bytes 0-1023/380000000"
    assert response.headers["content-type"] == "audio/mp4"
    assert response.content == b"CHUNK1CHUNK2"

    # the Range header was forwarded to the bot, and the bot url is used
    assert requested["headers"].get("Range") == "bytes=0-1023"
    assert requested["url"] == "https://vault-bot.example.com/stream?id=AgAIf2"

    # the 24h link was minted for the file
    from app.main import app as fastapi_app

    store = fastapi_app.state.store
    cursor = await store._db.execute(
        "SELECT created_at FROM stream_links WHERE file_unique_id = 'AgAIf2'"
    )
    row = await cursor.fetchone()
    assert row is not None and row[0]


async def test_stream_unknown_id_404(client) -> None:
    response = await client.get("/stream?id=AgAIfNope")
    assert response.status_code == 404


async def test_stream_ebook_rejected(client) -> None:
    response = await client.get("/stream?id=AgAIf4")
    assert response.status_code == 415


async def test_read_unknown_file_404(client) -> None:
    response = await client.get("/api/v1/files/doesnotexist/read")
    assert response.status_code == 404


async def test_read_proxies_bot_and_passes_status(client, monkeypatch) -> None:
    """The read endpoint proxies the bot's /read (EPUB html / pdf bytes),
    passing status + content-type through, and keeps the bot url hidden."""
    import app.main as main
    from httpx import Response

    class _FakeUpstream:
        status_code = 200
        headers = {"content-type": "text/html; charset=utf-8"}

        async def aiter_bytes(self, _n):
            yield b"<!DOCTYPE html><html><body>Chapter 1</body></html>"

        async def aclose(self):
            pass

    class _FakeClient:
        def __init__(self, *a, **k):
            pass

        def build_request(self, method, url, headers=None):
            self._url = url
            return ("GET", url)

        async def send(self, req, stream=False):
            # the app must call the BOT's /read, never expose it to the client
            assert req[1].startswith("https://vault-bot.example.com/read?id=")
            return _FakeUpstream()

        async def aclose(self):
            pass

    monkeypatch.setattr(main.httpx, "AsyncClient", _FakeClient)
    response = await client.get("/api/v1/files/AgAIf4/read?ch=1")
    assert response.status_code == 200
    assert response.headers["content-type"].startswith("text/html")
    assert b"Chapter 1" in response.content
