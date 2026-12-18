# XiaomiStockWidget

Native Kotlin **Xiaomi HyperOS 4 Global** 2×2 stackable stock widget (minimalist sparkline layout, no brand logos, Light/Dark adaptive, intraday + pre/post-market extended hours, $0 free data sources).

Built and verified on a **stock, locked-bootloader, non-root Xiaomi 15 Ultra** (`OS4.0.1.0.XOAMIXM`, Android 17 / API 37) with **zero Root, zero Magisk/KernelSU/LSPosed, and zero private Launcher/App Vault modifications**.

## Preview

### 2×2 Stackable Widget (Light & Dark)
![2x2 Stackable Stock Widget Preview](docs/screenshots/widget_2x2_preview.png)

### Companion App (2-Column Live Grid · Day/Night + Material You)
![Companion App UI Preview](docs/screenshots/app_ui_preview.png)

---

## 1. Build & Install Commands

### Prerequisites
- JDK 17 (`brew install openjdk@17`)
- Android Command-Line Tools (`platforms;android-35`, `build-tools;35.0.0`)
- Official ADB (`brew install --cask android-platform-tools`)
- On Xiaomi 15 Ultra: **Developer Options → USB Debugging** and **Install via USB** enabled.

### Unit Tests & Debug APK Build
```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
ANDROID_HOME=/opt/homebrew/share/android-commandlinetools \
./gradlew testDebugUnitTest assembleDebug
```
Output APK:
`app/build/outputs/apk/debug/app-debug.apk`

### Install via ADB
```bash
adb devices -l
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### Add to Home Screen & Widget Stack
1. Open **Stock Widget** on the phone.
2. Enter any ticker (default `VOO`, plain uppercase input with autofill disabled).
3. Tap **+ Add** and confirm the system pin dialog.
4. On the Home Screen, long-press the 2×2 stock card and drag it onto any existing 2×2 Xiaomi Widget Stack.
5. Repeat with additional tickers (`NVDA`, `0700.HK`, `1810.HK`, etc.) to stack multiple independent 2×2 stock cards. Tap any tile in the app's 2-column grid to edit its ticker.

---

## 2. Xiaomi Widget Configuration & Architecture

### Official Xiaomi Widget Compliance (`dev.mi.com` `pId=1584`)
- `<application>` declares `<meta-data android:name="miuiWidgetVersion" android:value="1" />`.
- `StockWidgetProvider` runs in an isolated process (`android:process=":widgetProvider"`), while `MainActivity` runs in the main process.
- `StockWidgetProvider` declares:
  - `miuiWidget = true`
  - `miuiWidgetRefresh = exposure`
  - `miuiWidgetRefreshMinInterval = 60000` (60s exposure throttle)
  - `<intent-filter>` for `android.appwidget.action.APPWIDGET_UPDATE` and `miui.appwidget.action.APPWIDGET_UPDATE`
  - Widget label (`Stock 2x2`) distinct from app name (`XiaomiStockWidget`)
- Root layout uses `android:id="@android:id/background"`, `match_parent` × `match_parent`, non-transparent rounded background, and **static XML Light/Dark resources** (`values/colors.xml` + `values-night/colors.xml`).
- `res/xml/stock_widget_info.xml` uses official 2×2 dimensions (`110dp × 110dp`, `updatePeriodMillis="1800000"` 30m Android fallback alongside Xiaomi exposure refresh).
- Handles `onRestored` and `onAppWidgetOptionsChanged` (`miuiIdChanged` / `miuiIdChangedComplete`) for multi-card config migration.
- Uses `content://com.mi.globalminusscreen.widget.external` (`isMiuiWidgetSupported`) on Global ROM where CN `com.miui.personalassistant` is absent.

