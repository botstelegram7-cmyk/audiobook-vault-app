# 🎧 Audiobook Vault — Android App

The official Android companion of the **Audiobook Vault** Telegram bot.

It is a **separate project** (this repo) with its own code, but it reads the
**exact same database** the bot uses — so every book the bot indexes appears
in the app instantly, and everything you save (bookmarks) lives in the same
MongoDB.

```
┌────────────────        ┌─────────────────────┐        ┌──────────────────────┐
│  Android app   │  REST  │   Vault App API     │  reads │  SAME database       │
│  (this repo)   │ ─────► │  (Dockerfile here)  │ ─────► │  (the bot's Mongo)   │
└────────────────┘        └─────────────────────┘        └──────────┬───────────┘
        │                                                           │
        │  streams audio directly from the bot's /stream?id=…       │
        ▼                                                           ▼
┌─────────────────────────────────────────────────────────────────────────┐
│  Telegram audiobook bot (SerenaDevX/audiobook-vault-bot)               │
│  MTProto streaming engine + 24h stream links (unchanged)               │
└─────────────────────────────────────────────────────────────────────────┘
```

**Audio bytes never pass through the app API** — the phone streams straight
from the bot's existing `/stream` endpoint (the same one MX/VLC use), so the
VPS bandwidth cost is exactly what the bot already pays today.

## What the app does

* 🔎 **Search** the whole vault (the bot's `files` collection), ranked the
  same way the bot ranks (title > author > everything else)
* 📖 **Browse** with New / Popular / A–Z sorting, infinite scroll
* 🖼 **Title, author, thumbnail** on every card (covers resolved from the
  file's own art, Google Books or Open Library — cached 30 days)
* ▶️ **Full player**: seek/scrub, ±30 s, speed (0.75×–2×), sleep timer,
  notification controls, lock screen / hardware buttons
* 🔖 **Saved bookmarks**: saved playback positions, synced per device
  through the shared database ("continue listening" everywhere)
* ⬇️ **Downloads**: whole-file offline downloads with progress + resume,
  play offline, delete
* ⚙️ **Settings**: point the app at any API server address at runtime

## Repo layout

```
├── backend/                 FastAPI service (the "app backend")
│   ├── app/                 config, db (Mongo+SQLite), covers, API
│   ├── tests/               12 end-to-end tests (bot schema, offline)
│   └── requirements.txt
├── android/                 Kotlin app (Views + Material + Media3)
│   └── app/src/main/…       ui / player / download / net
├── releases/                the latest signed APK (committed)
├── Dockerfile               build the API container
├── docker-compose.yml       local development
└── .github/workflows/       APK build on tag + backend tests
```

## Deploying the API (Voroa / Render)

The API is one Docker container — the `Dockerfile` in this repo root.

**Render** (recommended, same as the bot):
1. New → **Blueprint / Docker** service, point at this repo,
   Dockerfile `./Dockerfile`.
2. Environment variables (**same values the bot already has**):

   | Variable          | Value                                              |
   |-------------------|----------------------------------------------------|
   | `DATABASE_URL`    | the bot's `DATABASE_URL` (mongodb://…)             |
   | `DATABASE_NAME`   | the bot's `DATABASE_NAME` (default `audiobook_vault`) |
   | `BOT_BASE_URL`    | the bot's public url (its webhook / Render URL)    |
   | `BOT_TOKEN`       | the bot token (enables cover resolution from file art) |

3. Deploy. Health check: `GET /healthz` → `{"status":"ok","db":"mongodb",…}`

**Voroa / any VPS**: `docker build -t vault-app-api .` and run with the same
four env vars (see the Dockerfile header for the exact command). Put it
behind your reverse proxy with TLS.

> The API only **reads** the bot's `files` collection and writes to its own
> `app_bookmarks` / `app_covers` collections plus the bot's `stream_links`
> (24h link minting — the bot's own schema). It never modifies the bot's
> data.

## Installing the app on a phone

1. Download `releases/vault-app-release.apk` (or the latest GitHub release).
2. Install it (allow "install unknown apps" for your file manager).
3. Open the app → enter the **API server address** (the URL of the deployed
   API, e.g. `https://your-vault-api.onrender.com`) → Save.
4. Done — search, play, save, download.

The APK is signed with the keystore in `android/keystore/` (kept in the repo
on purpose so every future build signs with the same key and updates keep
working). Tag a new `v1.0.1` and GitHub Actions rebuilds + re-attaches the
APK automatically.

## Local development

```bash
# API
cd backend
pip install -r requirements.txt pytest pytest-asyncio
python -m pytest          # 12 tests, offline, bot-schema SQLite
uvicorn app.main:app --reload   # with SQLITE_DB_PATH=… for a local db

# App
cd android
./gradlew :app:assembleDebug    # needs Android SDK + JDK 17
```

## API reference

| Method | Path                     | Description                                  |
|--------|--------------------------|----------------------------------------------|
| GET    | `/healthz`               | health + catalog counters                    |
| GET    | `/api/v1/stats`          | files / kinds / downloads                    |
| GET    | `/api/v1/files`          | browse/search (`q`, `kind`, `order`, paging) |
| GET    | `/api/v1/search?q=`      | search alias                                 |
| GET    | `/api/v1/files/{fid}`    | detail + fresh stream url + cover + resume   |
| GET    | `/api/v1/bookmarks`      | this device's saved positions (`X-Device-Id`)|
| PUT    | `/api/v1/bookmarks/{fid}`| save/update a position                       |
| DELETE | `/api/v1/bookmarks/{fid}`| remove one                                   |

The device identity is a stable UUID the app generates on first launch and
sends as the `X-Device-Id` header — bookmarks are per-phone, no login needed.

---
Built by Serena · companion of [@heyucutie](https://t.me/heyucutie)
