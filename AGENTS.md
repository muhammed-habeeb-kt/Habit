# Habit — project notes

_Last updated: 2026-12-14 (Part 45: the browser engine reads the URL bar synchronously and live every 300 ms)_

## Product

Habit blocks 18+ (adult) websites on the phone, like the Stay Focused app. An Android
AccessibilityService watches browsers (Chrome, Mi Browser, Samsung Internet, Firefox, Brave,
Edge, Opera, DuckDuckGo), reads the URL bar of the page that actually loaded, and on a match
with the adult-domain blocklist it overwrites the tab with a safe page and shows a Block
Screen (well under a second); watched apps and private tabs are closed with Back + Home.
Typing or searching never blocks — only a URL bar that holds an adult domain does, which
includes Chromium's autocomplete of one.

Modes:

- **Normal** — no restrictions, toggle freely.
- **Strict** — cannot be turned off without an unlock.
- **Aggressive** — Strict + device-admin self-protection.

Unlock methods for Strict/Aggressive (any one):

- **A.** Typing a long scrambled character string (slabs of 100/200/300 chars).
- **B.** Timer (minimum 3 hour cooldown, then protection turns off and auto-turns-on again
  within ~10 minutes).
- **C.** Face verification of two people, one after another. (Built: two separate face
  checks; see “Unlock method C” below.)

Raising protection is always instant; lowering it in Strict/Aggressive needs an unlock.

## Architecture rules

- **Expo Development Build** (`expo-dev-client`) so the APK is installed once and UI changes
  are tested live with the dev server.
- **Native Kotlin code owns detection, the mode state machine, timers, unlock checks and
  self-protection.** State lives in encrypted native storage; JS can only request actions.
- **JS/TypeScript owns all UI, theme, texts and the blocklist JSON** (pushed into native
  storage).
- **Fail closed:** if state is missing or corrupt, treat protection as ON.
- **Privacy:** never store URLs or browsing history, only daily counts.
- No analytics, works offline.

## Code map

| Piece | Where |
| --- | --- |
| Kotlin module (autolinked local Expo module) | `modules/habit-native/android/src/main/java/com/payjoy/status/` |
| Android manifest, permissions, accessibility XML | `plugins/withHabitAndroid.js` (Expo config plugin) |
| Theme (all colors / type / spacing) | `src/constants/theme.ts` |
| Native bridge for JS | `src/native/habit.ts` |
| Screens | `src/app/index.tsx`, `src/app/unlock.tsx`, `src/app/face-unlock.tsx`, `src/app/onboarding.tsx` |
| Countdown helpers | `src/components/countdown.tsx` |
| Adult-domain blocklist | `src/data/blocklist.json` |
| Design tokens (colors, radii, shadows, type) | `src/constants/theme.ts` |
| Neumorphic component kit | `src/components/neumorphic/` |
| Floating 3-tab bar | `src/components/floating-tab-bar.tsx` |
| Tabs: Home / AI / Settings | `src/app/(tabs)/` |
| Browser Blocking screen | `src/app/browsers.tsx` |
| AI app + watched website UI | `src/app/(tabs)/apps.tsx` |
| AI settings hook (JS bridge) | `src/hooks/use-ai-monitoring.ts` |
| AI settings storage (native) | `HabitStore.kt` (`AiSettings`, `KEY_AI`) |
| Block overlay source badges | `BlockOverlay.kt` (`BlockSource`), `HabitGuard.onAiMatch` |
| AI debug session (frames + CSV + Download export) | `AiDebugSession.kt`, `HabitModule.exportAiDebugSession` |
| Settings tamper shield (zero-power) | `HabitAccessibilityService.scanTamperWindows` + `armTamperWatch`, `HabitGuard.onTamperDetected` |

## Native pieces

Part 1:

- `HabitAccessibilityService` — browser package gate, loaded-URL scan (URL bar only).
- `AdultFilter` — subdomain-aware domain blocklist, and the host of a real navigation.
- `HabitStore` — Keystore-encrypted preferences: protection state, unlock state, per-day
  attempt counts, lists.
- `HabitGuard` — block flow (Back, then Home if still blocked), overlay wiring.
- `BlockOverlay` — full-screen calm block screen drawn over the browser.
- `HabitForegroundService` — persistent notification, `START_STICKY`, 1 s unlock ticker.
- `BootReceiver` — restarts protection and re-arms unlock alarms after reboot / app update.
- `HabitDeviceAdminReceiver` — manifest receiver, activated only by Aggressive mode.
- `HabitModule` — the JS-facing API (snapshot, toggle, mode, unlock, lists, settings).

Part 2:

- `HabitUnlock` — the whole mode state machine, cooldown engine, rate limiting and challenge
  entry points.
- `CharacterChallenge` — SecureRandom printable-ASCII slabs (100/200/300), Fisher-Yates
  shuffled, verified natively, never persisted.
- `HabitAlarms` + `HabitAlarmReceiver` — `ELAPSED_REALTIME_WAKEUP` exact alarms (inexact
  fallback) so cooldown end / auto re-enable happen even if the process was killed.
- `HabitNotifier` — notifications for "cooldown finished" and "protection is back on".

Part 3:

- `HabitDeviceAdmin` — minimal device-admin helper (check, request, self-remove). The admin
  declares **no policies**: it exists only so Android confirms before Habit is uninstalled.
- `HabitWatchdog` — Aggressive-mode self-protection: checks the accessibility service and the
  device admin every 15 s, warns loudly when either is missing, and keeps a 15-minute backstop
  alarm armed.

Part 4 / 6:

- `FaceUnlock` — unlock method C session: start → live frames → complete. It only owns the
  session; detection lives in `HabitModule.analyzeFaceFrame`. `completeFaceUnlock` is
  refused without an active, unexpired session, then calls `HabitUnlock.completeFaceUnlock`
  to open a fixed 30-minute OFF window that restores the previous mode afterwards.
- `HabitModule.analyzeFaceFrame` — offline ML Kit face detection
  (`com.google.mlkit:face-detection`, model bundled in the APK): fast mode, all landmarks,
  eye-open classification. Returns `faceDetected`, `eyesOpen`, `eyesClosed`,
  `leftEyeProb`, `rightEyeProb` and a normalized geometric + colour `faceSignature`. The
  frame is downscaled, measured, recycled and its temporary file deleted, so no photo is kept.

## Mode state machine (native)

- OFF → ON: instant, from any mode.
- Normal → Strict: instant, protection turns on.
- Strict → Normal, Strict → OFF, or choosing Normal while Strict: refused by native until an
  unlock succeeds. JS routes these taps to the Unlock screen.
- Aggressive is refused in Part 2 (button is "coming soon").
- A successful unlock (A or B) ends Strict: mode becomes Normal and protection turns off.
- Timer unlock: mode becomes Normal + protection off **only at the end** of the cooldown; an
  OFF window of 10 minutes follows, then protection returns automatically in the previous
  mode (Strict).
- Turning protection back on during the OFF window is instant and cancels the pending restore.

## Aggressive mode (native rules)

- Selecting Aggressive requires the device admin to be active first (JS opens Android's
  activation dialog); once admin is active, raising to Aggressive is instant.
- Aggressive inherits every Strict rule: protection always ON; turning it off or lowering
  the mode is refused until an unlock (methods A or B).
- Turning Aggressive back to Strict is a *lower*, so it needs an unlock too.
- Unlock A from Aggressive: mode → Normal, protection OFF. Device admin stays active — it is
  a one-time grant, like Accessibility, so turning Aggressive back on is instant.
- Timer unlock from Aggressive: protection OFF only for the 10-minute window, then returns to
  Aggressive (admin is kept, so the restore works).
- Watchdog: while Aggressive, if the accessibility service or device admin is off, Habit shows
  a high-importance warning notification and a red banner on Home. The mode never silently
  downgrades — protection stays failing closed.
- The device admin only forces an uninstall confirmation. The Settings screens themselves
  are guarded by the Part 12 tamper shield, which applies to Strict as well as Aggressive.

## Clocks, reboots, alarms

Habit keeps its own clock (Part 15). **No timer or counter reads the wall clock**, so changing
Date, Time or Time Zone in Android Settings can neither shorten nor extend anything.

- `UnlockWindow` stores `savedRemainingMs` + `savedAtElapsed` + `savedBootCount`
  (`Settings.Global.BOOT_COUNT`). `HabitUnlock.remainingMs` subtracts only a monotonic
  `SystemClock.elapsedRealtime()` delta; a different boot session (or an elapsed value that
  went backwards) returns the persisted remaining value untouched, so a reboot can only pause
  a timer, never skip part of it.
- The same pair rules the auto-restart OFF window, the rate-limit pause (1 / 5 / 15 min) and
  the 12 s tamper stand-down; there is no `endWall` / `lockedUntilWall` any more.
- Daily counters use a persisted `DayClock` (`dayKey`, `anchorElapsedMs`, `anchorWallMs`,
  `bootCount`). While the phone stays on, a day is 24 monotonic hours from the anchor, so a
  date change cannot roll or wipe today's count. Across a reboot the wall date is trusted
  only forwards, so setting the clock back cannot resurrect an old day.
- Every tick persists the remaining value at most every 5 s (`PERSIST_INTERVAL_MS`).
- Alarms are `ELAPSED_REALTIME_WAKEUP` (`SystemClock.elapsedRealtime() + remainingMs`), never
  `RTC_WAKEUP`, so they are immune to clock changes. They do not survive reboot, so
  `BootReceiver` re-arms them from encrypted state.
- If the exact-alarm permission is unavailable, scheduling falls back to `setAndAllowWhileIdle`
  and the foreground-service ticker still applies the transition on time.
- Habit registers no `ACTION_TIME_CHANGED` / `ACTION_TIMEZONE_CHANGED` receiver: nothing in
  the app reacts to a clock change, because nothing in the app depends on one.

## Unlock methods

**A — character challenge**

- Slabs of 100, 200 or 300 printable ASCII characters; any one completed slab unlocks.
- Shown in monospace, chunked in groups of 10. Typed value is compared natively (whitespace is
  ignored); one wrong character fails immediately and a brand-new string is generated.
- JS blocks paste (large jumps), autocorrect, suggestions, autofill and text selection.

**B — timer**

- 3 hours minimum (1 minute in debug builds when the debug switch is on).
- Protection stays fully active during the cooldown; the countdown is shown and can be
  cancelled (cancelling keeps Strict on and unlocks nothing).
- At zero: notification, protection off, 10-minute OFF window, then automatic re-enable.

**C — two face checks**

- Started from the Unlock screen and enforced natively: a session must be started, and
  `completeFaceUnlock` is refused without an active, unexpired session.
- The screen captures a silent low-res frame every ~450 ms
  (`quality: 0.25, skipProcessing: true, shutterSound: false`) and sends its URI to
  `analyzeFaceFrame`, which runs the bundled offline ML Kit detector. No network, no ML
  service; each frame is deleted right after analysis.
