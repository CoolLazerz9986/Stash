# Stash for Android (v1)

Native Android app for the Stash server in the folder above. Kotlin, Android 10+ (minSdk 29), no UI libraries.
Only dependencies: `androidx.core`, `androidx.activity`, `androidx.work` (WorkManager).

There is one app, and it is becoming fully native: the WebView stays only until native screens replace it, while new ideas are tried on short-lived test branches (`GUIDELINES.md` §12).

## What it does

1. **First launch & Local mode (`SetupActivity`, `MainActivity`):** asks for the server address (e.g. `http://192.168.1.50:8080`) and checks it really is a Stash server (`GET /api/session`), or lets you `"Continue in Local mode (offline)"`. You can switch between **Online** and **Local** mode later from the header mode pill, the offline error screen, or Settings.
2. **Three-section shell (`SectionPager`, `BottomNavBar`):** swipe horizontally or use the bottom bar to move between **Folders**, **Stash** (middle, default), and **Stats**:
   - **Folders (`FoldersView`):** native SAF browser over local folders you add (separate from, or shared with, backup folders), with subfolder breadcrumbs, `"Search folders/files"`, a `Sort & filter` menu (Sort / Type / Extension), type + extension chips with fading scroll edges, `BackupDb` status badges, pull-to-refresh, local opening via `ACTION_VIEW`, and background single-file upload to Stash when online (refreshing Stash in place afterwards).
   - **Stash (`MainActivity` WebView):** hosts `/` and pushes `/chats` and narrow-screen solo chats as native layered WebViews with horizontal slide transitions, left-edge swipe back (`Stack`), and Android 14+ predictive Back. Adds an `"Upload from…"` menu on `+` (added folders above `"Choose from all storage"` via `ACTION_OPEN_DOCUMENT`), a `"Connecting to <server>…"` spinner (120 ms delay, 0.5 s minimum retry hold, 6-second hard `"Timed out."` deadline, fast-fail `"No network connection."`), `StashApp.lockPager` so viewer swipes/zooms/dialogs/chip scrolls don't trigger section swipes, stepwise Back on `/` (open `<dialog>` → `window.stashBack()` → leave app), and a settings button in the header.
   - **Stats (`StatsView`):** native summary showing Connection mode, live Stash Server stats + file-type breakdown + chat snapshot (when online), Phone & Backup counts + schedule, Phone storage (`StatFs`), pull-to-refresh, a 3-dot `Refresh` menu, and smooth card-height transitions.
3. **Foreground downloads (`Downloader`, `DownloadService`, `Notify`, `Banner`):** single files and `.zip` archives stream sequentially in a `dataSync` foreground service into `Downloads/Stash`, rejecting incomplete transfers when the total size is known. Shows a progress notification with speed/size, Cancel action, and `"File N of M"` counter when several downloads are queued; while `MainActivity` is active, progress and results appear in the in-app **`Banner`** above the bottom bar (tap to dismiss) instead of finished-download notifications.
4. **Automatic & manual folder backup (`BackupActivity`, `BackupScheduler`, `BackupWorker`, `FileSource`, `FileFilter`, `PickedFiles`):**
   - Grouped settings on the Phone backup screen (`SwipeBackLayout`): schedule (**Off**, **1**, **6**, **12**, or **24** hours), chosen SAF folders covering **any file type** (no broad photo/media permissions needed), file-type checkboxes + excluded extensions (`FileFilter`), `"Include files already in these folders"`, Wi-Fi only (default) and charging-only constraints.
   - `"Back up now"` switches to `"Cancel backup"` while queued or running (works even with the schedule Off; cancelling with a schedule on pauses scheduled runs until midnight unless you tap `"Back up now"` again).
   - `"Select files to back up"` lets you tick specific files in the system picker for a one-off upload (`PickedFiles`).
   - Generates and uploads ~320 px JPEG previews (`Thumbs`) for images and videos, watches network state for `"Waiting for Wi-Fi (Wi-Fi only is on)"`, and reports status, last run, and counts.