### Security & Reliability Hardening
1. **Receiver Isolation (`exported="false"`)**: `StockWidgetProvider` (`exported="true"`, class name kept permanently stable per `pId=1584` §12.6) only accepts system/MIUI `APPWIDGET_UPDATE` broadcasts. All internal commands (`MANUAL_REFRESH`, `CONFIG_UPDATED`, `PIN_SUCCESS`) live in non-exported `InternalWidgetCommandReceiver`, preventing third-party intent spoofing or quota exhaustion. `PIN_SUCCESS` verifies a constant-time single-use cryptographic nonce from a bounded cross-process locked TTL map.
2. **Hardware-Backed API Key Encryption & Zero-Leak UI**: Optional Twelve Data API keys are encrypted at rest with **Android Keystore (`AES/GCM/NoPadding`, 256-bit)** in `SecretKeyStore`, validated against header injection, never hardcoded or reloaded into `EditText` (`saveEnabled="false"` + `FLAG_SECURE` when showing typed input), excluded from cloud/D2D backup (`allowBackup="false"` + `data_extraction_rules.xml`), and sent strictly via the `Authorization: apikey <KEY>` HTTP header.
3. **Strict HTTPS & Bounded I/O**: `res/xml/network_security_config.xml` enforces `cleartextTrafficPermitted="false"`. `BoundedHttpsTransport` enforces HTTPS-only, 3s connect/read timeouts, an overall monotonic deadline watchdog that disconnects slow-drip/stalled sockets, and a hard **512 KB** response cap (`Content-Length` + streaming).
4. **ANR-Safe & Battery-Aware Refresh Orchestration**: `WidgetRefreshCoordinator` measures a **7.5s** monotonic deadline from `onReceive()`, coalesces duplicate tickers across stacked cards and concurrent broadcasts (true singleflight), short-circuits immediately when offline (`ConnectivityManager`), uses **60s** exposure cooldown while markets are open and **15m** when closed (plus 5s manual debounce and exponential failure backoff), and enforces per-provider sliding-window rate limits (e.g., Twelve Data 8/min & 800/day). Idle worker threads time out after 15s.
5. **Deep-Link Validation & Off-Main-Thread I/O**: `MainActivity` validates any incoming `appWidgetId` against `AppWidgetManager.getAppWidgetIds(...)`. All disk I/O, `AppWidgetManager` lookups, and `ContentResolver` checks (`@WorkerThread`) run off the UI/main thread.
6. **Multiprocess Store & Memory Discipline**: Atomic per-file JSON storage (`stock_widget_store/`, `fsync` on config/settings, corrupt-file preservation, overlap/swap-safe idempotent ID remap, cache keyed by requested ticker + extended-hours flag, pruned at 24 files / 7 days). Dynamic sparkline bitmaps (capped ≤`360×140`) are immediately recycled after `updateAppWidget`.

### Refresh Strategy
- **Exposure Refresh (Primary)**: When swiping to the widget on Home Screen or inside a Widget Stack (`stackFlipStable`), HyperOS Launcher dispatches `miui.appwidget.action.APPWIDGET_UPDATE`.
  - **Normal mode**: **60s** cooldown while markets are open, **15m** when closed.
  - **Power Saver mode**: Automatically throttles auto-refresh to **15m** while open and **60m** when closed to save battery. If MIUI Battery Saver blocks background network (`miuiAuto`), cards display `Power saver` while preserving the last quote/chart; tap **Battery Saver → Allow** in the app to set **No restrictions** for low-frequency Power Saver updates.
- **Manual Refresh**: Tap the top-right refresh icon (`40dp × 40dp` hit target) or timestamp line on the 2×2 card (shows immediate `Updating…` feedback; `1.5s` debounce), or tap **Refresh** in the app.
- **Offline / Rate-Limit Fallback**: When offline or rate-limited, no network call is attempted; the card retains the last successful quote + sparkline and displays `Cached h:mm a` (or `MMM d, h:mm a` for prior-day quotes).