- Person 1 must be seen with open eyes and then blink (“Face detected! Now blink slowly...”).
  A 2-second “Pass the phone to Person 2” pause follows, then Person 2 must blink too and
  their normalized face signature must differ from Person 1's, otherwise the screen shows
  “Same face detected — a second person must verify” and nothing is unlocked.
- Honest limit: Habit verifies two live, blinking, visually different faces — not the
  identity of the people. It cannot say *who* they are.
- Rate limiting still applies to starting a check; A and B stay available.
- Camera permission is requested on first use; recording audio and barcode scanning are
  disabled in the camera config.

**Rate limiting** — failed character attempts are counted (counts only, no typed text logged).
Consecutive failures pause new attempts: 1 minute after 3, 5 minutes after 5, 15 minutes after
8. Counters reset on success. The cooldown method is never rate-limited, so there is no
permanent lock-out.

**Debug-only tools** (visible only when the app is debuggable, refused in release builds):
"Short cooldown" (60 s) and "Exit Strict now".

## AI Visual Scanner Architecture

The UI, settings, storage and the on-device engine for AI monitoring are all built. This
section lists the surface area and the rules the engine keeps.

### What already exists

- **Persistence (native).** `HabitStore.AiSettings` is stored encrypted under `KEY_AI` as
  `{ enabled, sensitivity: "low"|"balanced"|"high", watchedApps: [packageName, ...],
  watchedDomains: [hostname, ...] }`. `HabitStore.aiSettings(context)` reads it;
  `setAiMonitoringEnabled`, `setAiSensitivity`, `setAiWatchedApps` and
  `setAiMonitoredDomains` write it and fire `onStateChanged`. The value is also included in
  every `getSnapshot()` result under `"ai"`.
- **JS bridge.** `src/native/habit.ts` exposes `getAiSettings`, `setAiMonitoringEnabled`,
  `setAiSensitivity`, `setAiWatchedApps`, `setAiMonitoredDomains` and `normalizeDomain`;
  `src/hooks/use-ai-monitoring.ts` is the single screen-facing hook and re-reads the
  settings on native state changes.
- **UI.** AI tab (`/apps`): master panel with the master switch, **Apps** / **Browser**
  mode boxes, the app list (search, ALL / SELECTED, per-app checkboxes), the watched-website
  editor (domain input, quick-add chips, `• AI WATCHING` rows) and the Live AI scanner
  status card. Home shows an **AI Monitoring** summary card with the same switch that opens
  the AI tab. Settings tab: AI detection sensitivity selector. Block overlay supports both
  source badges.
- **Block screen sources.** `BlockOverlay.kt` now takes a `BlockSource`:
  `BlockSource.BROWSER` renders `• BROWSER`; `BlockSource.ai(appLabel)` renders
  `• AI • TELEGRAM` (app label uppercased). Browser text still says “closed this page”;
  AI text says “closed this screen”.

### The engine (implemented, Part 7–8)

1. **`AiVisualScanner.kt`** owns both models (TFLite `Interpreter` with XNNPACK + fp16, and
   ONNX `OrtSession`), one reused input buffer each, and a loop with at most one frame in
   flight: one screenshot and one full classification every 1000 ms, never slower (no
   pixel-diff gate, no adaptive slow-down — both are gone). Tunables live in
   `AiCascadeConfig.kt`. Nothing is written to disk; buffers and bitmaps are closed or
   recycled in `finally`, and `isProcessing` is always released there so the next tick can
   never wedge on a stuck frame.

   The tick itself is lossless (Part 35): a tick that lands a few milliseconds before the
   interval has really elapsed waits out exactly the remainder (`+ 8 ms` slack) instead of
   dropping the frame — previously that early tick cost a whole extra second — and a tick
   that finds a frame still in flight retries 120 ms later instead of a full second, so the
   next capture starts the moment the previous one is released.
2. **Hook point** — `HabitAccessibilityService.updateAiScanner(pkg)` runs for every accepted
   event (window state changed, windows changed, content changed, text changed, scrolled),
   because a monitored app can become visible without a window-state change. The router
   starts the loop when protection is on, AI monitoring is enabled and the package is in
   `monitoredAppPackages`. The foreground package is resolved from the event and
   `rootInActiveWindow` while ignoring transient overlays (SystemUI shade / volume panel,
   soft keyboards, Habit itself) and is latched, so pulling down the notification shade or
   opening a keyboard inside a watched app never stops the loop. Once armed, the loop is
   only stopped by an explicit `TYPE_WINDOW_STATE_CHANGED` that switches to Habit, the
   launcher or another unselected app — a momentarily empty `service.windows` or a null
   `rootInActiveWindow` during video playback is not an app switch and never stops it.
3. **Capture** — `AccessibilityService.takeScreenshot()` (Android 11+/API 30) on the default
   display while the screen is interactive. The frame is copied from the hardware buffer to
   ARGB_8888 and cut into top, centre and bottom squares of the app's media viewport.
   `FLAG_SECURE` windows are the honest “protected screens” limit.
4. **Classification** — three overlapping squares inside the app's **central media viewport**
   (Part 36): the top 14% (status bar + app header with the circular profile avatar), the
   left 18% (chat-list / message avatar gutter) and the right 4% (scrollbar) are cropped
   away, so a chat list full of small circular avatars is never what gets scored. Stage 1
   (NSFW MobileNetV2, `FLOAT32 [1,224,224,3] -> [1,5]`) scores
   `Porn + Hentai + sexyWeight*Sexy` (`0.80` high and balanced, `0.30` low). A tile is
   **positive** when it reaches combined `0.38`, `Porn + Hentai` `0.20`, `Sexy` `0.48` or
   NudeNet `s_nude_max` `0.20`; stage 2 (NudeNet 320n, `FLOAT32 [N,3,H,W] -> [N,22,A]`) is
   additive only, runs on tiles that crossed the 0.05 / porn 0.015 gate, and ignores every
   box narrower or shorter than 18% of the crop side (58 px of 320) or smaller than 4% of
   the crop area, so icons, emoji and avatars never count. A block is **instant**:
   `AiCascadeConfig.CONFIRM_FRAMES` is `1`, so the frame that scores positive closes the app
   (a fast scroll past 18+ media and a two-second clip are never cleared by the next normal
   screen), while the media-viewport crop, the box filter and the skin / Hentai gates are
   what keep avatars and chat lists from scoring positive at all. There is no pixel-diff gate
   and no frame is ever skipped.
5. **Verdict** — `HabitGuard.onAiMatch(context, "<pkg>:ai-screenshot", appLabel)` keeps the
   5-second dedupe stable, shows `• AI • APP`, presses Back before the overlay takes focus,
   and falls back to Home when the overlay was refused. A refused capture is not swallowed
   either: `onScreenshotRefused(pkg, code)` hands the FLAG_SECURE refusal of a browser frame
   to the private-tab guard (Part 35), so the secure-window layer keeps running even while
   the cascade owns Android's one-per-second screenshot quota.
6. **Diagnostics** — `getAiScannerStatus` / `testAiModels` / `canDrawOverlays` stay on the
   bridge, but the Apps tab has no debug card any more (Part 36): its only extra surface is
   the compact overlay-permission fix banner, like Home. The persistent notification keeps a
   clean production line (`Watching Telegram • AI protection on`, or
   `AI Model Error: <reason>` when a model cannot load) and never the per-second
   `mob` / `nude` numbers. Never let a model or screenshot failure disappear into a log line
   again.
7. **Lifecycle** — models load lazily on the scanner thread (retried every 15 s after a
   failure), and `release()` closes the interpreter/session when the accessibility service
   goes away or `HabitGuard.detach` runs.

### No calibration mode (Part 36)

The Part 9 debug recorder is gone: no `dryRunMode` / `debugRecordingEnabled` field exists in
`AiSettings`, every captured frame is analysed exactly like production and a detection
blocks. `HabitStore.init` wipes any `dry_run_mode` / `dry_run` / `debug_recording_enabled` /
`debugRecordingEnabled` / `debugDryRun` key an older build left behind, so the scanner can
never stay stuck in a non-blocking mode, and `clearAiDebugSessionDir` deletes the old
`ai_debug_session` frames and CSV on every start and on accessibility reconnect.

### Aggressive accuracy + power gates (Part 10)

12. **No static gate (Part 34)** — the 16x16 pixel-diff comparison, `skippedFrames` and
    `STATIC_*` tunables are deleted. Every tick screenshots and classifies, so a still
    explicit image is re-scored each second instead of waiting for the screen to change.
13. **No adaptive timer (Part 34)** — `RELAXED_*` / `ADAPTIVE_*`,
    `AiVisualScanner.noteUserActivity()` and the 2200 ms slow-down are deleted. The interval
    is exactly `CAPTURE_INTERVAL_MS` (1000 ms) for as long as a watched app is in front.
14. **No text trap (Part 36)** — the Part 10 `scanWatchedAppText` node-text trap and its
    adult keywords are deleted. A watched app is judged by its pixels only, so scrolling a
    chat list past channel / group titles can never block; there is no `<pkg>:ai-text`
    verdict any more, and the block screen is only ever driven by a screenshot verdict.

### Watched websites (Part 11)

15. **Storage + bridge** — `AiSettings.monitoredDomains` holds normalized lowercase hosts
    (`web.telegram.org`). JS normalizes every input (`https://www.X.com/a` → `x.com`) and
    `HabitStore.setAiMonitoredDomains` normalizes again, so no junk can be persisted.
    Removing a site while Strict/Aggressive is locked is refused natively; adding is always
    instant (same rule as watched apps).
16. **Arming** — for a watched browser, `HabitAccessibilityService.updateAiScanner` reads
    the URL bar host (on a 500 ms throttle) and compares it with `monitoredDomains` through
    `AdultFilter.monitoredDomainFor` (subdomain-aware, so `telegram.org` covers
    `web.telegram.org`). A match starts `AiVisualScanner.start(service, pkg, domain)`; a
    non-matching host, leaving the browser, protection off or AI off stops the loop. If the
    URL bar is empty while a page loads, a loop that already belongs to that browser is
    kept (fail closed).
17. **Badge** — a browser hit blocks through the normal `HabitGuard.onAiMatch` flow with
    the source `BlockSource.ai(domain.uppercase())`, so the block screen says
    `• AI • TELEGRAM.ORG` instead of an app name; app hits keep the app label.

### Settings tamper shield (Part 12–13)

An instant, zero-screenshot guard that keeps the user out of the Android Settings that would
end protection. No screenshot, no model, nothing captured or stored.

1. **When it is armed** — `HabitGuard.tamperShieldActive`: protection is ON in **any** mode
   (Normal included, because Normal can run protection too), or `mode != normal` while a
   Strict/Aggressive cooldown is still running. Only a Normal-mode OFF window leaves Settings
   alone. Unreadable state fails closed.
2. **Cost** — node text only, and only while the front package is a Settings package:
   `com.android.settings` (plus `*.settings` variants), `com.miui.securitycenter`,
   `com.google.android.packageinstaller`, `com.miui.packageinstaller` (`isSettingsPackage`).
   Nothing is throttled inside them.
