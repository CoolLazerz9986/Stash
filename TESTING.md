# Testing

The passing tests are frozen (`GUIDELINES.md` §5): change code so they keep passing, don't weaken them.
"Last run" figures below are what the earlier author, the tester, the owner, or the scribe recorded; each line says who ran it. The scribe counted the checks in the test files (32, 13, 31, 13, 18, and 12) and does not run tests, except where a line says so.

## Server (needs only Python 3.8+)

```bash
python3 tests/test_server.py
```

Starts a throw-away server on port 18099 with a temp data folder and password, then runs 32 checks:

- **Session:** the `name`/`api` fields, `authRequired`/`authed`, the old `maxBytes` field.
- **Auth:** `/api/files`, `/api/files/by-hash/…` and `/api/app-key` refuse requests with no login; `api.key` is generated (48 chars, mode 600); cookie login works; `/api/app-key` returns the key to a logged-in session; bearer auth works on `/api/files` and `/api/session`.
- **Hash lookup:** hit, miss, upper-case hash, bad length (404), blob missing on disk (`exists: false`).
- **Checksum on upload:** `X-Sha256` correct (201), wrong (422, nothing stored, `tmp/` empty, only the good blob on disk), malformed (400).
- **Old behaviour still works:** cookie upload without checksum, duplicate names (`a (1).txt`), rename, `Range` (206), zip, delete, index page served.
- **Rate limiting:** wrong keys give 401, then 429; the right key is also refused while blocked.

Last run recorded in reports: **32 passed, 0 failed** (`report update 19 / report-frontend4.txt`).

Takes a while on purpose: every wrong key on a normal route costs the server a 0.6 s delay.

### Wrong keys on `/api/session`

```bash
python3 tests/test_session_counted.py
```

Covers a wrong key on `GET /api/session`, the 10-miss limit, a 16-character key, and a server with no password. 13 checks. Last run recorded in reports: **13 passed, 0 failed** (`report update 19 / report-frontend4.txt`).

### WhatsApp chat vault (`tests/test_chats.py`)

```bash
python3 tests/test_chats.py
```

Starts throw-away servers on ports 18114 (`STASH_CHATS_KEEP=2`) and 18115 (`STASH_CHATS_MAX_MB=0.001`) with synthetic `msgstore.db` SQLite databases, then runs 31 checks:

- **Routing & auth:** `/chats` served (200); `/api/chats` and `/api/chats/status` require auth (401); empty status/overview before any import; `/api/chats/10/messages` returns 404 before import.
- **Import & summary:** `POST /api/chats/import` returns 201 with chat/message counts (`status@broadcast` excluded); `tmp/` empty afterwards; `/api/chats/status` shows the uploaded SHA-256; chat names (`Family`, `+6281234`), newest-first sorting, and ms-to-s timestamp conversion.
- **Messages & paging:** newest 100 returned oldest-first with `more: true`; `before` cursor fetches remaining 150 with `more: false`; `q` search escapes `%` literally; group `sender`, `me` flag, and media `label`; unknown chat (404) and bad `before` (400).
- **Validation & pruning:** re-importing identical bytes returns `201` with `duplicate: true` and stores no extra snapshot; wrong `X-Sha256` (422), non-SQLite (422), SQLite missing WhatsApp tables (422), missing `Content-Length` (411/400), and `tmp/` clean after failures; newer snapshots replace the active view; `STASH_CHATS_KEEP=2` prunes the oldest `.db` and `.json`; `/api/files` and `/api/session` stay untouched.
- **Chat size limit:** over `STASH_CHATS_MAX_MB` returns `413`; `/api/chats/status` reports `maxBytes`.

