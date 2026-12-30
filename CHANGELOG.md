# Changelog

## [0.8.36] - Unreleased

### Fixed
- HLS playback and downloads now carry the page origin through playlist and segment requests. Cross-origin requests and redirects filter cookies and authorization headers.
- Refreshing a stream requests a new playlist even when a previous result is cached. Late results from an earlier page can no longer replace the current page’s detection results.
- Playback and downloads use the selected format when a page offers several types of media. Resuming a queued download restores that selection from its saved record.
- DASH downloads with separate audio and video files now keep independent resume data. A track reuses older data only when the source, validators and byte layout match.
- Canceled or superseded download workers can no longer publish progress or completion over a newer attempt.

### Changed
- Settings search and row visibility use the same grouping.
- Native builds keep generated libraries separate from source files. Developers can verify the bundled Go libraries or use a complete offline native package. See the [build guide](docs/native-build.md).

## [0.8.35] - 2026-11-13

First public release since `v0.8.32`, so it also carries the previously unpublished `v0.8.33` and `v0.8.34` work.

### Added
- Added rule-driven content blocking built on EasyList, EasyPrivacy, and SurfSave compatibility rules, with cosmetic filtering, trusted scriptlets, popup protection, per-site pause, and per-site popup exceptions.
- Added a content-blocking section in Settings that reports engine state, rules version and update time, session blocked count, and the last rule error, and can refresh rules in place.
- Added browser file downloads for ordinary web files, tracked through waiting, downloading, paused, completed, failed, missing, and canceled states, with open, share, open location, retry, and delete actions.
- Added a download history screen with search across title, file name, and source, Today/Yesterday/Earlier grouping, permanent retention of successful downloads, and a one-time backfill of older records.
- Added a storage-location setting that warns about app-only storage, reports how many videos live there, and can move them to public Downloads.
- Added per-video and batch moves between public Downloads and app-only internal or SD-card storage, using system authorization for public writes and reporting per-item results.
- Added long-press multi-select in the media library with batch share, move, and delete, reporting succeeded, failed, skipped, and retained-source counts.
- Added All / In progress / Completed download filters, a batch authorization queue for pending items, and library search, sorting, and counts.
- Added a page-image scan alongside video detection, with image preview, multi-select download, and a queued/duplicate/rejected summary.
- Added a tablet layout that replaces the bottom bar with a navigation rail on large screens.
- Added player gestures for double-tap seek, vertical-drag brightness and volume, and long-press speed, plus playback-speed and picture-size menus.
- Added MIME-type fallback so saved media without a reliable extension still resolves to the correct type.

### Changed
- Prepared the release identity as `0.8.35` with a version code above every distributed build and above the release commit timestamp checked by CI.
- Download engines now derive the target URL and `-f` format from the user's selection, share one strategy and format identity with the persisted task record, and list every quality a KVS page exposes.
- SuperX downloads foreground their worker before requesting a manifest, so background restrictions no longer stall the first request.
- Rebuilt the address bar as an observable three-state model and moved OmniBox parsing and URL normalization into dedicated units.
- Hardened WebView session restore with per-tab navigation history, stable tab-id binding, evicted-WebView rehydration, and a bounded saved-state schema.
- Playback progress is no longer frozen for on-demand media that media3 declares live, the end margin scales with duration, and local playback identity stays stable across sources.
- Excluded the database, cookie profiles, WebView data, and downloader settings from Android backup and device transfer.

### Fixed
- Fixed downloads failing with a misleading "login or cookie required" message, including Cloudflare challenges and TLS errors.
- Fixed downloads that died permanently when the app was upgraded mid-download, and reconciled orphaned active tasks at startup.
- Added a two-level download retry policy with stop-reason logging, kept valid range-resume state across transient probe failures, and cleared stale resume state when the resource identity changed.
- Fixed migration deleting the app-private source before metadata was committed; publication and source deletion are now separate steps with rollback primitives and cleanup diagnostics.
- Routed history-file deletion through the system delete-request authorization flow and pointed to the library when local authorization is unavailable.
- Fixed the downloads history menu binding to the wrong toolbar.
- Fixed stale media lingering after navigating back to a tab's initial page, and image probes blocking the same image after navigation.
- Fixed blank tab cards, tabs opening as another tab, and evicted WebViews that never reloaded.
- Fixed pull-to-refresh firing while the rule34video filter panel is open.
- Routed generic and HTML5 single-file media through direct HTTP instead of re-resolving the page, and made codec evidence explicit instead of inferred from a missing codec field.

## [0.8.34] - 2026-11-02

### Added
- Added image detection alongside video detection, with a media-library view, image preview, and move/delete handling for saved images.
- Added a per-site popup exception and a "Clear site web data" action so a stuck page player can drop its persisted CDN line without clearing the whole profile.
- Added read-only KVS quality discovery, so rule34video and other KVS sites list every quality exposed by the page instead of only the one currently playing.
- Added a shared download-strategy and format-identity layer, giving the download engine, the selected format, and the persisted task record one authoritative source.
- Added a playback-position gate that keeps saving progress for on-demand media even when media3 reports it as live, and skips untrustworthy positions instead of writing 0 over a real one.
- Added durable per-tab WebView navigation history, keeping each tab's back/forward stack across restart, upgrade, and background process death.
- Added suppression of pull-to-refresh while the rule34video filter panel is open.