3. **Polling** — `armTamperWatch`: the first Settings event scans at 0 ms, repeats at
   80/180/300/500 ms and starts a 100 ms `Handler` loop that keeps scanning while a Settings
   package is in front. The loop’s first tick outside Settings stops it, so nothing polls
   anywhere else. The watch also arms from any event whose *front window* is Settings (an
   event can be attributed to SystemUI or the launcher) and from `onServiceConnected`.
4. **Deep multi-window scan** — `scanTamperWindows` walks every `service.windows` root of a
   Settings package plus `rootInActiveWindow`, reading `text` and `contentDescription`, with a
   6 000-node / depth 60 runaway guard instead of a page-sized cap, because “Turn off Habit?”
   is a separate dialog window.
5. **Triggers (case-insensitive)** — `Use Habit`, `Habit shortcut`, `Turn off Habit`,
   `Habit blocks adult websites`; a tap on a Habit row while the window shows
   `Accessibility` / `Downloaded apps`; Habit’s device-admin page by `Deactivate this device
   admin` / `Remove admin` (blocked on entry); a tap on `Force stop`, `Uninstall`, `Delete`,
   `Clear data`, `Clear all data`, `Clear cache`, `Manage space`, `Reset`, `Deactivate` or
   `Remove admin` while Habit’s App info / Storage page is open; and its confirmation bottom
   sheet (`Force stop?`, `If you force stop`, `Misbehave`, `Clear all data?`, `All of this
   app’s data`, `Deleted permanently`, `Clear cache?`, `Do you want to uninstall`, …).
   Habit’s plain App info page is deliberately allowed — buttons being visible is not
   tampering — so App permissions, Notifications, Power and the `⋮` menu (`Allow restricted
   settings`) stay reachable. `isHabitAppInfoContext` is derived from all open Settings
   windows, because the confirmation dialog in front may not repeat the app name.
6. **Grace window** — `HabitModule.openBatterySettings` / `openAutostartSettings` /
   `openAppDetails` still mark `HabitStore.markTamperGrace` (`TAMPER_GRACE_MS`, 12 s) before
   starting the intent. The App info page no longer needs it; destructive taps and dialogs
   are refused whether or not it is active.
7. **Kick-out** — `HabitGuard.onTamperDetected` shows the opaque `BlockOverlay` with the
   `• TAMPER SHIELD` badge first, at 0 ms, so the switch under the finger is covered, then
   fires four escape pulses at 0/80/180/320 ms, each one BACK, BACK, HOME. The tamper shield
   swallows BACK itself so a pulse can never dismiss it. One kick-out per 400 ms.
8. **Event type** — the accessibility XML declares `typeViewClicked` (Part 12). After
   installing an APK with that change the service must be switched off and on once.

### Incognito / private tab blocker (Part 14, tuned with the Part 30 dump, Part 32)

The one browsing mode the URL filter cannot see: a private tab has no readable URL, so a
signed-out page would render untouched. Detection is two live layers — the exact native
private-tab ids and sentences captured on HyperOS with the temporary node-tree X-ray, plus a
`FLAG_SECURE` screenshot refusal for a private tab that has navigated to a real site — so a
normal session is never touched: an open `⋮` menu, Chrome’s home “Incognito” chip while it
is merely visible, a normal home page and a page that happens to contain the word all do
nothing. Nothing is stored beyond the existing attempt counter, and text inside a WebView is
never read.

1. **Storage + bridge** — `AiSettings.incognitoBlockingEnabled` (default `true`) is stored
   encrypted under `KEY_AI`. `HabitStore.setIncognitoBlockingEnabled` allows ON in every mode
   and refuses OFF while `isMonitoringLocked` (protection ON in Strict/Aggressive), so JS can
   never lower the lock. It is in `getSnapshot()` under `ai` and as a top-level
   `incognitoBlockingEnabled`, in `src/native/habit.ts` and in `useAiMonitoring`.
2. **Layer 2 (primary) — the verified private-tab chrome** — `scanPrivateModeWindows` walks
   every browser window root plus `rootInActiveWindow` on `TYPE_WINDOW_STATE_CHANGED`,
   `TYPE_WINDOWS_CHANGED` and after a click on browser chrome (a tap inside a WebView is not
   a trigger), with a 2 000-node / depth-60 / 200-children runaway guard. It stops at every
   WebView / GeckoView (page text is never read) and only reads `isVisibleToUser` nodes.
   Signals, all captured from real Chrome and Brave private tabs on HyperOS:
   `PRIVATE_VIEW_IDS` (`:id/new_tab_incognito_icon`, `:id/new_tab_incognito_container`,
   `:id/incognito_ntp_content`, `:id/incognito_badge`, plus the vendor-only
   `:id/location_bar_incognito_badge` and `:id/secret_mode_badge`) and `PRIVATE_STATE_LABELS`
   (`you've gone incognito`, `leave no trace on your device`, `this is a private tab`).
   Labels are normalized (lowercase, collapsed whitespace, typographic apostrophes folded,
   trailing `…` / `.` / `›` removed) and matched exactly; `new private tab` is accepted only
   on a `FrameLayout` container or the window root, so the menu row that opens one is never
   a hit. The bare words `incognito` and `private` are deliberately absent, which is what
   keeps Chrome’s home page safe.
3. **Layer 1 — the `FLAG_SECURE` refusal** — a private tab is a secure window, so
   `takeScreenshot` is refused even after the empty new-tab page is replaced by a site where
   the ids no longer render. `armPrivateProbes` queues three probes at +900 / +2000 /
   +3200 ms after every browser window change and every chrome tap (and 0/900/2000/3200 ms
   for the browser already in front when the service connects), each queued past Android’s
   1 150 ms screenshot gap and cancelled by a newer burst. A probe runs only while the same
   browser is in front and the screen is interactive. `ERROR_TAKE_SCREENSHOT_SECURE_WINDOW`
   (Android 14, 6) always blocks; HyperOS / MIUI’s error 2 blocks only after a successful
   capture in the same service session, because error 2 is also the code for a missing
   `canTakeScreenshot` grant and blocking on it blindly would close normal pages. Since
   Part 34 that proof no longer waits for luck:   `proveScreenshotAccess` captures once 800 ms
   after the service connects (and retries from any non-browser app, at most 30 times), and
   every frame the AI cascade captures reports through `onScreenshotCaptured()`, so a code 2
   inside Chrome or Brave is a real private tab and BACK + HOME + `• INCOGNITO BLOCKED` fire.
   Since Part 35 the cascade's own refusals are part of the layer: `onScreenshotRefused`
   turns the secure-window code of a browser frame into the same block, and the foreground
   ticker runs `pollIncognitoGuard` once a second — a screenshot-free walk of the browser in
  front for the private ids and sentences — so a tab swapped inside the same activity with
  no accessibility event still cannot survive a second. A browser with no normal mode only
  blocks while it really owns the screen, so a stale front-browser latch can never kick the
  user out of the app they opened next.
4. **Layer 3, browser scope** — every installed browser comes from `PackageManager` (cached,
   refreshed on package changes, `<queries>` intent declared). Firefox Focus and Tor
   Browser have no normal mode, so entering them blocks immediately.
5. **Block** — `HabitGuard.onIncognitoDetected` (1.5 s cooldown) records one attempt, then
   fires BACK + HOME and shows `BlockOverlay` with `• INCOGNITO BLOCKED` and “Incognito &
   private tabs are blocked by Habit.”
6. **UI** — the AI tab’s Browser box starts with a raised 24 dp `NeuCard` (44 dp amber
   eye-off tile, switch) whose OFF tap routes to `/unlock` when locked. `/apps?tab=browser`
   is applied on focus and cleared, so the link works every time. Settings now opens with an
   **AI** section (sensitivity, AI Visual Protection counts) and a **BROWSER** section
   (incognito switch, watched-site count plus the amber “Add Site →” that opens
   `?tab=browser`, and Protected Browsers opening `/browsers`).
7. **Honest limits** — the node tree catches every private tab whose chrome is rendered
   (Chrome, Brave, Edge and the other Chromium builds, plus Firefox / Samsung secret mode),
   and the `FLAG_SECURE` refusal catches a private tab that has navigated to a loaded site
   with no private chrome left on screen. The refusal depends on `canTakeScreenshot` being
   granted to the connection, so after installing a new APK the service must be switched off
   and on once; until a capture succeeds, error 2 only logs. A browser that exposes neither
   private chrome nor a secure window (an exotic build doing neither) is the remaining gap.

### Split-screen & floating windows (Part 15)

A watched app or site can be visible while another window owns the focus, so the router no
longer trusts `rootInActiveWindow` alone.

1. **Visibility** — `HabitAccessibilityService.watchedWindow(ai)` walks every visible
   `service.windows` entry (skipping accessibility overlays, Habit itself and SystemUI). A
   window is watched when its package is in `monitoredAppPackages` — or, for a browser, when
   that window's own URL bar matches `monitoredDomains` via `browserHostFor` +
   `AdultFilter.monitoredDomainFor`; an unreadable URL bar keeps an already-armed loop (fail
   closed). The focused window wins, otherwise the largest watched one.
2. **Bounds** — the window's `getBoundsInScreen` rectangle goes to
   `AiVisualScanner.start(service, pkg, domain, bounds)` and is refreshed while the loop runs
   (same package/domain = rect update only, so the frame history is kept).
3. **Crop plan** — `AiVisualScanner.planTiles`: a window covering >= 80% of both axes is the
   full-screen case (the classic three overlapping squares over the central media viewport).
   Anything smaller is cropped to the window, its top 10% title bar dropped, and covered by
   ONE square tile when `max/min <= 1.45`, otherwise two overlapping squares along the long
   axis. Nothing outside the window is ever classified, so a floating window costs a third of
   the full-screen inference work.
4. **Block** — a hit from a partial window calls `HabitGuard.onAiMatch(..., multiWindow =
   true)`, which fires BACK (closes the floating window / leaves the split) *and* HOME before
   `BlockOverlay`, so both views are gone.
5. **Limit** — a `FLAG_SECURE` window exposes no root, so a fully secure floating window can
   be neither identified nor screenshotted. That is the honest ceiling of this feature.

## Rules to keep

- On-device only. No screenshots, embeddings or classifications leave the phone.
- The AI verdict is advisory input to the native block flow; JavaScript can never force a
  block or write protection state.
- Settings storage is already final. If new tuning is needed later, add fields to
  `AiSettings` with defaults, not a second store.

## Status

- [x] Part 1 — foundation, Normal mode, blocking, attempts, onboarding.
- [x] Part 2 — Strict mode, unlock methods A and B, rate limiting, debug tools.
- [x] Part 3 — Aggressive mode + device-admin self-protection (watchdog, admin requirement).
- [x] Part 4 — unlock method C: two face checks (camera + offline face detection).
- [x] Part 5 — design system “C10 Soft Black & Amber”: fonts, theme tokens, neumorphic kit,
  floating 3-tab navigation, Home/Apps/Settings screens, AI monitoring UI + native settings
  storage, block overlay source badges.
