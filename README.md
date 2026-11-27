# Audiobook Vault — Android App + Shared Backend

A private digital library for your audiobook bot. The Android app browses,
searches, downloads, bookmarks and streams **the same catalog the Telegram
bot already has** — because this backend reads the **same database** the bot
uses (MongoDB in production, SQLite locally).

```
┌─────────────┐  REST  ┌──────────────────────┐   same DB    ┌────────────────┐
│  Android    │ ─────▶ │  Vault App API       │ ───────────▶ │  bot's files / │
│  app        │        │  (FastAPI, Docker)   │              │  stream_links  │
│  (this APK) │ ◀───── │                      │  proxies     │  (Mongo/SQLite)│
└─────────────┘  audio │  /stream?id=…        │ ◀─────────── │                │
      │                 └──────────────────────┘              └───────┬────────┘
      │   audio bytes (Range-capable)                                 │
      └──────────────────────────────────┐                            │
                                         ▼                            │
                          ┌──────────────────────────────┐             │
                          │  the Telegram bot (webhook)  │             │
                          │  https://audiobookapp.…/     │◀────────────┘
                          │  /stream?id=… (the real one) │   24h links
                          └──────────────────────────────┘
```

One service for the phone: the app talks to **one base url only** — the
deployment of this repo. Audio requests (`/stream?id=…`) are handled by this
service, which mints the 24-hour link in the bot's `stream_links` collection
and pipes the bot's Range-capable stream through. The bot's own url is a
server-side environment variable; **it never reaches the app and no one
enters it by hand.**

---

## Tokens: you don't need any

A common confusion, answered explicitly:

| Credential | Needed? | Why |
|---|---|---|
| **New bot token** | **No.** | The app never talks to Telegram. It talks to *this* HTTP service. |
| **The existing bot token** (`BOT_TOKEN`) | **No.** | The backend only *reads* the bot's database and writes one thing — the 24h stream link — using the bot's own `stream_links` schema, which the bot itself checks. No Bot API calls, so no token. Set it only if you want Telegram-thumbnail covers pulled through the Bot API. |
| **App/API key** | **No.** | The app identifies the phone with a random device id (`X-Device-Id`) it generates on first launch — no accounts, no keys. |
| **MongoDB / SQLite access** | Yes, but that's not a token — it's the database itself (`DATABASE_URL`), the *same* one the bot already uses. |

So the whole deployment is: **one Docker image + two or three environment
variables, zero tokens.**

### What is `BOT_BASE_URL`?

The **public web address where your Telegram bot is already served** — the
url that hosts the bot's `/stream?id=…` endpoint (the one your stream links
point to today). For you right now:

```
BOT_BASE_URL=https://audiobookapp.onvoroa.com
```

That is your *bot's* VPS url, not this service's url. This service uses it
server-side to fetch the audio bytes. The *app* meanwhile talks to **this
service's own url** (see "Server url" below) — so when your bot moves to a
new domain you only change one environment variable and redeploy.

---

## The Android app

* **Library home** — *Continue Listening*, *Recently Added*, *Your Shelves*
  (series), *Authors*, *Genres*. Cover-first, typography-led, calm.
* **Book detail** — cover, title, author, **narrator**, year, language, tags,
  "About the book", audiobook duration, and the two primary actions:
  **📖 Read** and **🎧 Listen** (two modes of the same book).
* **Player** — book-focused (cover + title + chapter line, not a music
  player): `−15s ▶/⏸ +15s`, playback speed, sleep timer, bookmark, download.
  Lock-screen / notification controls and media buttons work.
* **Saved** — your bookmarks, tap to resume.
* **Downloads** — whole files for offline playback with progress.
* **Offline** — downloaded books play with no internet; if the server is
  unreachable the player falls back to the local file.
* **Skeleton loading** everywhere content is fetched — no spinners, no jumps.

The player streams through the single service url, so seeking (HTTP Range)
works for every file the bot can stream.

### Server url — nobody types anything

The server url is **baked into the APK at build time**
(`DEFAULT_API_BASE` in `android/app/build.gradle.kts`) — currently
`https://audiobookapp.onvoroa.com`. First launch goes straight into your
library; there is no "enter your server" screen.

* Power users can still override it: gear icon → *Server*.
* When your deployment url changes, change that one constant and rebuild —
  the `Build APK` workflow does this automatically for every `v*` tag.

---

## Deploy the backend (Voroa / Render / any Docker host)

### Voroa (what you already have)

