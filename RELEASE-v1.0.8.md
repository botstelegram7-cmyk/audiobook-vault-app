# Vault App v1.0.8

**Production-grade UI + real search + honest states.** versionCode 9.

## What changed

### Search is now a full screen (not an overlay)
- The home's search bar overlay is gone. The toolbar search icon opens a
  dedicated Search screen: field pinned on top, results below, keyboard-safe
  (the layout resizes, never breaks).
- Four designed states: idle (recent searches + suggestions), loading
  (skeleton rows), results (book rows + matching author rows), no-match and
  error+retry.
- Recent searches persist (8, newest first). Tapping a recent/suggestion runs
  it instantly. Author results open that author's books.

### Every screen now has all four states
- **Loading** → animated skeletons (home, saved, search, book detail).
- **Content** → real lists/cards with cached covers.
- **Empty** → designed states: Downloads now shows an icon, "No downloads
  yet", and a working **Browse Library** button; Saved shows an icon +
  message; search shows a no-match state.
- **Error** → connection-failed states with a real **Try again** (home,
  saved, book detail, search, player). No more blank screens.

### Continue Reading
- Books you've actually read now appear on the home under **Continue
  Reading** (most-recently read first, up to 3). Tapping one opens the reader
  straight at your saved chapter.

### Typography hierarchy (serif = accent only)
- Serif stays on book titles and the home greeting/section headings.
- Demoted to clean sans: search field, metadata, descriptions, settings
  headers, "View all" links, player author/footer/now-playing/error texts,
  shelf names, error/empty-state text. The literary feel comes from the
  palette and the display titles, not from serif everywhere.

### Player hardening
- Detail-fetch failures (offline, no local copy) now show a designed
  "You're offline" state with retry — not a toast over a dead screen.
- Non-playable files show an honest "This file can't be played" state.
- Retry is context-aware: re-fetches the stream when the problem was loading,
  re-opens the session when the problem was mid-playback.

### Settings — production sections (only real features ship)
- **App** — version, live library size.
- **Downloads & Storage** — usage, manage, and a new **Clear all** (with
  confirm + total size).
- **Playback** — default speed, skip duration (15/30/45/60s, drives the
  player's skip buttons), default sleep timer (armed automatically at start).
- **Reading** — ebook text size (90–130%, applied in the reader), auto
  bookmark info.
- **Notifications**, **Data & Privacy** (device id, what-is-stored-where),
  and a new **About** (app info, open-source licenses, contact on GitHub).
- Developer section still hidden (long-press the version row 5×).

## Verified
- Backend search endpoint: `q=war` → 631 hits, `q=harry potter` → 46 hits,
  ~0.7 s (24,172-file catalog).
- All layout XML validated; all resource references resolve.
- Build gate: GitHub Actions `build-apk` on tag v1.0.8.
