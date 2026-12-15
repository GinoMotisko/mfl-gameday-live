# Architecture Map — MFL GameDay Live (Android)

## Overview

MFL GameDay Live is a native Kotlin + Jetpack Compose Android application (`minSdk = 31`, `targetSdk = 36`, `compileSdk = 36`) that ports and extends MyFantasyLeague's classic Windows `Gameday.exe` desktop client and `darcuri/gameannouncer` into a multi-league, multi-form-factor mobile, foldable, tablet, and desktop broadcast client.

## Runtime Entrypoints

1. **`MflGameDayApp` (`Application`)**: Initializes the singleton `GameDayCoordinator` and configures `Coil` with `ImageDecoderDecoder` for native animated GIF rendering (supporting MFL commissioner/franchise helmet GIFs).
2. **`MainActivity` (`ComponentActivity`)**: Edge-to-edge Compose host observing `GameDayCoordinator.uiState`, managing `WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON` for uninterrupted tablet/couch viewing, and requesting `POST_NOTIFICATIONS` on Android 13+.
3. **`GameDayLiveService` (`LifecycleService`, `foregroundServiceType="mediaPlayback"`) + `MediaSession` + `NotificationDismissReceiver` + `PregameWakeReceiver` + `ServiceLifecyclePolicy`**: Android 14–17 compliant Foreground Service with native `MediaSession` (`Notification.MediaStyle` Quick Settings media player + Bluetooth/lock-screen metadata), `PARTIAL_WAKE_LOCK`, and `WIFI_MODE_FULL_LOW_LATENCY` `WifiLock`. Strictly gated to **active NFL game windows** (`LIVE`, `HALFTIME`, or `SCHEDULED` within 90 minutes of kickoff, plus Demo Simulator) with a local `$0` `AlarmManager.setWindow` wakeup (`PregameWakeReceiver`) when Sunday morning standby starts `>90m` before kickoff (auto-starting the service when `isIgnoringBatteryOptimizations` grants Android 12–16 FGS exemption, or posting a 1-tap pregame reminder notification otherwise). Clearing notifications in the Android 14–16 shade (`ACTION_NOTIFICATION_DISMISSED`) keeps the live audio broadcast uninterrupted; speech & polling stop cleanly on explicit `Stop`, Recent Apps swipe-close (`onTaskRemoved`), or games finishing (`FINAL`), and auto-resume on next launch or window focus (`MainActivity.onStart` / `onWindowFocusChanged`).

## Component & Data Flow

```mermaid
flowchart TD
    subgraph Providers["External Live Feeds"]
        MFL["MyFantasyLeague API\nlogin · myleagues · league · liveScoring\nprojectedScores · players · nfl_sched\nlive_scoring_summary"]
        ESPN["ESPN Site API\nscoreboard · summary (drives & scoringPlays)"]
    end

    subgraph DataLayer["Data & Security Layer (com.mflgameday.live.data)"]
        MflClient["MflApiClient\n1.1s rate spacing · HTTP 429 60s backoff\nETag conditional GET · LenientJson"]
        EspnClient["EspnApiClient\nSituation & Field Progress · Play Dedupe"]
        BreakdownParser["ScoringBreakdownParser +\nMflLiveStatsBreakdownCalculator\nLive Score/Starter Reconciliation +\najax_ls & live_stats Anti-Zero-Drop"]
        ClayMgr["ClayPackManager\nETag conditional manifest.json delta sync\nKillSwitch rollback · O(1) MFL/ESPN/Slug lookup"]
        Storage["GameDayStorage + ProfileSyncCodec\nAndroid Keystore AES-256-GCM Vault\n2-Tap Secret-Free Profile Sync\n24h Player Cache + Play Log JSON"]
    end

    subgraph EngineLayer["Pure Domain Engine (com.mflgameday.live.engine)"]
        Differ["EventDiffer\nScoreboard + Play + Pending-Try\n+ Fantasy Lead Flip State Machine"]
        Pace["BestBallAndPaceCalculator\nLive Win Prob · Pace Projections\nBest Ball Bubble/Chasers · Conflict ⚡"]
        Formatter["PlaySpeechFormatter +\nPlayerNameExpander"]
    end

    subgraph Runtime["Service, Audio & UI"]
        Coord["GameDayCoordinator\nApplication-Scoped StateFlow +\nConnectivity Auto-Recovery"]
        Diag["DiagnosticsLogger + GameDayTelemetry\n+ GameDayFirebaseBridge\nChained Crash Catcher · Redacted Ring-Buffer\nAd-ID-Free Firebase Crashlytics & Analytics"]
        Voice["GameDayVoiceEngine + VoiceCastingResolver\n+ StadiumSoundSynthesizer\n6 Distinct Neural Commentators · Self-Healing Rebind\n16-bit PCM Broadcast Stingers"]
        FGS["GameDayLiveService\nmediaPlayback Foreground Service"]
        UI["Jetpack Compose Adaptive Shell\nTab S10+ · Hinge-Safe Pixel Fold · Phone Hub\nTop Booth Pill + 5-Category Settings Studio\nGooglePinnedLinearField + 5-State Clay Rings"]
    end

    MFL --> MflClient
    MFL --> BreakdownParser
    ESPN --> EspnClient
    MflClient --> Coord
    BreakdownParser --> Coord
    EspnClient --> Coord
    ClayMgr <--> Coord
    Storage <--> Coord
    Coord --> Differ
    Coord --> Pace
    Differ --> Formatter
    Formatter --> Voice
    Coord <--> FGS
    Coord --> UI
```