### Changed
- Prepared the next release identity as `0.8.34` with a version code that stays above every diagnostic build distributed so far and above the release commit timestamp checked by CI.
- Made the signed arm64 APK in the canonical release-candidate directory the only standard phone-test package; diagnostic outputs can no longer be presented as equivalent test artifacts.
- Relabeled diagnostic exports as internal engineering artifacts so they are not mistaken for user acceptance packages.
- Download engines now derive both their target URL and their `-f` format from the user's actual selection instead of legacy booleans, and orphaned active tasks are reconciled at startup.

### Fixed
- Fixed blank tab cards, tabs opening as another tab, and evicted WebViews that never reloaded.
- Fixed downloads failing with a misleading "login or cookie required" message, including Cloudflare challenges and TLS errors.
- Fixed downloads that died permanently when the app was upgraded mid-download, and quality labels disappearing from detected videos.
- Fixed stale media lingering after navigating back to a tab's initial page, and image probes blocking the same image after a navigation.
- Rejected debuggable or V2-unsigned APKs during release-candidate verification, preventing diagnostic builds from being delivered as formally testable packages.

## [0.8.32] - 2026-08-28

### Changed
- Replaced tag-triggered release rebuilds with a build-once signed candidate flow. Maintainers now test the exact APK bytes later promoted to GitHub Releases, with source-run provenance, certificate, version, file-size, and SHA-256 verification before and after upload.

### Fixed
- Prevented webpage media from continuing underneath detected-video playback by waiting for the WebView pause acknowledgement, suppressing page-initiated replay while another player is in front, and letting Media3 manage audio focus automatically.

## [0.8.31] - 2026-08-27

### Added
- Added limited import support for public Telegram post links shared or pasted into SurfSave. Posts whose anonymous Telegram web preview exposes direct video media can reuse the existing playback, media-detail, and download queue flows.
- Added a Telegram post summary state with channel, description, media counts, poster-only handling, and an explicit action to open the post in Telegram.
- Added page-metadata-aware media ranking and duration labels so the likely main video is easier to find on pages with many detected requests.

### Changed
- Consolidated the home-page paste action and usage guide into a single compact post-or-video link panel.
- Kept one-shot media imports isolated from normal browser tabs and discarded stale resolver results after navigation.

### Fixed
- Preserved stable Telegram post URLs for download-time re-extraction instead of persisting temporary CDN URLs and request headers in the queue.
- Added a clear web-playback action when a page exposes protected media state but no transferable media URL.

### Limitations
- Telegram import is intentionally anonymous and only works when Telegram exposes media through its public web preview. Posts that show only “Please open Telegram to view this post” cannot be played or downloaded by SurfSave and must be opened in Telegram.

## [0.8.30] - 2026-08-24

### Added
- Added a split online-play control for detected web media: the main action uses the current default player, while the menu can add installed Android players through the system chooser, remember them, switch defaults, and remove remembered external targets.
- Added a session-level recently closed tab history with a dismissible undo prompt and a long-press recovery entry from empty space in the tab overview.
- Added broader discovery for extensionless HLS/DASH manifests and media URLs exposed through fetch/XHR, performance entries, JSON responses, and service workers, with bounded inspection limits.

### Changed
- Reduced dynamic-page translation cost with per-document language reuse, bounded ambiguous-node detection, visible-content priority, translation caches, character budgets, and observer self-change filtering.
- Ordered the video library by the best available added/modified timestamp so newly downloaded media appears first.

### Fixed
- Kept automatic page translation active across navigation and dynamic page updates, translated mixed-language content even when the page declares the target language, and prevented stale translation tasks from suppressing a new page.
- Restored native-player video surfaces and playback intent after backgrounding, added a task-root return fallback, and kept browser fullscreen video attached while the app is temporarily backgrounded.
- Paused media in inactive browser tabs, fixed media-detail back handling and first-page tab return behavior, and resolved image-anchor popups to their destination link instead of opening the cover image.
- Preserved detected media type and format-specific request headers through online playback, refreshed stale 401/403 sources with the original detection engine, and selected explicit HLS/DASH handling for extensionless URLs.
- Expanded HEVC/Dolby Vision codec recognition for HLS/DASH/live merges and enabled decoder fallback so supported devices choose a compatible decoder more reliably.
- Quantized the persisted detection threshold before binding it to the discrete Material Slider, preventing legacy settings from crashing the Settings screen.
- Corrected indeterminate download progress detection and avoided rendering `0 B / 0 B` when the total size is unknown.
- Prevented display titles such as `Minecraft 1.20.4` from losing their final numeric segment; known media extensions and duplicate extensions are still removed.
- Prevented duplicate Slider listeners and corrected candidate-card stroke widths so resource dimensions are not converted from dp twice.
- Removed the browser download-ring observer when the WebView view is destroyed.
- Made text-appearance line heights compatible with Android 7-8 and scalable with the user's font size.