### $0 Free Data Sources
- **Default — Yahoo Finance (`v8/finance/chart`, $0, No Key)**: Supports global tickers (US, HKEX `.HK`, etc.) + pre/after-hours in a single request (`query1` → `query2` failover on transient network/5xx/429 errors only). Note: unofficial public endpoint; timing/delay depends on exchange and is shown via the quote timestamp (plus `· Xm` if `exchangeDataDelayedBy > 0`).
- **Optional — Twelve Data ($0 Basic, Personal API Key)**: 800 credits/day, 8 credits/min (enforced client-side with quota-aware 1-credit fallback + same-day sparkline reuse when refreshing >4 widgets), authenticated via `Authorization: apikey` header. Automatically falls back from `prepost=true` (Pro-only) to regular intraday 5m bars on Basic keys, and maps Yahoo exchange suffixes (e.g. `.HK → :HKEX`). Note: Twelve Data Basic free tier covers US equities/ETFs; HKEX requires Twelve Data Pro (use Yahoo Finance for free global/HK quotes).

---

## 3. Real-Device ADB Test Record

- **Device**: Xiaomi 15 Ultra (`25010PN30G` / `xuanyuan_global`, Locked Bootloader, Non-Root)
- **ROM**: `Xiaomi/xuanyuan_global/xuanyuan:17/CP2A.260605.016/OS4.0.1.0.XOAMIXM:user/release-keys`
- **Launcher**: `com.miui.home` `RELEASE-8.01.02.9262-261013-11161952-R` (V8 Flutter/Rust)
- **App Vault**: `com.mi.globalminusscreen` `13.77.0` (`versionCode=20261130`)
- **Verification**:
  - `testDebugUnitTest`: **All JVM unit tests passed** with zero compiler warnings (Yahoo regular/after-hours/weekend alignment, currency & cross-day formatting, Twelve Data header-only auth, `prepost=true` 403 fallback, quota-aware 6-widget 1-credit adaptation, `.HK → :HKEX` mapping, `403 → PLAN_LIMITED`, transient-only failover, true concurrent singleflight, late-result caching, offline `NetworkGate`, Power Saver 15m/60m throttling & `Power saver` status, manual `Updating…` feedback, overlap/swap/idempotent ID remap, corrupt-config protection, multi-pin nonces, HTTPS/byte-cap/deadline transport).
  - `dev.xiaomi.stockwidget` upgraded in-place via `adb install -r`: existing stacked widgets survived intact (`zombie=false`), zero crashes in `AndroidRuntime`.
  - `dumpsys appwidget`: `views_bitmap_memory=181440` bytes (~177 KB).
  - `dumpsys meminfo dev.xiaomi.stockwidget:widgetProvider`: Total PSS = **`27,818 KB` (~27.2 MB)**, well below Xiaomi's 35 MB limit.

---

## 4. Known Limitations

1. **Global Widget Center / Edit Stack → Add**: Local sideloaded APKs do not appear in Global Widget Center (`PickerHomeActivity`) or `Edit Stack → Add` (`PickerStackAddActivity`), because those lists are backed by Xiaomi's cloud-reviewed catalog. Standard Android `requestPinAppWidget(provider, null, null)` + drag-onto-Stack is the verified non-root path.
2. **Android Widgets Picker Hiding**: HyperOS V8 Launcher hides `miuiWidget=true` providers from the legacy "Android widgets" picker (`needsHideFromPicker`); always add new cards from inside the `XiaomiStockWidget` app.
3. **Yahoo Finance Unofficial Endpoint**: Free and requires no API key, but Yahoo may occasionally rate-limit or change response schema. Switch to Twelve Data (with a personal free API key) in app settings if needed.
4. **Background Periodic Refresh**: HyperOS disables standard Android `updatePeriodMillis` timers for MIUI widgets; refreshes rely on Xiaomi exposure refresh (`miui.appwidget.action.APPWIDGET_UPDATE`) and manual tap refresh.

---

## 5. Failure Recovery & Uninstall

- **Force-refresh a stuck widget**: Tap the subtle refresh icon in the top-right of the 2×2 card, or open **XiaomiStockWidget → Refresh All Pinned Widgets Now**.
- **Clear local cache / reset settings**:
  ```bash
  adb shell pm clear dev.xiaomi.stockwidget
  ```
  (Note: clearing app data resets saved widget ticker bindings to default `ORCL` and clears encrypted API keys.)
- **Complete clean uninstall** (automatically removes widgets from Home Screen and Stack):
  ```bash
  adb uninstall dev.xiaomi.stockwidget
  ```