5. **Automatic WhatsApp chat & media backup (`WhatsAppBackup`, `Crypt15`):** every 6 hours, plus `"Back up chats now"` / `"Cancel backup"` (replaces `"Stop"`), `"Back up older media…"` (7–365 days), and `"Open chats"`. Reads WhatsApp's `msgstore*.crypt15` from the folder you choose with Android's system folder picker, decrypts it on the phone in 64 KB chunks using your 64-digit end-to-end backup key (the key never leaves the phone), uploads the plain database to `POST /api/chats/import` if changed, and backs up SHA-256-matched chat media from the WhatsApp `Media` folder tagged `whatsapp` along with JPEG thumbnails.

How both backup runs work is in [`../API.md`](../API.md) ("Backup client algorithm"). In short: hash → ask the server → upload with `X-Sha256` only if new or missing → upload a 320 px JPEG preview.
Both are one-way: nothing is modified or deleted on the phone or on the server.

## Build

You need Android Studio (Ladybug or newer) **or** a JDK 17 and the Android SDK (platform 35).

```bash
cd android
./gradlew assembleDebug          # Windows: gradlew.bat assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk   (signed with the debug key: fine for your own phone)
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Or open the `android/` folder in Android Studio and press Run. The first sync downloads Gradle 8.9 and the libraries.
Enable "Install unknown apps" on the phone if you copy the APK over by hand.

## First run checklist

1. Run the **updated** `server.py` (with `chats.py`, `index.html`, and `chats.html` next to it; older servers lack API v2 or the `/api/chats/*` routes, and the app will tell you).
2. Open the app, type the server address, and **log in to the website** inside the app (or tap `"Continue in Local mode (offline)"` to browse local folders without a server).
3. **Phone backup:** tap the sliders icon in the header (or the 3-dot menu on a phone) → pick the **Folders** to back up via Android's folder picker, choose a **Schedule** (or use `"Back up now"` / `"Select files to back up"`), and adjust file types / excluded extensions / Wi-Fi / charging as needed.
   Allow notifications (`POST_NOTIFICATIONS`) if asked so backup/download progress and error alerts can show. No broad photo, video, or location storage permissions are requested—everything uses Android's folder/file picker (SAF).
4. The first run uploads everything selected in the chosen folders, so leave the phone on Wi-Fi and charging. Progress is in the notification and on the settings screen.
5. **WhatsApp chat backup (optional):** in WhatsApp go to *Settings > Chats > Chat backup > End-to-end encrypted backup*, turn it on with a 64-digit key, and run a local backup. In Stash's Phone backup screen, paste and save the 64-digit key, pick the WhatsApp folder (`Android/media/com.whatsapp/WhatsApp`, or `WhatsApp` on older phones), and switch on **Back up WhatsApp chats**.

## Files (`android/app/src/main/java/app/stash/android`)

| File | Job |
|---|---|
| `MainActivity` | 3-section host (`SectionPager`, `BottomNavBar`), Online/Local mode & connecting/error overlays, WebView (`/` + layered `/chats` & solo chats via `Page` with per-layer error panels, `onResume` retry, and `chatsPending` gating behind `session()`), `Stack` left-edge swipe + predictive Back (`window.stashBack()` + `stashBackInside()`), `"Upload from…"` chooser (`ACTION_OPEN_DOCUMENT`), `Banner` download view (`Events`), `window.StashApp` bridge (`downloadZip`, `openSettings`, `openPage`, `closePage`, `lockPager`), `refreshVaultList()`, single tab refresh, `EXTRA_PATH` routing (not replayed after process death) |
| `SetupActivity` | server address screen (`GET /api/session` verification) + `"Continue in Local mode (offline)"`; switching servers resets file + chat schedules while keeping WhatsApp key and folder |
| `SectionPager` | horizontal 3-page swipe container (`Folders`, `Stash`, `Stats`) + native `BottomNavBar`; lock re-check at drag slop and remaining-distance `settleTo()` timing |
| `FoldersView` | native SAF folder browser: breadcrumbs, `"Search folders/files"`, `Sort & filter` menu, type + extension chips with fading scroll edges, `PullRefresh`, `BackupDb` status badges, `ACTION_VIEW` open, dedicated-thread single-file upload |
| `StatsView` | native stats screen: Connection card, Stash Server stats + type breakdown + chat snapshot, Phone & Backup counts/schedule, Phone storage (`StatFs`), `PullRefresh`, 3-dot `Refresh` menu, smooth card-height transitions |
| `PullRefresh` | pull-down-to-refresh `FrameLayout` wrapper used by `FoldersView` and `StatsView` |
| `BackupActivity` | folder & WhatsApp chat backup settings (`SwipeBackLayout`), schedule (`Off`/1/6/12/24h), type/extension filters, `"Back up now"`/`"Cancel backup"`, `"Select files to back up"`, `"Back up chats now"`/`"Cancel backup"`, `"Back up older media…"`, network watcher |
| `SwipeBack` | `SwipeBackLayout`: left-edge swipe to drag and close `BackupActivity` |
| `BackupWorker` | one folder or picked-files backup pass (skip 0-byte / over-`maxBytes`, hash, dedupe, upload, thumbnail, `BackupDb` mark) |
| `FileSource` | SAF folder traversal and metadata listing (`list()`, `treeName()`, `since` filter, skips hidden dotfiles) |
| `FileFilter` | file categorization (`Type`: Photos, Videos, Audio, Documents, Archives, Other) and extension exclusion rules |
| `PickedFiles` | persists one-off `"Select files to back up"` URIs and read grants (with 500/120 URI cap awareness) and clears them on finish/cancel/fatal failure |
| `WhatsAppBackup` | `WaSource` & `MediaIndex` (SAF lookup for `msgstore*.crypt15` and `Media` files) and `ChatBackupWorker` (database + SHA-256-matched chat media backup pass) |
| `Crypt15` | pure-JVM streaming AES-CTR + zlib decryptor for WhatsApp `crypt15` backups |
| `Thumbs` | creates ~320 px JPEG previews (<= 120 KB) for photos and videos |
| `BackupScheduler` | WorkManager jobs (`apply`, `runNow`, `runPicked`, `cancelRun`, `cancelByUser` midnight pause, `applyChat`, `runChatNow`, `stopChat`, `waitingForWifi` / `noteWifiWait`) |
| `BackupDb` | SQLite record of finished backup files (`backup.db`, schema v2) + `countsByStatus()` |
| `StashApi` | blocking HTTP client for the server (`session`, `fetchAppKey`, `exists`, `putThumb`, `upload`, `chatStatus`, `fetchStats`, `fetchChatSnapshot`; supports Bearer API key or cookie fallback) |
| `Downloader` | HTTP stream + `MediaStore` writer saving files and zips into `Downloads/Stash` with size verification and `Job`/`Saved`/`Cancelled` |
| `DownloadService` | `dataSync` foreground service running queued downloads sequentially with notification progress, Cancel, and `"File N of M"` counter |
| `Notify` | central notification channels (`backup_progress`, `backup_alerts`, `download_progress`, `download_done`) and notification builders |
| `Banner` | `Events` in-app event bus (`PROGRESS`, `SUCCESS`, `ERROR`, `INFO`) and the `Banner` view (message + progress bar above the bottom bar, tap to dismiss) |
| `Prefs` | `SharedPreferences` storage (`stash`) for server, mode, backup schedule/folders/filters/browse trees, and WhatsApp state |
| `Ui` | light/dark palette, canvas icons (`NavIcon`), pills, popup menus, progress bars, fade animations, and system bars |

The website changes for the app are the hidden settings button (`index.html`), the zip-download hook (`index.html`), native page open/close hooks (`index.html`, `chats.html`), `window.stashBack()` (`index.html`, `chats.html`), and `StashApp.lockPager()` (`index.html`), active only inside the app.

## Known limits (v1)

- **No resumable uploads.** If a big file or chat database is interrupted (app killed, Wi-Fi lost), that file restarts from zero next run. Finished files are never repeated.
- **Files over the server's limit** (`STASH_MAX_MB`, 10 MB by default) are not uploaded. The backup status counts them as "too big" and they are not recorded as done, so they are picked up again after the limit is raised (for chat media, re-check runs when `msgstore.db` changes or you tap `"Back up chats now"`).
- **Flat vault.** The server has no folders yet, so backed-up files and chat media land in one list (chat media is tagged `whatsapp` so you can filter it). Two different files with the same name get `name (1).ext`; identical ones are skipped by hash. A WhatsApp file already backed up earlier as a regular file is reused in chat view, without carrying the `whatsapp` tag.
- **Folder & picked-file backup (`v1.12.03`):**
  - Users upgrading from `v1.11.28` (`MediaStore`) must choose folders again for folder backup. Android blocks some system folders in the folder picker, and hidden dotfiles are skipped.
  - With `"Include files already in these folders"` off, `FileSource` filters against a single `enabledSince` timestamp set when backup was first enabled, so newly added folders or newly copied/moved files with older modified dates can be skipped.
  - `"Select files to back up"` ignores folder type/extension filters, shares the 500-URI (Android 11+) / 120-URI (older) persisted-grant limit with folder trees, relies on the picker provider granting persistable access if queued for Wi-Fi, and cancelling it still pauses a scheduled folder backup until midnight (`cancelByUser`).
- **WhatsApp chats (v1):**
  - The WhatsApp chats card on `BackupActivity` is still in a plain un-restyled layout.
  - Contact names live in WhatsApp's `wa.db`, which is not backed up; chats show group subjects or `+<number>` (`+<digits>`).
  - Scheduled chat backups only scan media from messages sent in the last 1 day by default (by message date, so media downloaded today from an older message counts as old); use `"Back up older media…"` for 7–365 days (check server disk space first). Media files whose SHA-256 differs from WhatsApp's recorded `file_hash` are skipped as `"mismatch"`.
  - `Crypt15` streams with AES-CTR without verifying the trailing 16-byte GCM tag or checking `!inflater.finished()`; corruption or a wrong key is caught by the zlib stream and `SQLite format 3` header check, though a cut-off/truncated `.crypt15` backup is currently accepted by `Crypt15.decrypt` (and tail cuts affecting only unindexed tables such as `message_media` would likely also pass the server).
  - Cancelling WhatsApp chat backup delays its next scheduled run by about 6 hours instead of pausing until midnight (switching servers in `SetupActivity` disables chat backup and clears `chatDone` while keeping your WhatsApp key and folder).
- **Navigation & download quirks:**
  - `Events` keeps the latest progress message for up to 10 minutes (`ttlMs = 600_000`), so if `DownloadService` dies mid-download without posting a result, the next `onResume` replays a stale progress banner.
  - If `/` itself fails while a layered page is open, `errorBox` sits above the layers and `"Try again"` drops the open chat layers (`keepChats` omitted).
  - Tapping a section tab while `SectionPager` is still animating toward that same target can rarely trigger a second refresh.
- **One shared key** for all devices (the server has no per-user accounts).
- Cleartext `http://` is allowed everywhere (LAN servers have no certificate). Set `cleartextTrafficPermitted="false"` in `res/xml/network_security_config.xml` if you put it behind HTTPS.
- A hash is computed for every new file on the phone before upload (needed for de-duplication). Big videos take a while on a slow phone.
- **Upload picker:** using `ACTION_OPEN_DOCUMENT` (`"Upload from…"` or main storage) keeps uploads out of the WhatsApp folder, but `"Choose from all storage"` does not remember your last folder, duplicate folder names look identical in the menu, Android treats the start folder as a hint, and gallery apps that only support `GET_CONTENT` may be omitted.
- **Schedule timing & Wi-Fi:** `"Back up now"` / `"Back up chats now"` / `"Back up older media…"` uses `ExistingWorkPolicy.KEEP`, there is no `"Use mobile data this once"` option when `"Wi-Fi only"` is on, scheduled times are approximate (including after a midnight pause), and phones with aggressive battery savers may delay WorkManager or restrict Android 15 `dataSync` foreground service durations.
- **Tested on one real phone so far** (Infinix X6882, Android 14): initial `v1.11.28` photo/video backup, WhatsApp `crypt15` decryption + viewing, and `v1.12.03` image zoom ran on-device. The `v1.12.03` Kotlin codebase (3-section shell, `FoldersView`, `StatsView`, `PullRefresh`, `DownloadService`, SAF folder backup, `PickedFiles`, Local mode, `"Connecting…"` timeout, `"Upload from…"`), other phones, and other Android versions have not yet had a full Gradle build and formal test report.