Last run recorded in reports: **31 passed, 0 failed** (`report update 19 / report-frontend4.txt`; all 5 Python suites together ran **107 passed, 0 failed** in the engineer's bugs 6–10 run).
*(Archive/favorites routes `POST /api/chats/archive` and `POST /api/chats/mark`, plus system-only chat exclusion and summary rebuild, were tested in throwaway scripts — 10/10 and 23/23 passing; `overview()` `favoriteCount` excluding archived chats was run-verified by both engineer and tester on synthetic `msgstore.db` — and do not yet have permanent repo tests.)*

### File thumbnails (`tests/test_thumbs.py`)

```bash
python3 tests/test_thumbs.py
```

Starts a throw-away server on port 18116 and runs 13 checks:

- `GET /api/files/<id>/thumb` returns `404` and `GET /api/files` reports `thumb: false` before any preview is uploaded.
- `PUT /api/files/by-hash/<sha>/thumb` requires auth (`401`), stores a JPEG (`201`), serves the exact bytes back as `image/jpeg`, and sets `thumb: true` in `/api/files`.
- Validation: non-JPEG rejected (`422`), over 128 KB rejected (`413`), unknown SHA-256 rejected (`404` with nothing stored), unknown file ID returns `404`, and `tmp/` stays empty.
- Deleting the last file with that SHA-256 removes the stored preview from `thumbs/`.

Last run recorded in reports: **13 passed, 0 failed** (`report update 19 / report-frontend4.txt`).

### WhatsApp chat media & `X-Source` tags (`tests/test_chat_media.py`)

```bash
python3 tests/test_chat_media.py
```

Starts a throw-away server on port 18115 with a synthetic `msgstore.db` containing `message_media` and `message_thumbnail` rows, then runs 18 checks:

- Before upload: media message includes `media` metadata without `file`; plain text message has no `media` key.
- Upload tagging: `POST /api/upload` with `X-Source: whatsapp` stores `source: "whatsapp"`; untagged uploads get `""`; malformed `X-Source` returns `400`.
- Hash linking: only the message whose recorded `file_hash` matches the uploaded file gets `media.file` (served via `/api/files/<id>/raw`); missing files with a thumbnail keep `media.thumb: true` with no `file`; mismatched hashes never borrow another file in the vault.
- Message previews: `GET /api/chats/thumb/<id>` serves `message_thumbnail` bytes (`image/jpeg`), returns `404` when absent, and requires auth (`401`).
- Filtering & dedupe: `?source=whatsapp` and `?source=` filter `/api/files` while `stats.count` covers every file; `/api/files/by-hash/<sha>` still matches tagged files.

Last run recorded in reports: **18 passed, 0 failed** (`report update 19 / report-frontend4.txt`).

## Front-end (browser checks)

- **Large-vault & chat observer scroll (`v1.11.28`):** tested by the engineer in headless Chromium on a real server before thumbnail generation was added: 600 files (72 built first, scrolled to all 600, no errors) and a 450-message chat (started at 100, scrolled up to load all 450, no errors).
- **Mobile viewer swipe, preload, zoom, video & audio (`report update 13`):** tested by the engineer in Chromium at a phone width against a live server: finger-following swipe, short drag spring-back, preloading 4 nearby images under 5 MB, pinch zoom (5×), double-tap zoom (2.5×), panned drag, single-tap chrome toggle, video middle swipe vs bottom 72 px controls, custom audio play/pause/seek/speed, audio seek-bar swipe exclusion, and opening the list-view audio `⋮` menu (the 4 audio menu actions themselves were not run). Zoom also confirmed working by owner test (`report-frontend3.txt`).
- **Chat archive & favorites menu (`report update 19`):** tested by the engineer in headless Chromium against a real server (**17/17 passing**): 3-dot menu, `All chats` / `Favorites` / `Archived` views, select mode, cancel, confirm, archive, restore, and persistence after reload.
- **No automated tests cover:** type and extension menu items (`View` popup sub-menus), extension chip (`#chips` start chip & chip-row edge fade), neutral thumbnail shimmer + 180 ms reveal delay, 150 ms viewer loading spinner, pull-to-refresh `#ptr`, `#moreBtn` `Refresh`, phone layout (`#fab`, `#viewBtn`, long-press selection, bottom upload sheet, `#srcSel`), browser thumbnail generation, inline chat media layout, splash/`#busy` indicators, or real-device Back/touch gestures.

## Android HTTP client against a live server (optional, needs a JDK + Kotlin compiler)

`tests/jvm/ApiTest.kt` drives the app's real `StashApi.kt` against a running server on a normal JVM, with the server limited to 1 MB (`STASH_MAX_MB=1`). 12 checks: session parsed, `fetchAppKey` with a bad cookie (401) and a good one (48-char key), `exists` before and after an upload, upload with progress, wrong key (401), wrong checksum (422), file shorter than announced (`SourceException`), oversize upload (413 or a dropped connection, both accepted), server still reachable afterwards, unreachable server (`IOException`).

It needs `org.json` on the classpath (the Android SDK jar only has stubs) and the Kotlin compiler. Run it with `python3 tests/jvm/run_jvm_test.py` (server on port 18098). The script takes its paths from environment variables:

| Variable | Default | Meaning |
|---|---|---|
| `STASH_KC` | `/home/claude/kc` (the original author's machine) | folder that holds `jvmout/`, `jsonout/` and `kotlinc/` |
| `STASH_JVM_CP` | built from `STASH_KC` | full java classpath; if set, `STASH_KC` is ignored |
| `STASH_JAVA` | `java` | java binary |

The classpath needs the compiled `ApiTest` classes, `org.json` and `kotlin-stdlib.jar`. The tester checked the variables with a fake java. If the java binary is missing, the script ends with a raw Python traceback instead of a message (see `TASKS.md`).

Last run: all 12 checks passed (the earlier author's record, before `StashApi.chatStatus`, `putThumb`, `source`, `fetchStats`, and `fetchChatSnapshot` were added). The tester and the scribe have not run `ApiTest.kt`. (`FileFilter.kt` passed its temporary JVM checks during the `test2-dev` backup overhaul, and `index.html` / `chats.html` script blocks passed `node --check`.)

### WhatsApp `crypt15` decryptor (`tests/jvm/Crypt15Test.kt`)

Pure-JVM test covering `Crypt15.kt` (`parseKey()`, `findIv()`, and `decrypt()` — 4 + 5 + 4 = 13 checks). Run instructions are in the header comment of `tests/jvm/Crypt15Test.kt` (`kotlinc` + `java`).

Last run recorded in reports: **13 passed, 0 failed** (`report-engineer_0ab899a1.txt`; read-verified by the tester since `kotlinc` was unavailable). Note: the truncated/cut-off backup check was removed from `Crypt15Test.kt` and flagged at the top of the file because `Crypt15.decrypt` currently accepts cut-off zlib streams without throwing.

## Not run automatically

The GitHub Actions workflow (`.github/workflows/build-apk.yml`) only builds the debug APK, and only on pushes to `main` or `master` (on any other branch, press "Run workflow" by hand). It does not run any test script. Run them by hand before pushing server or `StashApi.kt` changes.

## What is NOT tested

This is the lasting list. The handoff in `TASKS.md` only holds what the latest reports added, and points here for the rest.

**On the phone.** The owner built the debug APK on `v1.11.28` and ran initial photo/video backup, WhatsApp `crypt15` decryption + viewing, and later image zoom on one phone (Infinix X6882, Android 14) over a Wi-Fi router. Everything else on the phone is unverified:
- Other phones and Android versions
- A clean Gradle `./gradlew assembleDebug` build and phone run covering all `v1.12.03` Kotlin additions and fixes (`MainActivity.kt` including per-layer `Page` errors, `pageBack`, `chatsPending`, `EXTRA_PATH` non-replay, and `refreshVaultList()`, `SectionPager.kt` including distance-based `settleTo()`, `FoldersView.kt` including separate `uploads` executor, `StatsView.kt`, `PullRefresh.kt`, `SetupActivity.kt`, `BackupActivity.kt`, `BackupScheduler.kt`, `BackupWorker.kt`, `FileSource.kt`, `FileFilter.kt`, `PickedFiles.kt`, `DownloadService.kt`, `Downloader.kt`, `Notify.kt`, `Banner.kt` including visual `Banner`, `Crypt15.kt`, `Ui.kt`, `Prefs.kt`, `StashApi.kt`, `BackupDb.kt`), plus verifying `Path:` headers on the updated `server.py`, `chats.html`, `chats.py`, and `MainActivity.kt`, full repo diffs, and converting `SectionPager.kt` from `CRLF` to `LF`
- `DownloadService` foreground downloads and in-app `Banner` view (single and multi-file `"File N of M"` progress, tap-to-hide, `Events` replay on resume, notification Cancel button, notifications turned off, leaving the app mid-download, incomplete-size rejection, and stale 10-minute progress replay if `DownloadService` dies)
- Three-section `SectionPager` / `BottomNavBar` navigation and Online/Local mode switching (`SetupActivity` `"Continue in Local mode"`, mode pill menu, error screen Local-mode switch, `"Can't reach server"` empty-space swipe, tapping each tab for a single refresh + tapping current tab + mid-animation taps, and `StashApp.lockPager` when swiping images/videos, opening dialogs, or scrolling `#chips`)
- `FoldersView` SAF folder browsing, `"Search folders/files"`, `Sort & filter` menu, type + extension chips with fading scroll edges, 44 dp control/button alignment, `PullRefresh`, `ACTION_VIEW` local file open, and single-file upload to Stash (browsing while a large upload runs and verifying the Stash list refreshes in place without page reload)
- `StatsView` live server stats + file-type breakdown + chat snapshot (with both API-key and WebView-cookie auth), card height transitions, `PullRefresh`, and 3-dot `Refresh` menu
- `MainActivity` `"Connecting to <server>…"` spinner (6 s hard `"Timed out."` deadline, airplane-mode `"No network connection."` fast-fail, `0.5 s` retry hold) and `"Upload from…"` chooser menu (`EXTRA_INITIAL_URI` folder hint vs `"Choose from all storage"`)
- SAF folder backup (`FileSource`, `FileFilter` types + excluded extensions, `"Include files already in these folders"`, schedule Off / 1 / 6 / 12 / 24h, `"Back up now"` / `"Cancel backup"` switching + pause until midnight, `"Select files to back up"` `PickedFiles` 500/120 URI limits and Wi-Fi queue/cancel behaviour, GPS EXIF retention via SAF, and WhatsApp `"Back up chats now"` / `"Cancel backup"` switching)
- `Thumbs.kt` thumbnail generation & upload (`PUT /api/files/by-hash/<sha>/thumb`) for images (EXIF rotation) and videos, and `index.html` browser-side canvas thumbnail generation
- `ChatBackupWorker` media pass (`MediaIndex`, `WaSource.findMediaRoot`, SHA-256 verification against `message_media.file_hash`, `X-Source: whatsapp`, `"Back up older media…"` 7–365 days, `BackupScheduler.stopChat`)
- Native layered WebView sliding (`MainActivity` `layers` + per-layer `Page` error panels & `onResume` retry when the server stops during `/chats`, `/` error dropping open layers, `StashApp.openPage` / `closePage`, Android 14+ predictive Back via `stashBackInside()` + `window.stashBack()` with `/chats` `⋮` menu and select mode, Android 10–13 `setSystemGestureExclusionRects`), `SwipeBackLayout` on `BackupActivity`, `"Open chats"` from backup settings with server on and server off followed by `"Try again"` (`chatsPending`), and `EXTRA_PATH` non-replay after process death
- `ACTION_OPEN_DOCUMENT` WebView uploads on Android 14 (single and multiple files, opening at main storage or selected folder, and whether any needed gallery apps are missing vs `GET_CONTENT`)
- The `"Waiting for Wi-Fi (Wi-Fi only is on)"` status, `ConnectivityManager.NetworkCallback` refresh, queued Wi-Fi toast, and mobile-data behaviour
- `SetupActivity` switching to a different server while WhatsApp chat backup is enabled (verifying `chatEnabled` turns off and key/folder remain kept on a real phone)
- Light and dark mode on the updated `BackupActivity` cards (including the un-restyled WhatsApp card), `FoldersView`, `StatsView`, `SetupActivity`, `MainActivity` connecting/error/Local overlays, `Banner`, `index.html` phone layout/chip fades/thumbnail shine, and `chats.html`
- Upgrading from an old v1 `backup.db` to v2, and upgrading from old v1.11.28 `MediaStore` prefs to SAF folders (`FileSource`)
- Edge cases of `Crypt15.kt` decryption on real `msgstore.db.crypt15` files (plus independent `kotlinc` run of `tests/jvm/Crypt15Test.kt`, and missing truncation check once `!inflater.finished()` is implemented), `WaSource` across WhatsApp vs WhatsApp Business folders, Android 15 `dataSync` foreground service time limits, and WorkManager scheduling over days

**On the server:**
- Permanent repo tests for `POST /api/chats/archive`, `POST /api/chats/mark` (archived & favorite marks, `favoriteCount` alignment vs `GET /api/chats`, `flags.json` / `archive.json` migration, 5000-id cap, error codes), and system-only chat exclusion / summary rebuild
- `tests/jvm/ApiTest.kt` re-run against the latest server and `StashApi.kt` (new thumbnail, chat, and stats methods)
- Truncated `msgstore.db` import edge cases (server rejects 60%/98% cuts via indexing `message`, but cuts removing only unindexed tables like `message_media` are not caught by `add_snapshot`)
- Early `ApiError` (`404`, and `401`/`413` against real `chats.py`) on `PUT /api/files/by-hash/<sha>/thumb` over a keep-alive HTTP/1.1 connection (`401` and `413` passed manual run-verification with a stub `chats.py`)
- Wrong password at login (401), login rate limit (429), logout
- Upload errors: missing `Content-Length` (411), over the size limit (413; only exercised via the JVM test), low disk (507), client dropping mid-upload
- Chat import edge cases: concurrent `409` lock, `507` disk-full check, `STASH_CHATS_KEEP=0`, missing optional columns (`chat.subject`, `message.sender_jid_row_id`), `STASH_CHATS_MAX_MB` / `STASH_CHATS_KEEP` defaults on `server.py`
- `Range` edge cases (416, suffix ranges), `ETag`/304, `HEAD`
- Zip contents (only the `PK` header is checked), `ids=all`, the zip's temporary file
- Rename clashes and file-name cleaning (path parts, over-long names)
- Server restart behaviour: leftover `tmp/` files deleted, `STASH_API_KEY` override, password-less mode
- Anything on a slow or network-mounted `STASH_DATA`

**Front-end (real phone & untested views):**
- `index.html` on a real phone inside the Android WebView: 5× pinch/double-tap zoom, video swiping outside bottom 72 px + seeking + fullscreen, custom audio player + 4 audio `⋮` list actions across audio formats, shorter nested `View` popup + extension chip, chip-row edge fade, neutral thumbnail shimmer + 180 ms reveal delay, 150 ms viewer loading spinner, `#ptr` pull-to-refresh + `#moreBtn` `Refresh`, phone selection/upload sheet, and browser thumbnail generation
- `chats.html` on a real phone inside the Android WebView (3-dot archive/favorites menu, batch select-and-confirm bar, Android Back gesture, narrow-screen row layout, inline chat media, and reduced motion)

**Diagrams.** `stash-architecture.html` and `stash-android-architecture.html` were updated by the scribe to match `v1.12.03` and were not rendered in a browser.
