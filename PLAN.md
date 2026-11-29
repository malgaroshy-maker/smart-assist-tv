# Smart Assist 1.1 — Improvement Plan

Based on [AUDIT.md](AUDIT.md). Decisions:
- **Scope:** everything in one build, tested at the end.
- **Voice:** instant local voice.
- **Location:** prayer times and weather for Tripoli.
- **Reminders:** ask first, then tune.
- **Lists:** small posters.

## A. Fixes

### A1. Security
- Protect `ConfigReceiver` with `android:permission="android.permission.DUMP"`. adb shell keeps working; other apps are blocked.
- Add a `Redact.url()` helper so `username/password` path segments become `***` in every log line.

### A2. Smarter answers
- `web_search` / `deep_answer` get Google Search grounding: `tools: [{type: "google_search"}]` on the Interactions call.
  The answer is spoken with its source (e.g. "according to Kooora…").
- System prompt rewrite, with 12 few-shot examples taken from real misroutes in the perf log:
  - Questions about a team, match or kickoff time → `channel_epg` (real guide), never `deep_answer`.
  - New `series_info` action ("how many seasons/episodes", "what is it about"). It answers from Wizzi's
    `get_series_info` (seasons, episode count, plot) plus search grounding for anything else.
- `play_series` adds `param="latest"` (the newest episode of the last season).

### A3. Playback fixes
- New `WatchStore` (JSON in filesDir):
  - Saves position every 10 s, on pause and on exit, for every movie and episode.
  - Over 90 % watched counts as finished.
- Resume rules:
  - "Play Wednesday" → resume the unfinished episode at its saved position, or the next one if it's finished.
  - Movies show "Resume from 42:10?" (OK = resume, ◄ = start over).
- "Close this app" inside the built-in player closes the player.
  - Remove `com.tv.smartassist` from `LAUNCHER_PACKAGES`; ignore only the overlay activity.
- Channel ▲/▼ stays inside the current category. A long press of OK opens a channel list for that category.
- Catalog sync per list:
  - Each list is fetched and cached on its own, so one timeout doesn't throw the rest away.
  - 20 s timeout for the big VOD/series lists.

### A4. Speed & RAM
| Change | Expected gain |
|---|---|
| Open the TLS connection to Gemini the moment the mic opens (in parallel with recording) | −300–600 ms |
| Hedged fallback: if primary has no first byte after 2.5 s, fire the backup model in parallel and take the first answer | 7 s worst case → ~4 s |
| Adaptive end-of-speech: 400 ms after short commands, 650 ms once speech is longer than 1.5 s (stops mid-sentence cut-offs) | fewer retries |
| Local TTS starts immediately. Neural voice only for answers over 100 chars and only if ready within 1.5 s | no more 5 s silence |
| Catalog kept compact in memory (no plots, interned category names); dropped on `onTrimMemory`; reloaded from disk cache when needed | 103 MB → ~50 MB target |

## B. New features

### B1. Follow-up chat
- `ConversationState` keeps the last 4 turns plus a "now playing" record (title, type, id, season/episode,
  channel) for 10 minutes.
- These are sent as a short context block in the system prompt. That makes "how many seasons does it have?",
  "play the next one", "what is this movie about?" and "louder" work without repeating the name.
- After an answer the overlay keeps listening for 4 s (OK to talk again, Back to close).

### B2. Continue Watching
- Voice: "continue watching" / "كمل المسلسل" lists the 5 most recent unfinished items, using the B4 picker.
- Favourite channels: "add this channel to favourites" / "my channels". ▲/▼ in the player can cycle favourites only.

### B3. Reminders & timers
- **Match reminders** ("remind me when Barcelona plays"):
  1. Finds the match in the EPG.
  2. Sets an `AlarmManager` alarm 5 min before kickoff.
  3. Shows a banner: "Barcelona starts on beIN 2. OK to watch".
  - This needs the `SYSTEM_ALERT_WINDOW` app-op, granted once via adb.
  - Reminders survive a reboot (`BOOT_COMPLETED`).
- **Sleep timer** ("turn off the TV in 30 minutes"):
  - A 1-minute warning banner, then standby.
  - **Risk:** apps can't put the TV to sleep directly. Plan: send `KEYCODE_SLEEP` through the pointer app's
    already-authorised local-ADB InjectServer. I'll verify this on the TV first and fall back to "screen off + mute"
    if it doesn't work.
- **Daily sports digest:** "what matches are on tonight" lists today's beIN/AD Sports games from the EPG.

### B4. Pick from results
- Recommendations, search results and Continue Watching open a focusable list (up to 6 rows):
  - Each row shows a small poster (`stream_icon` / `cover`, decoded at 160 px, 3 MB LRU cache), title, year, rating.
  - D-pad to select, OK to play, Back to close. The list does not auto-dismiss.
- Voice works too: "the second one" / "الثاني".

### B5. Arabic interface
- `values-ar/strings.xml` for all UI and spoken messages.
- The overlay, player OSD and errors follow the language you spoke in (`decision.language`) and fall back to the TV locale.
- RTL layout check on the overlay and the list.

### B6. Auto-detect HDMI
- "Switch to the working HDMI" / "شغل الـ HDMI الشغال":
  1. `TvInputManager.getInputState()` finds the inputs with a signal (`INPUT_STATE_CONNECTED`).
  2. Exactly one → switch to it. More than one → pick from a list.
- Named HDMI switching keeps using Projectivy.

### B7. Prayer times & weather (Tripoli)
- **Prayer times** are computed on the device (Egyptian General Authority method, Tripoli 32.89 N / 13.19 E).
  No network needed.
  - "When is Maghrib?" / "متى المغرب؟" and "next prayer".
  - Optional on-screen banner at adhan time (off by default; toggle by voice).
- **Weather** from Open-Meteo (free, no key): "weather tomorrow", "is it going to rain?". Other cities by voice.

## C. Quality
- **Text-test hook:** a `TEST_TEXT` broadcast (DUMP-protected) that runs a typed command through the same pipeline
  without the mic. I'll use it to run a regression list of ~40 Arabic/English commands over adb before handing over.
- **Unit tests:** `TextNorm`, episode picking, resume rules, prayer-time calculation, Redact.
- **Version:** 1.1.0 (versionCode 2). Signing key stays the same, so it updates in place and keeps your key, login
  and history.
- **Friend kit:** rebuild `apps/SmartAssist.apk` and update the docs after you approve the build.

## Order of work (one build)
1. A1 security + A3 playback + `WatchStore`. Other features depend on it.
2. A4 speed/RAM + local-first voice.
3. A2 grounding/prompt + B1 follow-ups (same prompt work).
4. B4 picker UI, then B2 Continue Watching on top of it.
5. B3 reminders/sleep, B6 HDMI, B7 prayer/weather.
6. B5 Arabic strings across everything.
7. Text-test regression on the TV, memory check, then hand over for real-voice testing.

## Not included
- Setup screen without ADB (you didn't pick it). Your friend's kit keeps using the adb `SET_CONFIG` step.
- Wake word ("Hey…"). The remote mic button stays the trigger, which saves RAM and battery.