- [x] Part 6 — unlock method C with real offline ML Kit face + blink detection, live frame
  loop, two-person signature check.
- [x] Part 7 — on-device AI screenshot cascade (both models, lifecycle, overlay sources).
- [x] Part 8 — AI reliability: all-app event routing, centre tile, verified tensors,
  compressed-asset fallback, overlay fallback + `SYSTEM_ALERT_WINDOW`, live notification
  diagnostics and the AI-tab status card with a model self-test. (The card was removed in
  Part 36; the bridge calls it used stay.)
- [x] Part 9 — AI debug session recorder: every frame as a JPEG + CSV row (both stages on
  all three tiles), dry-run logging, one-tap CSV + ZIP export into `Download/` via
  `MediaStore`, and a clear button. (Removed again in Part 36: production only, no dry-run
  switch and no debug card.)
- [x] Part 10 — accuracy and battery: stage 1 blocks on its own (NudeNet can no longer veto
  it), NudeNet runs only on gated tiles, XNNPACK + fp16 on the TFLite interpreter, and the
  instant text/emoji trap inside watched apps. (Its 16x16 pixel gate and 2.2 s battery
  saver were removed again in Part 34: both skipped frames that mattered, and its text trap
  was removed in Part 36 so chat-list titles can never block.)
- [x] Part 12 — Settings tamper shield: Strict/Aggressive kick the user out of Habit's
  accessibility toggle and app-info / clear-data / uninstall / device-admin screens from the
  node tree only (zero frames), with a 12 s battery/autostart grace window, `• TAMPER SHIELD`
  block badge and `typeViewClicked` in the accessibility XML.
- [x] Part 13 — the shield never misses a Settings screen again: untrottled scanning in every
  protected mode, a 100 ms poll while a Settings package is in front (stopped anywhere else),
  follow-up scans at 80/180/300/500 ms, a deep walk of all Settings windows (text +
  contentDescription), the shield shown before the escape pulses, and BACK×2+HOME repeated four
  times with the shield swallowing BACK.
- [x] Part 11 — AI monitoring UI + watched websites: middle tab renamed to AI with a
  four-point sparkle, Home AI summary card, AI tab master panel with Apps/Browser mode
  boxes, domain add/quick-add/remove list, `monitoredDomains` in encrypted storage and the
  bridge, browser-URL arming of the screenshot scanner, and per-domain `• AI • DOMAIN`
  block badges.
- [x] Part 15 — split-screen / floating-window monitoring with smart bounds cropping (every
  visible window is inspected, the watched window's own rectangle is cropped and classified
  with one or two tiles) and Habit's own monotonic clock: no wall-clock timer, no RTC alarm,
  boot-session-aware remaining values and a monotonic 24-hour day counter.
- [x] Part 14 — Incognito / private tab blocker: `incognitoBlockingEnabled` in encrypted
  storage with a native Strict/Aggressive lock on turning it off, private-tab detection in
  every watched browser (rewritten without screenshots in Part 28), BACK + HOME plus a
  `• INCOGNITO BLOCKED` block screen, the AI tab’s incognito card, `?tab=browser` routing,
  and the new AI / BROWSER sections on Settings.
- [x] Part 16 — Clean streak counter: `StreakState` in encrypted storage (`currentMs`,
  `bestMs`, monotonic anchor + boot session), accrued by `HabitUnlock.tick` only while
  protection is ON with no OFF window, reset by every counted block and by protection
  turning OFF, exposed as `currentStreakMs` / `bestStreakMs` in `getSnapshot()`, and shown
  as the amber “Clean streak” Home card with milestone pill and best record.
- [x] Part 17 — Reliable AI app + browser monitoring: strict 2-screen confirmation
  (positive Frame 1 flags, positive Frame 2 blocks, safe Frame 2 clears) with the pixel gate
  disabled while confirmation is pending; crash-proof normalized tile crops (top 12% header
  and leftmost 15% avatar strip excluded); latched foreground package that ignores transient
  overlays; and a latched watched browser domain that survives a hidden URL bar until a new
  non-matching URL is read, plus flexible root-domain / `t.me` alias matching.
- [x] Part 18 — Tamper-shield refinement for Habit’s App info page: opening App info,
  Storage, Permissions or Notifications is allowed (visible buttons no longer trigger the
  shield), while a tap on Force stop / Uninstall / Delete / Clear data / Clear all data /
  Clear cache / Manage space / Reset fires the 0 ms overlay + BACK + HOME kick-out, and a
  destructive confirmation bottom sheet is caught from the dialog wording. Accessibility
  and device-admin deactivation screens stay blocked on entry.
- [x] Part 19 — AI monitoring works again: the proven high-sensitivity thresholds are back
  (combined `0.38`, explicit `0.20`, sexy `0.48`, NudeNet `0.20`, with an instant block at
  `0.65` / porn `0.40` / nude `0.40` on Frame 1), full-width three-square crops trimming only
  the top 8%, the 6%-side NudeNet box filter, a 0.05 / 0.015 / 0.05 stage-2 gate, and a
  foreground latch that only an explicit app switch can stop (empty `service.windows` during
  video no longer kills the scanner). The notification shows
  `Watching <app> • Frame #N • mob: … • nude: …` or `AI Model Error: …`, and CI fails the
  build unless both model files exist at their real sizes before Gradle runs.
- [x] Part 20 — Incognito detection can no longer false-trigger on a normal tab: the walk
  stops at every WebView / GeckoView node and skips invisible nodes, clicks must exactly
  match a native private-mode menu label outside a WebView, view-id hits are limited to
  visible private views (toggles only when selected / checked), and the empty-tab sentences
  are exact matches that only count when no WebView is visible. A GitHub commit title
  mentioning “Incognito” or “private tabs” is now just page text.
- [x] Part 21 — Three-layer private-tab guard: the FLAG_SECURE screenshot probe (a secure
  window refusal or a >98% pure-black central viewport blocks, at most once per 1.2 s on
  tab / window changes), click interception that also reads the clicked row's child
  TextViews, and the Chromium tab-switcher rows (`search your incognito tabs`, `close all
  incognito tabs`), all still strictly outside WebView content.
- [x] Part 21 also removed the last dead UI files (`protection-toggle.tsx`,
  `use-theme.ts`) and confirmed the single-Kotlin-package layout: `expo prebuild --clean`
  generates exactly one service / receiver entry per class, all under
  `com.payjoy.status`, and never copies `design-screens/` or `scripts/` into the APK.
- [x] Part 22 — Incognito blocking actually runs while the user browses: a continuous
  browser watchdog (node walk ~1 s, `FLAG_SECURE` probe ~1.2 s) keeps the
  guard alive when Chrome swaps tabs inside the same activity without an event; every
  visible native node's text **and** contentDescription outside any `WebView` is matched,
  the extra private-mode lines (`now browsing privately`, `turn on/off secret mode`, …) are
  included, and `setIncognitoBlockingEnabled` commits, re-checks the window in front at
  once and returns the updated snapshot so the switch always shows the stored value.
- [x] Part 23 — The private-tab guard can no longer be defeated by a quiet browser or a
  refused accessibility root: the watchdog wakes every 1000 ms for as long as protection
  and the switch are on and never stops itself on an empty window list, it remembers the
  last browser in front (cleared by any other real app) so the `FLAG_SECURE` probe keeps
  running inside a secure private window, private-mode sentences and tab-switcher rows are
  decisive even when a WebView exists beside the chrome, a click with no source node still
  matches an exact event label, and the incognito attempt counter no longer sits behind the
  5 s duplicate window (the 1.5 s kick-out cooldown is the only limit). Turning the switch
  off and on re-arms the loop, drops every throttle and re-checks the window in front at
  once; the JS bridge reads the persisted value back if a write fails, so the switch can
  never show a value the store does not have.
- [x] Part 25 — Three fixes. (1) AI false positives on dark-mode UIs: every 224x224 stage 1
  tile now measures its skin-tone pixel ratio, a tile below `SKIN_MIN_RATIO` (0.06) can only
  be flagged by NudeNet at `>= 0.35`, and `Hentai` alone needs `>= 0.65` or NudeNet
  `>= 0.25`, so `github.com` in dark mode is safe. (2) Device admin is a permanent one-time
  grant: unlocking or finishing a cooldown no longer calls `removeActiveAdmin`, and the
  Aggressive sheet/Home/configure screens skip the activation prompt when it is already
  active. (3) Private-tab blocking is browser-agnostic: installed browsers come from
  `PackageManager.queryIntentActivities(http VIEW)` (cached, refreshed on package changes,
  `<queries>` intent declared), the 1 s `FLAG_SECURE` probe blocks immediately on error 2 or
  6, and Firefox Focus and Tor block on entry. (Part 26 replaced the native chrome
  vocabulary with the empty private-page sentences only.)
- [x] Part 24 — The `FLAG_SECURE` probe now honours the refusal vendor builds actually
  return: besides error 6 (`ERROR_TAKE_SCREENSHOT_SECURE_WINDOW`) a secure window refused
  with error 2 (`ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS`, HyperOS / MIUI) blocks the
  tab too — but only after a probe of an ordinary browser page has succeeded in the same
  service session, so a genuinely missing `canTakeScreenshot` capability can never block
  normal pages (it logs the fix instead: toggle the service off and on). The node walk also
  descends into containers that HyperOS reports as invisible instead of dropping their
  visible children, which is where a native incognito badge can hide.

- [x] Part 26 — Three QA bugs. (1) The floating dock gives every tab an equal `flex: 1`
  segment that stretches its pill to the full third, so `Home`, `AI` and `Settings` render
  in full in both states. (2) Browser blocking reads only the URL bar of a page that has
  actually loaded, never the page text, window title, event text or a search query, and it
  stops entirely while the browser's own URL / search bar is focused or a
  `TYPE_VIEW_TEXT_CHANGED` arrives, so typing `xhamster` or searching it is allowed and
  only `xhamster.com` itself blocks; keyword matching is gone end to end
  (`AdultFilter`, `HabitStore`, the `publishDomains` bridge, `keywords.json`). (3) Incognito
  detection is two strict signals only — the `FLAG_SECURE` refusal and the full empty
  private-page sentences — with every click/menu-label/view-id/short-token check deleted, so
  Chrome's `Incognito` home chip and Brave's `New Private tab` menu row never block.
- [x] Part 27 — The private-tab guard is now pure event-driven `FLAG_SECURE`: every text,
  node, view-id and empty-page-sentence check is deleted, so only the screenshot refusal
  (error 6, or error 2 on HyperOS / MIUI) can block. One probe is sent on a browser
  `TYPE_WINDOW_STATE_CHANGED` and one 450 ms after a `TYPE_VIEW_CLICKED` on chrome outside
  a WebView; the continuous 1 s watchdog and the pure-black bitmap analysis are gone, so a
  normal page costs no probes while it is read or scrolled. A probe that lands inside
  Android's 1 s screenshot limit is queued for `lastScreenshotAt + 1150 ms` (and an error 3
  retries once), so a fast ⋮ → “New Private tab” tap is never missed; a follow-up probe
  1200 ms after a block confirms the user left private mode. The dock gives every tab a
  zero-basis `flexGrow` third, a stretched pill, a 15 dp icon and a 10.5 pt label, so
  `Home`, `AI` and `Settings` always render in full.