1. New deployment → **Use your Dockerfile** → repo
   `SerenaDevX/audiobook-vault-app`, branch `main`.
2. Environment variables:

   | Variable | Example | Required |
   |---|---|---|
   | `DATABASE_URL` | `mongodb+srv://user:pass@cluster/…` | yes in prod *(the bot's Mongo)* |
   | `DATABASE_NAME` | `audiobook_vault` | no (default) |
   | `BOT_BASE_URL` | `https://audiobookapp.onvoroa.com` | yes |
   | `PUBLIC_BASE_URL` | `https://<this-service>.onvoroa.com` | no — derived from Host automatically |
   | `DATA_DIR` | `/data` | no — only used for the SQLite fallback |
   | `PORT` | `8000` | no — set by Voroa/Render |

3. Health check: `GET /healthz`.

> **Note on the clone step:** Voroa clones your repository *publicly* (no
> credentials), so the repo must be publicly visible on GitHub. If a deploy
> fails with `fatal: could not read Username for 'https://github.com'`, the
> repository (or your account's public profile) is currently hidden — see
> GitHub → *Settings → Public profile*, or make the repo private and give
> Voroa a deploy token.

### Render

Same image (`Dockerfile` at the repo root), same env vars, health check path
`/healthz`. Works on the free 512 MB tier.

### Local (SQLite, like the bot's dev mode)

```bash
cp .env.example .env        # point SQLITE_DB_PATH at the bot's .sqlite3
docker build -t vault-app .
docker run --env-file .env -p 8000:8000 vault-app
curl localhost:8000/healthz
```

Leave `DATABASE_URL` empty and the service falls back to SQLite at
`SQLITE_DB_PATH` (default `data/vault.sqlite3`) — point it at the **same
file the bot uses** and you see the same catalog.

---

## API reference

Base: `https://<your-service>/api/v1` — the app sends `X-Device-Id`
(a stable random id per phone) on bookmark calls.

| Endpoint | What it returns |
|---|---|
| `GET /files?q=&kind=&order=&limit=&offset=` | catalog page — `order` ∈ recent, popular, title, author, largest, smallest |
| `GET /files/{id}` | one book: cover, narrator, series, tags, description, duration, `resume_position_ms` (per device), fresh `stream_url` |
| `GET /stream?id=` | **the audio bytes** — Range-capable proxy of the bot's stream (24h link minted automatically) |
| `GET /shelves?limit=` | home feeds: top `series` (shelves), `authors`, `genres` (tags) |
| `GET /bookmarks` | this device's saved positions, with titles/covers |
| `PUT /bookmarks/{id}` | save/update `{position_ms, note}` |
| `DELETE /bookmarks/{id}` | remove one |
| `GET /stats` | catalog counters |
| `GET /healthz` | liveness + DB status (root level) |

Every book object carries: `file_unique_id, title, author, narrator, kind,
file_name, file_size, duration, language, year, series, series_index, tags,
description, downloads, streamable, created_at, cover_url, stream_url`.

---

## Releases & the APK

* The latest APK is attached to every GitHub release
  (current: [v1.0.0](https://github.com/SerenaDevX/audiobook-vault-app/releases))
  and committed under `releases/`.
* **`Build APK` workflow** — on every `v*` tag: builds, signs (the release
  keystore lives in `android/keystore/` so every build — local or CI — signs
  with the *same* key, which is required for in-place updates), and publishes
  the APK to the release. *(Enable GitHub Actions on the account for
  automated builds: GitHub → Settings → Actions.)*
* **`Backend tests` workflow** — runs the FastAPI test suite on every push.

## Repository layout

```
├── android/            # the app (Kotlin, Views + Material3, Media3)
│   └── keystore/       # release signing key (shared by local + CI builds)
├── backend/            # FastAPI service (this Dockerfile's image)
│   ├── app/            # main.py, db.py (Mongo + SQLite), covers.py, config.py
│   └── tests/          # 16 end-to-end tests (SQLite, bot schema)
├── releases/           # latest APK (also a GitHub release asset)
├── .github/workflows/  # Build APK (v* tags), Backend tests (every push)
├── Dockerfile          # python:3.12-slim, non-root, /healthz check
└── docker-compose.yml  # local run with the bot's SQLite file
```

## Privacy & data

The service owns only two things, kept apart from the bot's data:
`app_bookmarks` (device-scoped positions) and `app_covers` (a cover cache).
The one shared write is the 24h stream link — the bot's own schema, the bot's
own collection. No user accounts, no analytics, nothing leaves the phone
except the catalog requests themselves.
