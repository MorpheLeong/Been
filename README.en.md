<p align="right">
  <a href="README.md">简体中文</a> · <strong>English</strong>
</p>

# Been

**A local-first Android life-journey app, with AI Passport physical check-in as a lightweight companion bonus.**

Been started from a personal habit of logging where I go. It began as a manual check-in tool paired with AI Passport; after a friend reminded me of the classic **Moves** app, I expanded it into an automatic life-journey tracker for daily stays and movements—while keeping AI Passport's one-tap physical check-in as a handy companion feature.

## Features

### Life Journey & Main "Tracks" View (Core)

- **Automatic daily tracking:** When Life Journey mode is enabled, Been captures location and activity signals at low power in the background, segments each day into **stays** and **movements** (walking, running, cycling, vehicle), and links overnight cross-day stays cleanly.
- **Moves-inspired timeline:** A flat daily timeline with Morandi mode-coded colors and nonlinear duration-scaled journey rails. Immutable raw facts stay decoupled from presentation composition, automatically merging brief drift fragments and micro-gaps while supporting in-place mode edits and noise suppression.
- **Map share-link place completion:** Paste or share links from popular map apps to automatically resolve and fill in place names for stays and check-ins.
- **Place library (Auto-memory + Favorites):** Two cleanly separated layers—an automatic memory library that silently remembers stays you have named and auto-completes repeat visits (with beyond-threshold duplicate-name prompts and conservative damped coordinate refinement), plus a 1–3 star favorites library for curating places you love.
- **Supporting tools:** Checklists, QR wallet, and an option to switch back to pure manual check-in mode at any time.

### AI Passport Hardware (Companion Bonus)

- Triggers a quick phone check-in over a paired BLE link and displays recent tracks, checklists, and QR codes on the pocket screen. All edits stay local on the phone until you explicitly sync to the device.

## Technical Architecture

- **Android (Primary):** Kotlin, Jetpack Compose, Material 3 (enforced via `PassportTokens`), and local SQLite.
- **Capture & derivation pipeline:** Foreground service, `WorkManager`, Google Play Services (Fused Location & Activity Recognition), and OS Doze/low-power adaptive scheduling. Raw fact tables (`location_sample`, `activity_observation`, `journey_segment`) remain strictly immutable and decoupled from presentation composition.
- **Utilities:** Shared map-link parsing (jsoup), on-device Google ML Kit OCR, QR generation, and checklist import.
- **Hardware (Optional companion):** ESP32-C3 AI Passport firmware built with ESP-IDF 5.5.3 and LVGL over a local BLE protocol.

## Current Limitations

- **Android only:** No iOS app yet; automatic tracking relies on Google Play Services (Fused Location & Activity Recognition).
- **OEM background restrictions:** Aggressive battery managers on some Android skins (e.g., ColorOS, MIUI) can still throttle background sampling unless unrestricted battery usage is granted. Subways, deep indoors, or flights can leave signal gaps.
- **Indoor drift & place naming:** Weak GPS indoors can still cause occasional drift. Been does not integrate a commercial online POI API; place names rely on Android's system `Geocoder`, shared map-link parsing, or local auto-memory after your first edit.
- **Map view & health integration incomplete:** The map view is currently on hold and not yet optimized for Life Journey routes; Android Health Connect activity integration is not implemented yet.
- **No cloud sync:** Data is strictly local; moving devices relies on manual ZIP backup export/import.

## Privacy

Been operates no backend server or user account system, and includes no advertising, analytics, or crash-reporting SDKs:

- **Local storage:** Tracks, raw samples, place library, checklists, QR payloads, and settings live in private app storage with Android cloud backup disabled. Manual ZIP backups are written to a folder you choose without extra encryption from Been (cloud folders remain subject to their provider's rules).
- **Location & activity:** Continuous low-power capture runs only after you grant permissions and enable Life Journey mode (you can pause or switch to manual mode anytime). Reverse geocoding uses Android's system `Geocoder`, which may send coordinates to your device's configured provider; location and activity recognition rely on Android and Google Play Services.
- **Maps & external services:** If you open the in-app map page, it loads styles and tiles from [OpenFreeMap](https://openfreemap.org/) under the [OpenFreeMap privacy policy](https://openfreemap.org/privacy/). Image OCR runs on-device via bundled Google ML Kit models; images and results are not uploaded, though ML Kit may send operational metrics under its [terms](https://developers.google.com/ml-kit/terms).
- **Device sync & external apps:** AI Passport syncs directly over paired local BLE without a cloud relay. Data leaves the app only when you explicitly open an external map, share, or export a backup.

## References & License

### Inspiration

- **Moves** (ProtoGeo, 2013–2018): The direct inspiration for upgrading Been into an automatic life-journey tracker, including its color-coded nonlinear journey line and flat stay/movement timeline (conceptual inspiration only; no code reused).

### Upstream & Direct Dependencies

- [FoloToy AI Passport](https://github.com/FoloToy/ai-passport): Upstream hardware platform and board-support foundation (MIT License). Been is an independent derivative project and not an official FoloToy release.
- [AndroidX, Jetpack Compose, Material 3, and WorkManager](https://developer.android.com/jetpack/androidx) (Apache License 2.0).
- [Google Play Services Location](https://developers.google.com/android/guides/overview) and [Google ML Kit Text Recognition](https://developers.google.com/ml-kit/vision/text-recognition/v2/android) (subject to their respective Google terms).
- [MapLibre Native](https://github.com/maplibre/maplibre-native) (BSD 2-Clause License); [OpenFreeMap](https://openfreemap.org/) hosted styles and tiles (subject to its [Terms of Service](https://openfreemap.org/tos/)); underlying [OpenStreetMap](https://www.openstreetmap.org/copyright) data (ODbL 1.0, attribution retained).
- [ESP-IDF](https://github.com/espressif/esp-idf) (primarily Apache License 2.0) and [LVGL](https://github.com/lvgl/lvgl) (MIT License).
- [Apache POI](https://poi.apache.org/), [ZXing](https://github.com/zxing/zxing), and [Reorderable](https://github.com/Calvin-LL/Reorderable) (Apache License 2.0); [jsoup](https://jsoup.org/) (MIT License).

### License

This repository retains the upstream [MIT License](LICENSE) and copyright notice for Been's own and adapted code. Third-party software, hosted services, map data, and models remain governed by their respective licenses and terms.
