# v1.0.6 — 8-issue fix round (delivery notes)

## APK
- File: /home/user/apks/vault-app-v1.0.6.apk  (versionCode 7 / "1.0.6")
- SHA-256: e28ea653779624bb76b645cc9d3904559da4888a5d6beaaa2912c9634e09f0db
- Size: 8,546,186 bytes
- Raw: https://raw.githubusercontent.com/botstelegram7-cmyk/audiobook-vault-app/main/releases/vault-app-v1.0.6.apk
- Release: https://github.com/botstelegram7-cmyk/audiobook-vault-app/releases/tag/v1.0.6

## Fixed (this round)
1. P0 playback "Network Connection" → honest, retry-able error mapped from the real
   Media3 cause (network / timeout / HTTP 5xx with status / not-audio / unsupported).
   retry() re-opens the same stream; buffering strip; controller listener now live.
2. P0 "Can't stream" → distinct per reason; ebooks route to the reader.
3. P0 stability → search no longer overlays home (state, padded list); render guard kept.
4. P0 search → dedicated state, not an overlay; keyboard never covers content.
5. P1 covers @24K → server list non-blocking + ONE batched cover-cache read/page
   (live page 4.6s → 0.5s); app Coil disk+memory cache, lazy visible-only, /cover
   on-demand fallback, placeholder. Never loads all covers.
6. P1 pagination → 30/page, dedupe guards, offset-based; verified fast.
7. P1 real Read → EPUB in-app chapter reader (Prev/Next, resume, end detection),
   PDF via system reader (FileProvider); honest unavailable states; Read button dims
   for audio-only. Backend /read proxy (EPUB HTML / raw PDF, Range, status pass-through).
8. P2 player → retry, buffering, seek/±15/±30/speed/sleep/bookmark/download present.

## ROOT CAUSE of live playback + read failures (the one thing to do)
BOT_BASE_URL in the Render env is misconfigured — it points at the vault backend
itself (or another FastAPI service), NOT the real bot.
Evidence:
  - GET /stream?id=<audio>  -> HANGS (25s+): vault /stream proxies to
    BOT_BASE_URL/stream, which is the vault's own /stream -> infinite self-loop.
    This is the 502/520 storm in the VPS logs.
  - GET /api/v1/files/<ebook>/read -> FAST 404 {"detail":"Not Found"} (JSON) in 0.33s:
    the vault backend has no bare /read route. The real bot (aiohttp) would return
    HTML, never this JSON. So the upstream is not the bot.
FIX: set BOT_BASE_URL to the real bot's public URL in the Render environment
variables, then redeploy. After that /stream and /read work end-to-end and the app's
error/retry/reader paths are exercised for real.

## Repo state
main @ 4366760 (v1.0.6 APK committed to releases/). Tag v1.0.6 @ afccb69.
Backend tests 23/23 + ruff clean. Live backend fast (list ~0.5s at any page size).