### Release
- Refreshed the README screenshot gallery with the current SurfSave interface.
- Increased the release base version code to keep ABI split APK upgrades monotonic.
- CI now resolves official Gradle repositories before mirrors and marks tag builds as the latest stable release.
- Formalized GitHub Release signing with early secret/alias/version-code validation and post-build APK certificate verification pinned to SurfSave's historical signing identity.

## [0.8.29] - 2026-08-20

### Added
- Signature motion: aggregate download progress ring around the detection FAB (`fab_progress_ring`), badge pop-in on video detection, retained FAB pulse on can-download transitions.
- Procedural empty-state art (`surf_empty_state_art.xml`, `surf_video_placeholder.xml`) with localized title/subtitle and a "browse the web" CTA on Progress and Video pages.
- Localized video-kind chips (HLS / DASH / playlist / file), dynamic download button label showing the selected quality, and localized download-status lines (`download_status_*`).
- New helpers: `DisplayNameFormatter` (display-only filename cleanup) and `ProgressTextHumanizer` (localized progress lines).

### Changed
- Dark palette rebuilt as a carbon blue-grey stage ramp; capsule (999dp) becomes the product shape signature across buttons, search fields, chips, switches, sliders and progress bars.
- "Video found" modal dialog + Toast replaced by a Snackbar with a View action (respects the existing alert setting).
- Detection sheet restyled (sheet surface, drag handle tokens, host moved to a subtitle row, badge contrast fixed).
- Candidate format cards: selection state now fully driven by data binding (background/stroke), runtime `setCardBackgroundColor` removed.
- Progress list: old ProgressBar replaced by `LinearProgressIndicator` (with indeterminate state), error rows show the localized compact error line in error color.
- Video library: 16:9 center-crop thumbnails with rounded thumbnail shape and gradient placeholder; names shown humanized.
- Player: top bar uses a scrim gradient, control chips are translucent capsules, loading indicator is M3 circular, seek preview margin tokenized.
- Settings: all five SeekBars converted to M3 Sliders (detection threshold quantized 0..100% of the 50 MB cap to avoid float precision loss); hardcoded switch thumb/track tints removed in favor of `Widget.Surf.Switch`.
- Browser home: tabs/bookmark quick cards merged into one two-row card; search omnibox is now a capsule with a primary focus ring; toolbar/badge contrast tokens applied.
- Legacy `sx_*` drawables reskinned in place onto M3 tokens; six unreferenced duplicate `surf_*` drawables removed.

### Fixed
- Fresh installs without the legacy companion app no longer auto-open the migration center.


### Changed
- Refreshed the design system foundation with a "Clean Tool" Material 3 direction:
  - Added comprehensive M3 semantic color tokens in `values/colors.xml` and `values-night/colors.xml` (`colorSurface*`, `colorOnSurface*`, `colorOutline*`, `colorSecondary*`, `colorTertiary*`, `colorScrim`, etc.).
  - Added component-specific tokens for player controls, badges, and switches.
  - Expanded `dimens.xml` with component-height tokens (app bar, bottom nav, buttons, list items, text fields, chips, sliders).
  - Rewrote `values/styles.xml` to wire M3 semantic colors into `Base.AppTheme` and set default styles for buttons, cards, switches, checkboxes, radio buttons, sliders, text inputs, and bottom sheets.
  - Expanded `TextAppearance.Surf.*` and `Widget.Surf.*` families to cover the full typography and component scale.
- Added a shared component library (Phase 3):
  - New drawable resources for app bar, bottom nav, search field, chip, thumbnail, badge, sheet handle, and player scrims.
  - New reusable layouts: `widget_surf_toolbar`, `widget_surf_list_item_one_line/two_line/three_line`, `widget_surf_empty_state`, `widget_surf_loading_state`, `widget_surf_error_state`, `widget_surf_setting_row_switch/navigation/slider`.
  - New data binding adapters for click listeners, image sources, and slider change listeners.
- Created `PROJECTWIKI.md` as the single source of truth for project knowledge.

### Deprecated
- Legacy color references (`@color/white`, `@color/black_*`, `@color/color_gray`) are kept for backward compatibility but will be phased out during the UI refresh.

## 0.8.26 - Open-source preparation

- Rebranded the app identity to SurfSave with application ID `com.surfsave.browser`.
- Removed the legacy bridge flavor from the build.
- Improved browser and detection UX: primary FAB styling, detection feedback, default format selection, and clearer single-video behavior.
- Added download queue improvements: configurable concurrency, reorder/later actions, duplicate detection, independent notifications, per-task logs, and richer error details.
- Added playlist/batch parsing for supported yt-dlp URLs.
- Added cookie profile import/export.
- Added filename templates.
- Improved backup/restore controls.
- Added Google as a search engine option alongside Bing, Baidu, and DuckDuckGo.
- Added release-readiness documentation, privacy/security guidance, third-party notices, and public CI cleanup.

## Verification

Latest release-prep verification command:

```powershell
.\gradlew.bat --console=plain -PSKIP_GO_BUILD=true testDiagnosticUnitTest assembleDiagnostic lintDiagnostic
```