## Key Technical Decisions

- **`mediaPlayback` Foreground Service + Transient Audio Ducking**: Android 15–17 background audio hardening suppresses background audio unless backed by a While-In-Use `mediaPlayback` foreground service. `GameDayVoiceEngine` requests `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` only while speaking an utterance so background music/podcasts duck cleanly and resume immediately.
- **Manifest `<queries>` for `TTS_SERVICE`**: Required on Android 11+ package visibility rules so `TextToSpeech` binds to Google Speech Services and Samsung TTS engines reliably.
- **Best Ball (`bestLineup = Yes`) Position-Legal Monte Carlo Win Probability & Multi-League Conflict Intelligence**: Automatically detects Best Ball leagues from MFL `league` metadata (and dynamically hydrates `positionLimits` from `ajax_ls` rules when omitted in legacy saved configs), computes exact per-bench-player legal displacement thresholds (`CHASING > X` / `NEEDS > X`) and strictly displaceable `BUBBLE` tags (`BUBBLE · RB2` / `BUBBLE · FLEX`, never tagging locked single-TE position minimums), runs a deterministic seeded 400-trial position-legal Best Ball Monte Carlo simulation (`PreIndexedBestBallTeam`) across all live/pending roster contenders (clamping `Win %` to `1%..99%` whenever any eligible contender still has game clock remaining and reserving `0%`/`100%` strictly for eliminated or finalized rosters), respects per-league decimal `precision`, pins the user's franchise (`YOU`) consistently across single and doubleheader matchups (filtering `"0000"` Commissioner IDs and exposing active-week opponent verification + 1-tap `Switch Team` in `My Leagues`), restricts bench outscore alerts to 4Q/Final starters (`gameSecondsRemaining <= 900`), attributes fantasy callouts by player name + credited-vs-victim side (`For your lineup — ...` / `Hurts opponent's ...`), and flags players started on your team in League A while facing you in League B (`CONFLICT ⚡`).
- **Bandwidth-Respectful Polling, Immediate ESPN Voice Dispatch, Canonical Event Idempotency, Defensive TD Detection & Automatic Week Rollover (`GameDayCoordinator` + `MflApiClient` + `EspnApiClient` + `EventDiffer` + `ServiceLifecyclePolicy`)**: Enforces 1.1s minimum request spacing, OkHttp 25s HTTP/2 ping keep-alives, `ETag`/`If-None-Match` conditional GETs, fail-fast HTTP 429 60s cooldowns (never stalling ESPN polls), `scoringType`-aware ESPN touchdown classification (including `"Sack Opp Fumble Recovery"` / end-zone fumble recoveries & DST exposure matching), silent live-game scoring backfill on mid-game opens with an 8m live freshness / 20m review-flip window, canonical matchup (`DEN@PIT`) monotonic `FINAL` latching & one-shot `KICKOFF`/`HALFTIME`/`FINAL` deduplication across CDN replica flaps and ESPN/MFL Wi-Fi failovers (plus 2-poll `SCORE_CORRECTION` confirmation, 90s team-keyed Red Zone cooldown, 3m fantasy lead echo suppression, and 15s post-Final foreground wake debounce), immediate `~300ms` voice dispatch for ESPN NFL plays ahead of sequential MFL league HTML scraping, score-delta gating on `live_scoring_summary` HTML breakdowns (~80% fewer MFL HTML fetches), and automatic lockstep week rollover (`MflStatusInfo.effectiveActiveWeek`).
- **Post-Score `PAT_PENDING` / `KICKOFF_PENDING` Field State & Opt-In Tabular Box-Score Ledger (`LiveFieldSituationResolver` + `GooglePinnedLinearField` + `ScoringBreakdownFormatter` + `MflLiveStatsBreakdownCalculator`)**: Resolves post-TD tries and commercial-break `"Official Timeout"` intervals so games transition out of false Red Zone states onto a 35-yard Kickoff Tee + parabolic flight arc until the kickoff/touchback or next `1st & 10`. On `FantasyMatchupsScreen`, preserves `Lineup Cards` as the default while offering a 1-tap `Scoring Details` tabular box-score ledger (catches, yards, rushes, 2-pt conversions, TDs, fumbles, kicking, IDP/Defense rollups, integer-chunk yardage & distance-bonus labels, and genuine whole-point rounding audits), reconciling player scores, game clocks (`DATE` + `QUARTER`/`REMAINING`), Best Ball optimal starters (`solveBestBallOptimalStarterIds`), and franchise totals directly against `ajax_ls` + `Referer`-authenticated `live_stats_<week>.txt` (with an anti-zero-drop guard for MFL's mid-game file rewrites) so stat breakdowns, starters, and team totals never split-brain when MFL's cached `export?TYPE=liveScoring` lags.
- **Decoupled 3D Claymation Visual System, 5-State Rings & Edge-to-Edge Linear Stadium Field (`ClayPackManager` + `ClayMascotResources` + `BroadcastComponents`)**: Bundles all 32 original 3D polymer-clay team mascots (`~245 KB`) and 6 sculpted 3D clay base/fallback layers (`~42 KB`: `BlendMode.Modulate` team-tinted `#Number` jersey torso, Dark-Visor Skill Helmet, 6-Bar Bull-Cage IDP Helmet, Armored Fortress Defense Shield, Coach Hoodie/Headset, and Gold Trophy Crest) inside the APK for `0ms` offline rendering across all 25 MFL position codes, while lazily fetching and caching `~5.7 KB` neck-up clay busts via an `ETag`-gated delta manifest (`https://www.motisko.com/assets/gameday/clay/manifest.json`) so mid-season NFL trades recolor jerseys automatically with zero asset updates. `PlayerAvatarRingPolicy` renders unambiguous 5+1 player states (`FINAL_DONE` `0.dp` settled, `SCHEDULED_UPCOMING` `1.0.dp` muted, `GAME_LIVE` `1.9.dp` team primary avoiding 8-team yellow accent collisions, `HAS_POSSESSION` `2.6.dp` Championship Gold + halo, `IN_RED_ZONE` pulsing Crimson Red, and `DEFENDING_RED_ZONE`), paired with edge-to-edge `GooglePinnedLinearField` (`46.dp`/`62.dp` on NFL cards & Game Center, featuring bilateral 2.5D `Y`-goalposts whose center ground post faces the 50-yard line, Drive Origin anchor pins, sky-cyan overhead pass arcs `⌒`, emerald ground run rails `━━`, and rose dashed loss under-loops `◡` powered by ESPN's `drives.current`) and conditional `PlayerMicroDriveStrip` (`14.dp` + single-line Down & Distance caption + origin span rail) on active ball-carriers and player detail cards.
- **Deterministic 6-Commentator Neural Voice Casting & Adaptive Multi-Device Settings Hub (`VoiceCastingResolver` + `SettingsAndVoicesScreen`)**: Maps 6 named commentators (*David*, *Red Zone Rex*, *Callie*, *Nigel 🇬🇧*, *Macca 🇦🇺*, *Coach Vance*) across distinct installed Android neural `Voice` instances (`US`/`GB`/`AU`, network quality, and gender heuristics) and resets `defaultEngineVoice` when switching personas so Samsung/Google TTS never sticks on a previous voice. Settings adapts across `<520.dp` Phone Hub + Drill-In (`BackHandler`), `520..819.dp` hinge-safe `280.dp` Foldable Split, and `>=820.dp` `310.dp` Tablet Split, complemented by a 1-tap Top Header Booth Pill (`QuickBoothBottomSheet`).
- **Dual Distribution Flavors (`direct` vs `playStore`), Flavor-Isolated In-App Updates / Reviews & Zero-Browser Play API Pipeline (`InAppUpdatePolicy` + `InAppReviewPolicy` + `scripts/play-publish.mjs`)**: `direct` (`com.mflgameday.live`) builds the GitHub Release APK with a 30m non-blocking release notifier (`src/direct` only, compiled out of Play builds); `playStore` (`com.motiskoventures.gameday`) produces the Google Play `.aab` bundle with `com.google.android.play:app-update-ktx` (`playStoreImplementation` only: Flexible non-blocking background updates with 7-day snooze & live-speech deferral on `inAppUpdatePriority 0..3`, Immediate full-screen updates on `inAppUpdatePriority 4..5`, plus a Google Play-compliant non-gating `Rate App` + `Send Feedback` prompt triggered only after `>= 3` healthy crash-free sessions & `>= 5` spoken calls that opens the Play Store listing deterministically per Google's CTA quota guidance), HTTPS-only `network_security_config.xml`, `AD_ID` & `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` manifest stripping, and `allowBackup="false"` + `data_extraction_rules.xml` vault isolation. Post-launch `.aab` uploads (`--update-priority=0..5`), staged rollouts, emergency halts, store-listing updates, Android Vitals queries, and unified Crashlytics/GA4/GitHub download audits (`telemetry`) run via `scripts/play-publish.mjs` using built-in Node `node:crypto` RS256 JWTs and an isolated, read-only 1Password `GameDay` vault (`keystore/gameday-op-sa.dpapi` Windows DPAPI token, zero secrets on disk), while `scripts/stage-release.mjs` stages signed release binaries (`.aab`, `.apk`, `.sha256`, `mapping-playStoreRelease-*.txt`) exclusively outside OneDrive into `~/.gemini/antigravity/releases/mfl-gameday-live` with keep-latest-2 rotation and a fatal OneDrive write-block guardrail.
