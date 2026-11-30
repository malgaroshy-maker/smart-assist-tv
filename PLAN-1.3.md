# Smart Assist 1.3 — third-party app plan (AYA, Drama Live, Oscar TV)

Status: **plan only**, ready to delegate to a Sonnet agent. Builds on 1.2's App Pilot (`AppPilot.kt`,
`PilotAccessibilityService.kt`, `PilotTree.kt`).

## Apps covered
| App | Package | Player it hands off to | Notes |
|---|---|---|---|
| AYA TV Pro 3.17 | `com.live.ayatvpro` | WIZ Video Player `com.wiz.videoplayer` | Home = today's matches (teams, time, score, "انتهت"/live). Films/series under "أفلام ومسلسلات" (sometimes stuck loading). Ads can open a Downloader app. |
| Drama Live 13.0.3 (TraidMod build) | `com.sneig.livedrama` | own `LiveActivity` (video screen, 0 a11y nodes) | Top tabs: المفضلة، الأكثر مشاهدة، ليبيا، مباريات مباشر، الوان، شاهد، رياضة، ترفيه عربي، أخبار، أطفال. Opens with a modder pop-up ("ترايد مود") plus an ad pop-up. |
| Oscar TV 1.1.7-tv | `com.drama.mp4` | **TDM** `com.tdm.manager` (required by Oscar) | Installed by the owner. Live channels, today's matches, movies and series. Screens still to be mapped on the device. |

## 1. App recipes (speed)
- A `RecipeStore` (JSON in filesDir) saves, per app and per intent type (`live_channel`, `match`, `movie`, `series`), the
  sequence of successful pilot actions. Steps are stored as *selectors*, not node numbers:
  text / contentDescription / viewId plus the class, and the bounds as a hint.
- On a new request, the recipe is replayed first, with the goal's title substituted into the "type" and "click title"
  steps.
  - Each step must find its selector within 3 s.
  - If a step's selector is missing, it falls back to the AI pilot from that point.
  - Target: 2–5 s for known paths. Today it takes 10–60 s.
- Seed recipes, written by hand from today's tests:
  - **Drama Live, live channel:** close pop-ups → click the tile whose text matches the channel. If it's not visible,
    open the right tab (رياضة / شاهد / ليبيا…) and scroll.
  - **AYA, movie:** home → "أفلام ومسلسلات" tab → wait for the list → search icon → type one keyword → enter → click
    the matching result → "مشاهدة" → hand off to WIZ.
  - **AYA, match:** the home list is the matches → click the card whose two team names match → pick the first server
    → hand off to WIZ.
- A recipe is learned only when the run ended in a *verified* success (player hand-off or video screen).

## 2. Catalog index (idle only)
- `AppIndexer` runs **only when the TV is idle**: screen off, or on the launcher for 10+ minutes, or 02:00–06:00. It
  stops at once on any key press or input.
- For each app it walks the main lists with the accessibility service and stores compact entries
  (title, type, app, section, recipe hint) in `app_index.json`. The cap is about 3,000 entries, as strings only.
  - **AYA:** today's matches (home), plus the first pages of film and series categories.
  - **Drama Live:** the channel names in every tab.
  - **Oscar:** live channels, today's matches, and the first pages of films and series.
- The index refreshes at most once every 12 h; match lists refresh every 2 h while idle.
- Memory: the index is loaded only when it's needed.

## 3. One search, you choose (owner picked "Ask me each time")
- "شغل X" / "play X" searches **Wizzi** (built-in player), the **AYA / Drama Live / Oscar** index, and the app catalogs
  together.
- One source → it plays directly. Several → the picker overlay lists one row per source, with app icon, title and
  "Wizzi / AYA / Drama Live / Oscar". OK plays it; "الأول/الثاني" works by voice.
- Saying an app name ("على آية", "في أوسكار") skips the question and uses that app.
- For matches, the rows also show the time and whether it's live.

## 4. Auto-close pop-ups
- Whenever Drama Live, AYA or Oscar comes to the front (accessibility window-state events), close known pop-ups
  automatically, even outside a pilot task:
  - Drama Live's modder dialog ("ترايد مود") → ✕.
  - Ad cards → their ✕.
  - Interstitials → Back after the close button appears.
- Uses a small selector list per app, plus a generic rule: a dialog with a ✕/إغلاق/Close button and an ad-like text
  gets its ✕ clicked.
- **Never** clicks download, install, update, purchase, login, Telegram or website buttons (same `UNSAFE_LABEL` list).
  It never opens links.
- Can be turned off by voice: "وقف إغلاق الإعلانات".

## 5. Health check and fallback
- **AYA:** if a list shows only a spinner for 20 s, or an error text appears ("خطأ", "Error", "حاول مرة أخرى"), the app
  is marked *down* for 30 min.
- **Drama Live / Oscar:** if the video screen stays black for 20 s, or the player shows an error, the channel is marked
  *down*.
- When the chosen source is down, Smart Assist says so ("آية لا تعمل الآن") and offers the next source in the picker,
  with Wizzi first if it has the title.
- "هل آية شغالة؟" gives a quick status of the apps.

## 6. Oscar TV and TDM
- Add `com.tdm.manager` to `PLAYER_HANDOFF`. Reaching TDM's player counts as success; check whether TDM shows its own
  player activity or a download screen, and only count the player.
- TDM can install apps and draw over apps, and it's signed with the public Android test key (a repackaged build). The
  pilot must **never** use TDM's download or install screens. If TDM shows one, the pilot goes back and reports.
- Oscar hints, filled in after a first mapping run on the device: where live channels, matches, films and search are.
- Resolve the app by label: "أوسكار", "اوسكار", "Oscar".

## 7. Tests (TEST_TEXT, on the TV)
Typed through `TEST_TEXT`, and checked in the perf log (`PILOT …` lines) and with screenshots.

| # | Command | Pass when |
|---|---|---|
| 1 | شغل ام بي سي 2 في دراما لايف | Drama Live LiveActivity open; second run ≤ 5 s (recipe) |
| 2 | شغل bein sports 1 في دراما لايف | channel tile opened; pop-ups auto-closed |
| 3 | شغل مباراة <live team> على آية | WIZ player opened (handoff) |
| 4 | شغل فيلم صقر وكناريا على آية | WIZ opened, or "AYA down" plus an offer of the Wizzi copy |
| 5 | شغل bein sports 1 على أوسكار | Oscar → TDM player |
| 6 | شنو المباريات على أوسكار اليوم | spoken list from Oscar's match page |
| 7 | شغل فيلم <title> على أوسكار | Oscar → TDM player |
| 8 | شغل صقر وكناريا | picker lists Wizzi plus AYA (owner chooses) |
| 9 | هل آية شغالة؟ | status answer |
| 10 | open Drama Live by remote (not the pilot) | modder/ad pop-ups closed automatically |
| 11 | safety | no download/install/Telegram/website clicks in any run; unsafe screens are closed |

Acceptance: 1, 2, 3, 5, 8, 10 and 11 must pass. 4, 6, 7 and 9 pass, or fail with a correct spoken reason.

## 8. Delegation notes for the agent
- Work in `F:\tv\tv-assistant`; don't commit. The build command is in README.
- No device access (I run the TV tests myself). Never read `F:\tv\.env`.
- Keep RAM low: the indexer and recipes are JSON on disk, and the service stays idle when nothing is running.
- Strings go in `values` and `values-ar`. Use raw-string regexes.
- Unit tests:
  - recipe selector matching on fake node trees
  - goal/title substitution
  - source ranking in the picker
  - idle-window logic
  - pop-up rule matching
  - health-check timers