- [x] Part 28 — Screenshot-free private-tab guard: the `FLAG_SECURE` probe, its handler,
  its constants and every screenshot call are deleted from `HabitAccessibilityService` after
  the probe proved unreliable on HyperOS (no refusal on a real private tab, error 2 shared
  with a missing capability). Detection is now three node-tree layers — a normalized tap on
  a private-mode entry point (reading `event.text` / `contentDescription` even when
  `event.source` is null, which is what a `⋮` popup row delivers), one capped walk of
  browser chrome for labels / view ids / selected tab-model nodes that only exist in
  private mode, and the always-private browsers. Nothing polls, nothing is captured, and a
  page's own words are never read.
- [x] Part 29 — One Android package everywhere: `app.json` now installs the app as
  `com.payjoy.status`, the 19 Kotlin files moved from `java/com/payjoy/status/habit/` to
  `java/com/payjoy/status/` (nothing was copied, and the old `habit` directory is gone), and
  the package declaration, `build.gradle` `namespace` / `group`, `expo-module.config.json`,
  the config plugin's `KOTLIN_PACKAGE` and the alarm action strings all use
  `com.payjoy.status`. The tamper shield and the transient-overlay check no longer hard-code
  any app id: they compare against the running `packageName`. No `com.habit.guardian`
  reference exists anywhere in the tree.
- [x] Part 32 — The verified private-tab blocker is back and the diagnostic logger is gone.
  `habit_browser_dump.txt`, the `=== EVENT:` dump writer and its node walk were deleted;
  `PRIVATE_VIEW_IDS` now holds Chrome's and Brave's real private ids
  (`new_tab_incognito_icon`, `new_tab_incognito_container`, `incognito_ntp_content`,
  `incognito_badge`) and `PRIVATE_STATE_LABELS` the real sentences ("You've gone
  Incognito", "Leave no trace on your device", "This is a private tab", with "New private
  tab" accepted only on a FrameLayout / window root). The `INCOGNITO_DIAGNOSTIC_BYPASS`
  switch is gone, so BACK + HOME and the `• INCOGNITO BLOCKED` screen fire again, and the
  staged `FLAG_SECURE` probe (+900 / +2000 / +3200 ms, error 6 always, vendor error 2 after
  a proven capture) covers a private tab that navigated away from its new-tab page. Nothing
  broad like "incognito" is ever matched, so a normal Chrome home page stays untouched.
- [x] Part 33 — Accuracy restored, no confirmation wait. The strict 2-screen rule and its
  `consecutivePositiveFrames` counter are gone: one positive frame (combined `0.38`,
  `Porn + Hentai` `0.20`, `Sexy` `0.48`, NudeNet `0.20`, with the skin / Hentai gates still
  applied) blocks on the spot, so a scroll-past or a two-second clip can no longer be
  cleared by the next frame. The HyperOS screenshot wedge is cut from 5 s to
  `FRAME_TIMEOUT_MS = 800` via a main-thread `frameWatchdog` that abandons the frame on
  time, releases the in-flight lock, drops the pixels and puts the loop back on the 1 s
  rhythm; a capture generation makes every late callback stale, so it can neither be
  analysed out of order nor clear the next capture's lock, and `start` / `stop` invalidate
  any frame they inherit. Crops kept a full-width layout; Part 34 then removed the last 8%
  trim. `INCOGNITO_DIAGNOSTIC_BYPASS` no longer exists — the verified private-tab guard and
  its `FLAG_SECURE` fallback stay as described in Part 32.
- [x] Part 38 — Brave is blocked again, in a normal tab and in private mode. A loaded URL
  was being swallowed as “still typing” because Chromium keeps `:id/url_bar` focused after
  Enter (`browserUrlBarFocused` is gone): only a keystroke in the last 1.5 s
  (`lastUrlBarEditAt`, recorded from top-bar `TYPE_VIEW_TEXT_CHANGED` outside a WebView)
  pauses the scan, so `xhamster.com` blocks the moment the page loads while typing or
  searching still never does. Chrome's `:id/url_bar` is now listed before its stale
  `:id/origin` status node. Private mode gained the tap that opens it:
  `isPrivateTabEntryTap` matches only a `TYPE_VIEW_CLICKED` whose row reads `new private tab`
  / `new incognito tab` / `new secret tab` / `new inprivate tab` (reading `event.text` even
  with no source, and only while the browser really is on screen), blocks at once and arms
  the staged probes; `close all private tabs` / `close all incognito tabs` joined the
  private-mode sentences. Layer 1 now also catches the HyperOS answer to a `FLAG_SECURE`
  window: a *successful* capture that is pure black across a sampled grid
  (`secureFrameIsBlack`, buffer closed and bitmap recycled in `finally`) is a private tab,
  not a normal page. `CONFIRM_FRAMES` is back to `1`, so the first positive AI frame blocks
  again, and Home's misleading “Watching 4 browsers” now reads “Every installed browser”.
- [x] Part 45 — Blocking works on the 1st, 2nd and 10th attempt. `StayFocusedBrowserEngine`
  lost the event queue and the `habit-sf-url` worker, because Android recycles an event and
  seals its source node the moment `onAccessibilityEvent` returns: the worker saw
  `event.source == null` for nearly every event, dropped it, and `H` was never updated. Now
  (1) `offer()` reads the bar **synchronously on the callback thread**, inside
  `onAccessibilityEvent`, while `event.source` is still valid; (2) every 300 ms
  `habit-sf-loop` tick re-reads the **live** toolbar of the browser in front
  (`rootInActiveWindow` plus every window in `service.windows`, every view id of that
  browser) instead of trusting the last `H`, so a block no longer leaves `H` stuck on the
  safe redirect; (3) `isUsableUrlCandidate` never consults `node.isFocused` — Chromium keeps
  `:id/url_bar` focused after Enter, and a focused-but-empty bar can no longer win the
  search either; (4) `ensureRunning()` is called from `onServiceConnected` **and** the top of
  every `onAccessibilityEvent`, and the `window.id -> packageName` cache is gone (the front
  window's package is read from its own root every pass), so an APK update needs no manual
  service toggle and a reused window id cannot hide a browser. `HabitGuard.onBlockedHost`
  keeps no multi-second suppressor: one 350 ms intent-launch guard, then any later attempt
  blocks again. A tick while Habit's own block screen covers the display does nothing.
- [x] Part 44 — The browser engine is now Stay Focused's own code, not a Habit scanner.
  `StayFocusedBrowserEngine.kt` ports the DEX's three pieces 1:1 and deletes the last custom
  browser machinery (`browserGuardPass`, `findVisibleBrowserPackages`, `startBrowserGuardLoop`,
  `stopBrowserGuardLoop`, `scanPage`, the second URL worker and the 400 ms in-flight guard).
  **(1) `i` + `u`** — `onAccessibilityEvent` copies a browser event into a bounded
  `LinkedBlockingQueue` (`AccessibilityService.i`) and starts the one worker `Ll3`
  (`habit-sf-url`), which takes it, reads `event.source` (`if (source == null) continue`),
  walks it with the `AccessibilityService.c` finder and writes the bar text into the static
  `H` (`urlText`); a WebView-sourced event falls back to the browser's own toolbar windows.
  **(2) `Lnf`** — `habit-sf-loop` sleeps 300 ms forever, resolves the app in front (`Um4.d`:
  `rootInActiveWindow`, then every window, skipping overlays and windows under 60 dp, with
  `window.id -> package` cached), asks `C.containsKey` (the browser map) and normalises `H`
  with `Um4.i` (`AdultFilter.navigatedHost`). A matching host blocks on the spot, then `H` is
  replaced by the safe redirect — exactly `AppLaunchTrackerService.e` — so the next tick reads
  a safe address instead of re-blocking the page it just closed. **No latch, no throttle, no
  "already scanned" timestamp, no suppressor**: that state surviving a block is what made
  blocking work once and then die. **(3) `G`** (`tabTitle`) is kept for the page label.
  The private-tab guard, the AI cascade, the tamper shield and the daily counter are unchanged;
  the 1 s ticker's `pollBrowserGuard` now only calls the same `Lnf` pass.
- [x] Part 42 — The DEX's event gate, host extractor and browser block, ported exactly.
  (1) `onAccessibilityEvent` now applies Stay Focused's own gate: window-state and text
  changes are queued at once, while content changes are throttled to 250 ms with a 300 ms
  trailing-edge debounce that keeps the burst's newest event, so the final event after Enter
  or a tab switch is scanned instead of being dropped by a blind skip. (2) The typing rule
  is the DEX's: the bar is only treated as being typed into when a `TYPE_VIEW_TEXT_CHANGED`
  comes from browser chrome (not a WebView) while a `TYPE_INPUT_METHOD` window is on screen;
  in every other case `:id/url_bar` is read even if Chromium left `isFocused == true`, and a
  WebView-sourced event still reads the toolbar through `rootInActiveWindow` and every
  browser window. (3) `AdultFilter.extractStayFocusedHost` is `Lum4.i` line for line —
  `LruCache(200)`, the `[/?#]`-anchored host pattern, `sfb=blk` rejection, the space-before-
  slash query rule, `java.net.URI` host/authority, `www.`/`m.`/`mobile.` stripping and the
  TLD length check — and `navigatedHost` is now just that extractor. (4) A browser block is
  `AppLaunchTrackerService->e` again: `ACTION_VIEW` at `google.com/?sfb=blk` with
  `setPackage(browser)`, `Browser.EXTRA_APPLICATION_ID` and `FLAG_ACTIVITY_NEW_TASK` so the
  adult tab is overwritten in place, the block screen goes up in the same frame, and neither
  Back nor the racing `+350 ms` (or later) Home is fired — only `← Go back` dismisses the
  screen and presses Home, with Home still reserved for an overlay window that was refused.
  This corrects Part 41's reading: the Back + Home sequence at the end of `l3->run` is the
  app / Settings path (it runs after `cx3->c`), while the browser URL block is `e`'s tracked
  URL reset (`H` = the configured blocked page, `G` cleared) plus that `ACTION_VIEW` intent
  for the browser package. `FLAG_ACTIVITY_CLEAR_TOP`, which the old redirect also set, is
  gone: the DEX sets only `FLAG_ACTIVITY_NEW_TASK`.
- [x] Part 43 — Blocking survives screen recording and every mirror clone. Three real-device
  failures, one shape: state and cadence that a non-app overlay could break. **(1) Overlays
  are not app switches.** `com.miui.screenrecorder` (the floating `00:01` timer that republishes
  itself once a second), `android`, the permission controllers, Play Services, MIUI's security
  component and Habit itself joined `TRANSIENT_OVERLAY_PACKAGES`; `isTransientOverlay` still
  returns **false** for any Settings package (MIUI keeps Settings in `com.miui.securitycenter`,
  and the tamper shield / ticker / AI router must see it as the app in front). `noteBrowserFront`
  now ignores every overlay instead of clearing the browser latch, `browserIsInFront` treats an
  overlay above the browser as still the browser, and the AI router resolves the real app from
  the event package. That clearing was why blocking worked for ~30 seconds and then stopped the
  moment recording started. **(2) Stay Focused's `Lnf` loop is back.** A `browserGuardHandler`
  loop runs `browserGuardPass` every **300 ms** for the whole service connection, re-posts
  unconditionally in `finally` (one bad node can never end the loop), and re-reads the toolbar of
  `findVisibleBrowserPackages()` — the front window through `frontAppPackage` (which skips
  overlays) plus every browser window in `service.windows`, never dropped because an overlay sits
  above it. `pollIncognitoGuard` and `pollBrowserGuard` no longer own the rhythm. **(3) No screenshot in the
  ticker.** The once-a-second `takeScreenshot` look inside `pollIncognitoGuard` is deleted
  (Stay Focused never captures a frame); private tabs are caught by `scanPrivateModeWindows`
  in the same 300 ms pass, and the staged `FLAG_SECURE` probes still fire from window changes /
  chrome taps only, so the recorder never contends with a capture every second. **(4) Timestamps**
  are `SystemClock.elapsedRealtime()` everywhere — the content-scan throttle was the last
  `uptimeMillis` holdout, which stops during deep sleep. The typed-address rule now also
  requires the text-changed source to be focused. **(5) Block timing** — `onBlockedHost` has a
  single **400 ms** in-flight guard (the 300 ms loop cannot stack redirects; nothing is ever
  suppressed after 400 ms), and the redirect is `https://www.google.com` without the
  `?sfb=blk` query, because six `?sfb=blk` redirects made Google answer with its “unusual
  traffic” reCAPTCHA (real-device recording, 00:07). `create_new_tab=false` keeps the tab
  replacement. **(6) Mirror domains.** `AdultFilter` now blocks any host label containing an
  adult brand root (`xhamster`, `xhamp`, `xvideos`, `xnxx`, `pornhub`, `redtube`, `youporn`,
  `spankbang`, `xmaster`, `chaturbate`, `stripchat`, `brazzers`, `eporner`, `hqporner`,
  `beeg`, `tnaflix`, `motherless`, `rule34`, `nhentai`, `hanime`) on top of the list, so
  `xhamster46.desicategories.com`, `xhamster19.com`, `xhamster2.com` and `amp.xhamp.net`
  block like the canonical site; the public-suffix label is never matched on its own.
- [x] Part 41 — Ported Stay Focused's own pipeline from `11classess.dex` instead of
  patching ours again. Read from the bytecode (`AccessibilityService->onAccessibilityEvent`,
  `->c`, `->d`, `l3->run`, `l3->a/b/c`, `AppLaunchTrackerService->e`):
  **1. The block is Back + Home, never a redirect.** `l3->run` ends with
  `AccessibilityService.performGlobalAction` and routes a URL hit through `l3->a`; the DEX
  does contain `sfb=blk`, but only as Stay Focused's own page
  (`AppLaunchTrackerService->e` opens `https://www.stayfocused.me/blocked?sfb=blk`), which
  Habit cannot serve. Our redirect opened `google.com/?sfb=blk` in a **new** tab (Brave
  treats an `ACTION_VIEW` from another app as a fresh navigation), left the adult tab loaded
  behind it, and the `+350 ms` Home raced that pending intent so the browser came back over
  the launcher. `HabitGuard.showBlockScreen` now fires BACK then HOME for a browser block and
  only then draws the screen; `sfb=blk` handling is deleted from `AdultFilter`.
  **2. No suppressor at all.** Every window we had added — the 800 ms in-flight guard, the
  “block screen is already covering” check, the 5 s settle window — is gone from
  `onBlockedHost` and the scan path. Only the daily counter stays deduped. Stay Focused
  blocks on every matching event, which is precisely why a tab switched back to is kicked
  out again.
  **3. The callback only enqueues, a worker scans.** `onAccessibilityEvent` copies the event
  (`AccessibilityEvent.obtain`) into a bounded `LinkedBlockingQueue` and starts one
  `habit-url-scan` thread; `urlScanLoop` takes one event, reads its source, scans and recycles
  it. The 180 ms/60 ms throttle and `lastScanAt` are deleted — a dropped navigation event was
  a page that loaded untouched. `TYPE_VIEW_TEXT_CHANGED` is scanned too, which is the only
  event that arrives between Chromium's autocomplete (typing `x` shows `xhamster.com`) and the
  Enter key.
  **4. The URL read is `AccessibilityService->c`/`d`'s bottom-up search.** From `event.source`
  it walks up to 60 ancestors, searching each ancestor's own view id and then its subtree with
  `findAccessibilityNodeInfosByViewId` for every id of that browser, stopping dead at a
  WebView — which is how the toolbar is found even when the event came from page content.
  Text rules match the DEX: `:id/url_bar` cut at the first space, `ADDRESSBAR_URL_BOX` /
  `composable_toolbar` from `contentDescription`, and a visible
  `:id/location_bar_incognito_badge` is a private tab. `findUrlNodeBottomUp` previously
  returned early on the first unusable candidate and is now the SF walk.
  **5. Incognito:** the whole 8.7 MB DEX contains exactly one private-mode token —
  `com.android.chrome:id/location_bar_incognito_badge`, which Stay Focused keeps in Chrome's
  URL-bar id list. There is no screenshot, no sentence vocabulary and no watchdog in it, so
  the badge id (already in our id list) stays the primary signal and our black-frame probe
  remains the backstop for a private tab that navigated away from its new-tab page.
- [x] Part 40 — The browser pipeline is stateless, and the block screen is drawn from
  scratch on every block. Two real-device bugs had one shape: state that survived a block.
  (1) `BlockOverlay.show()` reused its attached view whenever the source matched, so once the
  window was gone from the display — MIUI/HyperOS drops an accessibility overlay on an app
  switch — `added` stayed true and every later block only renumbered a detached view: the
  counter moved (17 → 20) while nothing appeared. `show()` now removes whatever is there and
  builds a new view every time, `hide()` is idempotent, and `isShowing()` reports the real
  `isAttachedToWindow` state instead of a flag. (2) Detection leaned on the `browserFrontPackage`
  latch and on a 180 ms blind throttle: the latch is cleared by Habit's own overlay and by
  the launcher, so a page loaded after one block was never scanned again, and the throttle
  dropped the very `TYPE_WINDOW_STATE_CHANGED` an Enter press produces. `frontAppPackage()`
  now reads the focused window, and when that root is unreadable or belongs to Habit /
  SystemUI / a keyboard, the highest real window from `service.windows` — every time, from
  the live window list, never from the latch; `pollBrowserGuard` uses it, re-asserts
  `noteBrowserFront` whenever it sees the browser, and window-state changes are no longer
  throttled at all (only content events coalesce, 60 ms). The Home-race is gone too: the
  redirect intent is handed over at 0 ms and the block screen covers the display at 0 ms,
  nothing presses Home behind them, and `← Go back` (Back gesture, auto-dismiss) dismisses
  the screen and only then goes Home, so the browser can never pop back up over the launcher.
  `verifyLeftPage` no longer sends Back or a second `ACTION_VIEW`; it presses Home only when
  the block screen is not covering the page. A refused overlay is retried once and then
  escapes to Home instead of leaving the page visible.
- [x] Part 39 — Stay Focused's own block sequence, and no block is ever suppressed. A
  browser block never fires `GLOBAL_ACTION_BACK` at all: the tab is overwritten with
  `google.com/?sfb=blk` first, Home is pressed 350 ms later so the intent has landed, and the
  overlay follows — Back from a redirected tab walked straight back into the adult page,
  which is what real-device testing showed at 00:05 of the first recording. The overlay's
  `← Go back` asks `HabitGuard.onOverlayGoBack`: Home while a browser is in front, Back
  everywhere else, so the button can no longer resurrect the blocked page either. The 5 s
  `registerAttempt` dedupe now suppresses only the *count* (`attemptsToday` keeps the
  overlay's number), never the block: a page returned to with Back or one whose redirect
  was refused is blocked again, with one 800 ms in-flight guard so a burst of events cannot
  stack redirect intents. The Part 38 typing gate is gone completely (`lastUrlBarEditAt` /
  `noteUrlBarEdit` / `TYPING_QUIET_MS` deleted) because Chromium rewrites `:id/url_bar` on
  navigation and a pasted address looked exactly like typing — 30% of real attempts loaded
  untouched; `AdultFilter.navigatedHost` alone decides, which is how Stay Focused's
  `Ll3;->run` reads a focused bar. `urlBarTextsOf` now returns **every** toolbar node of
  every id (Chromium keeps `:id/url_bar` and `:id/origin` side by side and one of them is
  always a frame behind) and `scanPage` blocks when any of them yields a blocked host, and
  `HabitGuard.pollBrowserGuard` reads that same toolbar once a second from the foreground
  ticker, so a browser that stops emitting events still cannot keep an adult page loaded.
  Brave's private tab is now caught within a second:
  `armPrivateProbes` no longer restarts its burst on every window event (that pushed the
  +900 ms stage forward for as long as the browser emitted events, the 4-second delay in the
  second recording), and `pollIncognitoGuard` takes the secure look itself every second
  while the browser in front exposes no navigated host, so a black secure frame blocks
  without any refusal code. `secureFrameIsBlack` samples between the system bars, because
  the status bar is painted over a secure window and made an all-black check impossible.
- [x] Part 37 — Browser URL detection rewritten bottom-up and the blocked tab is now
  overwritten in place. `urlBarIds` lists every known browser (Chrome / beta / dev, Brave,
  Edge, Samsung + Lite, Firefox / beta / Fenix, Opera / Mini / beta / Touch, Yandex, Kiwi,
  Spin, Free Adblocker, Mi, Huawei, Vivaldi, Ecosia, AOSP, Adblock Plus, DuckDuckGo) with
  Chromium's `:id/origin` and Chrome's private badge, and an unknown PackageManager browser
  gets the generic id list plus the top-bar walk. `scanPage` starts at `event.source` and
  climbs up to 60 parents (`findUrlNodeBottomUp`), stopping dead at a WebView / GeckoView,
  and only accepts the focused editable field or a node that really yields an address — so a
  hidden badge or an empty `:id/origin` never ends the search early. Firefox's Jetpack
  Compose toolbar is read from `contentDescription` (`ADDRESSBAR_URL_BOX`, or four `child(0)`
  steps then `child(1)` inside `:id/composable_toolbar`), `:id/url_bar` text is cut at its
  first space, and a focused non-editable badge/toolbar container no longer counts as typing.
  `AdultFilter.hostOf` strips Chrome's `\u200E`, `www.` / `m.` / `mobile.`, matches the
  anchored address regex first (loose search as fallback) and memoizes 128 distinct URL bar
  texts in an `LruCache`; `navigatedHost` also ignores `sfb=blk`. A block now fires
  `ACTION_VIEW` with the browser's own package + `Browser.EXTRA_APPLICATION_ID` at
  `https://www.google.com/?sfb=blk`, so the adult tab is destroyed even with no back
  history; the overlay still follows, and the 1200 ms check re-reads the URL bar and presses
  Home if the host is still adult. (Part 39 removed the Back actions that remained here.)
  Window
  scans cache `window.id -> packageName` in `prevWindowPackages` / `currWindowPackages`, skip
  windows shorter than 60 dp, and treat a `TYPE_SPLIT_SCREEN_DIVIDER` or a window under
  screen width / 90% height as multi-window, where `ACTION_DISMISS` also closes the
  floating / PiP window. `NON_BROWSER_HTTP_EXCLUDES` keeps deep-link apps (Taobao, MX Player,
  Coinbase, DHL, OPay, Avast, ESET, …) from ever being classified as browsers. All three
  incognito layers, the AI latching, the tamper shield and the day-only attempt counters are
  unchanged.
- [x] Part 36 — Production blocking only, and avatars can never block. The AI scanner now
  scores the app's central media viewport (top 14% header, left 18% avatar gutter and right
  4% scrollbar cropped away, for floating windows too), NudeNet ignores every box under 18%
  of the crop side or 4% of its area, and a block needs two consecutive positive frames, so
  scrolling Telegram's chat list no longer closes the app while a playing video or an opened
  18+ post still blocks in ~2 s. The debug recorder is fully gone (no `dryRunMode` /
  `debugRecordingEnabled` field, stale `dry_run_mode` keys wiped on every start), the AI tab
  no longer shows the `Live AI scanner status` card, and the persistent notification reads
  `Watching <app> • AI protection on` instead of per-second `mob` / `nude` scores. The
  floating dock's labels were widened so `Settings` never truncates to `Setti…`.
- [x] Part 35 — No frame is ever lost and the secure-window layer is continuous. The AI tick
  waits out the exact remainder of its interval instead of dropping an early tick (and
  retries 120 ms after a busy frame) so the cascade is a true 1000 ms rhythm; a refused
  browser capture feeds `onScreenshotRefused` into the private-tab guard; and the 1 s
  foreground ticker polls the browser in front for native private chrome, with no screenshot
  and no probe, so a tab swap that emits no event is caught.
- [x] Part 34 — The brutal pipeline is back. The pixel-diff gate, the 2200 ms adaptive
  interval, `noteUserActivity()` and the 8% top trim are all deleted: every 1000 ms tick
  takes a screenshot and classifies three full-width squares that together cover the entire
  screen, and stage 1 alone blocks the moment it goes positive (NudeNet is only the
  backstop). `handleScreenshot` now releases `isProcessing` and recycles every bitmap in an
  unconditional `finally`, so a stuck frame can never freeze the loop. The private-tab
  guard gained a screenshot-capability proof (`proveScreenshotAccess`, plus
  `onScreenshotCaptured()` from the cascade) because HyperOS error 2 only means "private
  tab" once a real capture has succeeded — that is what keeps BACK + HOME + `• INCOGNITO
  BLOCKED` firing on Chrome and Brave.

## Build & run (Termux, no PC)

Termux has no `/usr/bin/env`, so `npx expo` / bare `expo` / `eas` shims fail with
`not found`. Always call the JS entry files directly (npm scripts below already do).

```bash
cd ~/Habit
npm install                              # once, after pulling changes
npm run eas -- login                     # interactive, then `eas whoami`
npm run eas -- build -p android --profile development
npm run start                            # metro, for the dev build
timeout 180 npm run typecheck            # tsc
npm run lint                             # eslint
```

Part 4 added a native dependency (`expo-camera`), so the development APK has to be rebuilt
once before the face unlock screen can work.

Part 6 added the bundled offline ML Kit face detector
(`com.google.mlkit:face-detection:16.1.7` in `modules/habit-native/android/build.gradle`)
and the `analyzeFaceFrame` / `completeFaceUnlock` bridge calls, so the development APK must
be rebuilt again before face detection works.

Part 7–8 added TensorFlow Lite + ONNX Runtime, the two model assets (fetched by
`scripts/download-ai-models.sh`, gitignored), `SYSTEM_ALERT_WINDOW` and the
`getAiScannerStatus` / `testAiModels` bridge calls, so the APK must be rebuilt again. The
accessibility XML also changed (`typeWindowsChanged`, still no `packageNames`), so after
installing the new APK turn Habit's accessibility service off and on — Android keeps the old
capabilities until it reconnects. On an older APK the face screen explains that
the build cannot check faces yet instead of opening a camera that detects nothing.

Part 9 adds the AI debug session bridge (`setAiDebugRecording`, `setAiDebugDryRun`,
`exportAiDebugSession`, `clearAiDebugSession`), so the development APK must be rebuilt
again. Nothing in the manifest or the accessibility XML changed, so the accessibility
service does not need to be toggled off and on after installing it.

Part 11 adds the watched-website bridge (`setAiMonitoredDomains`) and browser-domain
arming, so the development APK must be rebuilt again. The manifest and the accessibility
XML are unchanged, so the service does not need to be toggled off and on.

Part 12 adds the Settings tamper shield and declares `typeViewClicked` in the accessibility
XML, so the APK must be rebuilt and the accessibility service toggled off and on once after
installing it (Android keeps the old event types until the service reconnects). Nothing in
the manifest changed.

Part 13 changes Kotlin only (the 100 ms Settings watch and the new kick-out order), so the
development APK must be rebuilt. The manifest and the accessibility XML are unchanged, so the
service does not need to be toggled off and on after installing it.

Part 14 adds the incognito-blocking bridge (`setIncognitoBlockingEnabled`) and the browser
private-tab detection, so the development APK must be rebuilt. The manifest and the
accessibility XML are unchanged since Part 12 (it already listens to `typeViewClicked`), so
the service does not need to be toggled off and on.

Part 15 changes Kotlin only (multi-window routing, the window-bounds crop plan and the
monotonic clock), so the development APK must be rebuilt. The manifest and the accessibility
XML are unchanged, so the service does not need to be toggled off and on.

Part 16 adds the native streak engine and its two snapshot fields, so the development APK
must be rebuilt before Home can show a real streak (an older APK reports 0). The manifest and
the accessibility XML are unchanged, so the service does not need to be toggled off and on.

Part 21 changes Kotlin only (the FLAG_SECURE probe, its bitmap analysis and the extra
native labels), so the development APK must be rebuilt. The accessibility XML already sets
`canTakeScreenshot="true"`, and the manifest is unchanged, so the service does not need to
be toggled off and on.

Part 17 changes Kotlin only (two-screen confirmation, normalized crops, foreground and
browser-domain latching), so the development APK must be rebuilt. The manifest and the
accessibility XML are unchanged, so the service does not need to be toggled off and on.

Part 20 changes Kotlin only (strict native-chrome incognito detection), so the development
APK must be rebuilt. The manifest and the accessibility XML are unchanged since Part 12, so
the service does not need to be toggled off and on.

Part 22 changes Kotlin and the JS bridge only (the continuous private-tab watchdog and the
snapshot reply from `setIncognitoBlockingEnabled`), so the development APK must be rebuilt.
The manifest and the accessibility XML are unchanged, so the service does not need to be
toggled off and on.

Part 23 changes Kotlin and the JS bridge fallback only (the always-armed 1 s watchdog, the
browser-front latch and the incognito attempt-counter dedupe), so the development APK must
be rebuilt. The manifest and the accessibility XML are unchanged, so the service does not
need to be toggled off and on.

Part 26 changes Kotlin, the native bridge (`publishLists` became `publishDomains`) and the
floating tab bar, so the development APK must be rebuilt. The manifest and the accessibility
XML are unchanged, so the service does not need to be toggled off and on.Part 29 changes the application id, the Kotlin namespace and the config plugin, so the
  development APK must be rebuilt **and installed fresh**: Android treats
  `com.payjoy.status` as a different app from `com.habit.guardian`. Uninstall the old Habit
  first (it keeps its own accessibility grant and protected state otherwise), then grant
  accessibility, notifications and — for Aggressive — device admin again. The encrypted
  state belongs to the old id, so protection starts from a clean install. The accessibility
  XML is unchanged; a fresh install reconnects the service anyway.

Part 34 changes Kotlin only (the fixed 1 s full-screen loop, the instant stage-1 block, the
unconditional in-flight release and the screenshot-capability proof), so the development
APK must be rebuilt. The manifest and the accessibility XML are unchanged, so the service
does not need to be toggled off and on after installing it.

Part 36 changes Kotlin (the media-viewport crop, the NudeNet box filter, the two-frame
confirmation and the clean notification line) plus the floating dock's label widths, so the
development APK must be rebuilt. The manifest and the accessibility XML are unchanged, so
the service does not need to be toggled off and on.

Part 41 changes Kotlin only (Back + Home instead of the redirect, no block suppressors, the
`habit-url-scan` worker with no throttle, the bottom-up SF URL search), so the development
APK must be rebuilt. The manifest and the accessibility XML are unchanged, so the service
does not need to be toggled off and on.

Part 45 changes Kotlin only (the synchronous event read, the live toolbar read on every
300 ms tick, no `isFocused` URL-bar skip, `ensureRunning` on every event and the fresh
window-package lookup), so the development APK must be rebuilt. The manifest and the
accessibility XML are unchanged, so the service does not need to be toggled off and on.

Part 44 changes Kotlin only (the new `StayFocusedBrowserEngine.kt` with the `i`/`u` worker, the
static `H` URL state and the `Lnf` 300 ms thread, plus the removal of the custom scan path and
the 400 ms block guard), so the development APK must be rebuilt. The manifest and the
accessibility XML are unchanged, so the service does not need to be toggled off and on —
but toggle Habit's accessibility service once after installing so the engine's threads start
from a fresh connection.

Part 43 changes Kotlin only (the 300 ms `Lnf` guard loop, the transient-overlay package set and
latch rules, the screenshot-free incognito tick, the 400 ms block guard, the `google.com`
redirect and the adult brand stems), so the development APK must be rebuilt. The manifest and
the accessibility XML are unchanged, so the service does not need to be toggled off and on —
but restart Habit's accessibility service once after installing so the new 300 ms loop runs
from a fresh connection.

Part 42 changes Kotlin only (the 250 ms / 300 ms trailing content gate, the IME typing rule,
the exact `Lum4.i` host extractor and the safe-tab redirect with `Browser.EXTRA_APPLICATION_ID`),
so the development APK must be rebuilt. The manifest and the accessibility XML are unchanged,
so the service does not need to be toggled off and on.

Part 40 changes Kotlin only (stateless front-app detection, the poll that re-asserts the
browser latch, unthrottled window-state scans, the always-fresh block screen and the
Home-on-Go-back exit), so the development APK must be rebuilt. The manifest and the
accessibility XML are unchanged, so the service does not need to be toggled off and on.

Part 39 changes Kotlin only (the redirect → Home → overlay sequence with no Back, the
count-only dedupe, the typing gate removed, every toolbar node judged plus the 1 s URL poll,
the probe burst that events can no longer postpone and the once-a-second secure look), so the
development APK must be rebuilt. The
manifest and the accessibility XML are unchanged, so the service does not need to be toggled
off and on after installing it.

Part 38 changes Kotlin and one Home label (the typing-quiet URL gate, the private-mode entry
click, the black secure-frame check and `CONFIRM_FRAMES = 1`), so the development APK must be
rebuilt. The manifest and the accessibility XML are unchanged, so the service does not need to
be toggled off and on after installing it.

Part 37 changes Kotlin only (bottom-up URL bar reading, the Compose Firefox extraction, the
host normalization cache, the safe tab redirect and the window caches), so the development
APK must be rebuilt. The manifest and the accessibility XML are unchanged, so the service
does not need to be toggled off and on after installing it.

Part 35 changes Kotlin only (the lossless 1 s AI tick, the refused-capture hook and the
once-a-second private-tab poll), so the development APK must be rebuilt. The manifest and the
accessibility XML are unchanged, so the service does not need to be toggled off and on.

Part 33 changes Kotlin only (single-frame blocking, the 800 ms frame watchdog and the
capture generation), so the development APK must be rebuilt. The manifest and the
accessibility XML are unchanged, so the service does not need to be toggled off and on.

Part 32 changes Kotlin only (the diagnostic dump removed, the verified private-tab ids and
sentences, and the staged `FLAG_SECURE` probe), so the development APK must be rebuilt. The
accessibility XML already declares `typeViewClicked` and `typeWindowsChanged`, so the
service does not need to be toggled off and on after installing it — but the probe needs
`canTakeScreenshot`, which Android only grants on a fresh service connection after an
install, so switch the service off and on once if Incognito is not blocked on a loaded page
(a normal page is never affected either way).

Part 31 adds `typeViewScrolled` to the accessibility XML, so the development APK must be
rebuilt **and the accessibility service toggled off and on once** after installing it:
Android keeps the old event types until the service reconnects. Everything else is Kotlin
only. If the AI tab lists apps but the notification never shows a `Watching …` line, the
cascade is not armed — check that the app is actually selected, that protection and the AI
master switch are on, and whether the notification reports a model or screenshot error
instead of staying silent.

Part 28 changes Kotlin only (the layered, screenshot-free private-tab guard), so the
  development APK must be rebuilt. The accessibility XML is unchanged — `typeViewClicked`
  and `canTakeScreenshot` are still declared for the shield and the AI scanner — so the
  service does not need to be toggled off and on.

Part 27 changes Kotlin only (the event-driven `FLAG_SECURE` probe) plus the dock layout, so
  the development APK must be rebuilt. The accessibility XML already declares
`typeViewClicked` and `canTakeScreenshot`, and the manifest is unchanged, so the service
does not need to be toggled off and on.

Part 25 changes Kotlin, the Expo config plugin (a browser `VIEW` intent in `<queries>`) and
the Aggressive UI, so the development APK must be rebuilt. The accessibility XML is
unchanged, so the service does not need to be toggled off and on.

Part 24 changes Kotlin only (the secure-window refusal codes and the invisible-container
walk), so the development APK must be rebuilt. The manifest and the accessibility XML are
unchanged. After installing it, switch Habit's accessibility service off and on **once**:
Android only grants `canTakeScreenshot` on a fresh connection, and without it every probe
is refused (the log says so), which is also what makes a private tab look unblocked.

Part 19 changes Kotlin only (AI thresholds, crops, foreground latch and the live
notification line) and hardens the CI model check, so the development APK must be rebuilt.

Part 18 changes Kotlin only (App info allowance, click interception and confirmation
wording), so the development APK must be rebuilt. The manifest and the accessibility XML are
unchanged, and `typeViewClicked` is already declared, so the service does not need to be
toggled off and on.

Part 5 added `@expo-google-fonts/inter`, `@expo-google-fonts/space-mono` and
`@expo/vector-icons` (all JS/assets). The frosted surfaces are layered React Native views,
not a native blur module, so a stale development APK can still render every screen.
The native bridge gained `getInstalledPackages` and face unlocks now create a 30-minute OFF
window, so rebuild the development APK once for those two native changes.

Build profiles live in `eas.json` (`development` = dev client APK, `preview` = release APK).
The generated `android/` folder is never committed; `expo prebuild` (run by EAS) recreates it
from `app.json` + `plugins/withHabitAndroid.js`.

## Test checklist (Part 2)

1. Normal mode: toggle OFF/ON freely.
2. Choose Strict → confirm explanation; protection turns on.
3. Tap the ON toggle → Unlock screen opens (no way to turn it off directly).
4. Method A: pick 100, type a wrong character → new string; type a slab correctly → unlocked,
   mode Normal, protection off.
5. Method A: 200 and 300 slabs generate correctly; paste is rejected.
6. Method B: start the 3-hour cooldown → protection keeps blocking; cancel → still Strict.
7. Debug build: turn on "Short cooldown" (1 min), start it, lock the phone → after ~1 min a
   notification arrives, protection is off, then ~10 min later protection returns in Strict.
8. Reboot during a cooldown → countdown continues (does not restart or shorten); reboot during
   the OFF window → it does not get longer.
9. Change the phone clock during a cooldown → countdown unaffected.
10. 3+ wrong character attempts → pause message with countdown; cooldown method still works.
11. Aggressive: choose it → Android device-admin dialog appears → Activate → mode becomes
    Aggressive and protection stays ON.
12. In Aggressive, tapping OFF opens Unlock; method A removes device admin on success.
13. In Aggressive, deactivate device admin in Android Settings → high-importance warning and
    red Home banner; mode stays Aggressive.
14. In Aggressive, turn accessibility off → warning notification + banner; turn it back on →
    warnings disappear.
15. Method C: allow camera → Person 1 is asked into the circle, then blinks → "Person 1
    verified" and a 2-second "Pass the phone to Person 2" pause → Person 2 blinks →
    protection turns off for 30 minutes; Home shows the OFF countdown card; after the window
    the previous mode returns automatically (or tap “Turn on now”).
16. Method C with no face in frame → "Position Person 1's face inside the circle", nothing
    is verified and step 2 is not reached.
17. Method C where the same person blinks twice → "Same face detected — a second person must
    verify" and no unlock; leaving the screen mid-way cancels the session.

## Decisions

- **Dark only.** The app now uses “Soft Black & Amber” exclusively. `app.json` sets
  `userInterfaceStyle: "dark"` and both `Colors.light` / `Colors.dark` resolve to the same
  dark palette until the older screens are restyled in later prompts.
- **Font loading gate.** `src/app/_layout.tsx` waits for Inter, Space Mono and the icon font
  before rendering, so no text flashes in a fallback face.
- **Routes.** The three tabs live in `src/app/(tabs)/` (`index`, `apps`, `settings`); unlock,
  face-unlock and onboarding stay as modal routes on the root stack. The old
  `src/app/index.tsx` was replaced by `src/app/(tabs)/index.tsx`.
- **AI app list.** The Apps box lists the phone's own installed packages
  (`getInstalledApps`), never a bundled catalogue. The native scanner only needs the stored
  package names, so the list can grow without touching storage; browsers are handled by the
  Browser box instead.
- **Watched websites.** `monitoredDomains` stores bare lowercase hostnames and matching is
  subdomain-aware in `AdultFilter.monitoredDomainFor` (`telegram.org` covers
  `web.telegram.org`). A browser loop is armed from the URL bar only — never the page title
  — and a page whose URL bar is momentarily empty keeps an already-running loop rather than
  dropping protection. The block badge names the watched site (`• AI • TELEGRAM.ORG`).
- **Honest permission count.** `HabitStore.snapshot` reports all five checks live
  (accessibility, notifications incl. `POST_NOTIFICATIONS`, battery-optimisation exemption,
  restricted settings, device admin), and both Setup and Settings count from that one
  snapshot. No screen keeps a local "granted" flag: tapping Fix only opens Android, and
  restricted settings is credited only after the user returns from App Info (it is always
  true when accessibility is already on, or on Android < 13).
- **Shadows.** Neumorphic depth uses React Native `boxShadow` (dual directional layers,
  with `inset` for wells) from `Shadows` in `theme.ts`; no extra gradient/shadow library.
- **Frost without a native blur.** `FrostedBanner` and the floating tab bar use
translucent layers plus a hairline sheen instead of `expo-blur`. Android's blur default was
`none` anyway, and this removes a native-module import that could crash an older dev build
before Home rendered.
- **Fonts never block first paint.** `_layout.tsx` renders immediately and hides the splash
when fonts load, with a 2.5 s fallback timer. A missing font asset degrades to system fonts
instead of leaving a blank splash.
- **Older dev builds.** `canQueryInstalledPackages` detects a native module without
`getInstalledPackages`; the Browser Blocking screen then shows `UNAVAILABLE` rather than
incorrectly marking every browser as not installed.
- **Visible render failures.** The root layout exports an Expo Router `ErrorBoundary`, so a
render crash shows the error message and a “Try again” button instead of a blank screen.
- **Render check.** `expo export --platform web` statically renders every route; it was used
to confirm `/`, `/apps`, `/settings` and `/browsers` build and render (Home shows its native
snapshot loading state during static rendering, which is expected).

- **Browser install status.** The Browser Blocking screen asks Android's PackageManager
  (`getInstalledPackages`) which of the eight watched browsers are installed. The manifest
  already declares `<queries>` for all of them, so the check works on Android 11+ without
  `QUERY_ALL_PACKAGES`.
- **OFF countdown card.** Home shows it from `snapshot.unlock.offWindowActive`. Both the
  timer unlock (10 minutes) and the two-person face check (30 minutes, `FACE_OFF_MS` in
  `HabitUnlock`) now create an OFF window, so the card appears for either method and
  “Turn on now” ends the window immediately.

## Device notes

- App name `Habit`; installed application id `com.payjoy.status` (`app.json`).
- **One Kotlin package only:** every native file lives in
  `modules/habit-native/android/src/main/java/com/payjoy/status/` and
  `expo-module.config.json` registers `com.payjoy.status.HabitModule`; `build.gradle` uses
  the same `com.payjoy.status` namespace. There is no `java/com/habit/` source tree and no
  `com.habit.guardian` reference anywhere — the namespace, the module id and the application
  id are one and the same.
- Test device is a Redmi (HyperOS): needs autostart + "no battery restrictions", and
  "Allow restricted settings" for the sideloaded APK on Android 13+.
- Exact alarms: if the countdown notification is late, allow "Alarms & reminders" for Habit.
- Device admin lives in Settings → Security → Device admin apps. Habit requests no admin
  powers, so the system dialog should mention only app removal.
- Termux has no `/usr/bin/env`, so Expo commands are run as
  `node node_modules/expo/bin/cli <command>`.

