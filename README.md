# Smart Assist (Android TV)

Smart Assist is a Gemini voice assistant for budget Android TVs. It understands Arabic (including Libyan/Maghrebi
dialect) and English. It replaces Google Assistant on the remote's mic button.

It was built and tested on an Evvoli R4 (Android TV 11, Realtek RTD2851M, 2 GB RAM) on the Giga ISP in Libya. It's
part of [android-tv-kit](https://github.com/malgaroshy-maker/android-tv-kit), which installs and configures it with
Claude Code.

## What is new in 1.4.1
- "Is there a match now? play it" plays the live match directly (`sports_today` with `param=play`).
- Questions about an app's catalog ("what romantic comedy movies are on Oscar?") get a list from the app's index; picking a row pilots the app (`app_catalog`).
- Pilot: a repeated click that changes nothing is retried as select + OK, then a tap. The run stops after 4 identical actions.
- Pilot: a season/episode helper selects the season tab and moves down to the episode list.
  - Known issue: on Oscar TV it can still open the wrong episode, because the episode tiles' labels are not matched yet.
- The assistant binding is restored automatically after updates (the mic button did nothing after one update).
- Long-press Back was dropped: this TV does not pass Back presses to accessibility services.

## What is new in 1.4.0
- **Netflix-style Home** (the "Smart Assist" launcher icon; Projectivy stays the TV launcher). The page is Arabic / RTL, so
  every row starts on the right. A **hero banner** (about 40 % of the height, poster scaled and cropped, gradient, big
  title, subtitle with time / channel / app / progress, buttons **▶ تشغيل** and **المزيد**) shows a smart pick, in this
  order: a live match of one of my teams (EPG, AYA / Oscar index cards, Wizzi channels) > the next big live match (beIN
  first) > my last unfinished film or episode > a new film. OK plays it. Below it compact rows (posters 150x220 dp, wide
  cards 260x146 dp; the focused card grows to 1.08 with a glow border):
  أكمل المشاهدة (progress bars) / فرقي (next fixture in Tripoli time, last result, league position "المركز 1 • 39 نقطة";
  OK plays the live match, otherwise a dialog with the next 3 fixtures, the last 3 results and the top 5) / مباريات اليوم
  (Wizzi guide + AYA + Oscar merged: the same two teams within 3 h are one card with source chips Wizzi / آية / أوسكار;
  live first; one source plays directly, several open the picker, an app source runs the pilot with "match X vs Y") /
  قنواتي المفضلة (favourites, else beIN 1-4 and MBC 1, with "الآن: programme") / جديد ورائج (newest Wizzi films and series
  plus Oscar's featured carousel) / أفلام مقترحة / مسلسلات / الإعدادات. Search (smaller, 56 dp, mic on the left) shows a
  compact grid. Rows load on their own coroutines, cached data first (team data also on disk), rows without data are hidden,
  posters decode small and only for bound cards, and the poster cache is cleared in onStop. ESPN fixtures, results and
  tables are cached 30 minutes. Mixed-direction subtitles use Unicode isolates ("م2 ح1 • 29:22").
- **Close apps fully.** Smart Assist finds what plays sound with `dumpsys audio` over its local adb (uid -> package) and
  closes apps with `am force-stop`.
  - Voice: "شنو اللي يشتغل؟" / "what is playing" names the apps playing sound; "سكر كل شي" / "stop everything" closes every
    non-system app except the protected list (SmartTube and VLC included, because you asked); "سكر <app>" force-stops it
    (new `stop_apps` action: param `all` / `playing` / `status` / `auto_on` / `auto_off`, or `package_name`).
  - Remote long-press Back: **not available on this TV** (the firmware does not pass Back presses to accessibility
    services). Use "سكر كل شي" or auto-stop instead.
  - Auto-stop: 30 s after you leave an app for the launcher or a screensaver, the app is force-stopped when it still plays
    sound or is a known streaming app. Never auto-stopped: SmartTube and VLC. Voice: "وقف الإيقاف التلقائي" / "شغل الإيقاف التلقائي"
    (on by default). It pauses while a pilot task or an index run is active.
  - Never stopped by anything: Key Mapper, the MATVT pointer, Projectivy, Smart Assist, system / Google packages
    (FLAG_SYSTEM, `com.google.*`, `com.android.*`) and the current keyboard.
  - A new App Pilot task force-stops the app of the previous task unless it is in front.
- **Fallback after failure.** When the pilot fails, times out, finds the app down or cannot find the title, Smart Assist
  searches the other sources (Wizzi catalogs and the AYA / Drama Live / Oscar index) for the same title, channel or match,
  says "ما لقيته في <app>، موجود في <sources>" and opens the picker overlay (through the TV's own adb `am start`, because
  background activity starts are blocked on Android 10+). Nothing found: the old failure message.
- Accessibility service: the key filter is now always on (`flagRequestFilterKeyEvents`); version 1.4.0 (versionCode 5).

### Trying 1.4 by hand (adb)
```
adb shell am broadcast -a com.tv.smartassist.TEST_TEXT -n com.tv.smartassist/.ConfigReceiver --es text "what is playing" --es lang en
adb shell am broadcast -a com.tv.smartassist.TEST_TEXT -n com.tv.smartassist/.ConfigReceiver --es text "شنو اللي يشتغل؟" --es lang ar
adb shell am broadcast -a com.tv.smartassist.TEST_TEXT -n com.tv.smartassist/.ConfigReceiver --es text "stop everything" --es lang en
adb shell am broadcast -a com.tv.smartassist.TEST_TEXT -n com.tv.smartassist/.ConfigReceiver --es text "سكر دراما لايف" --es lang ar
adb shell am broadcast -a com.tv.smartassist.TEST_TEXT -n com.tv.smartassist/.ConfigReceiver --es text "وقف الإيقاف التلقائي" --es lang ar
# fallback: pretend Drama Live failed on this goal (opens the picker overlay when another source has it)
adb shell am broadcast -a com.tv.smartassist.TEST_FALLBACK -n com.tv.smartassist/.ConfigReceiver --es goal "live match Barcelona" --es pkg com.sneig.livedrama
# auto-stop: start a streaming app, press Home, wait 30 s, then check that it is gone
adb shell input keyevent KEYCODE_HOME; sleep 35; adb shell dumpsys audio | grep "state:started"
adb logcat -d -s SmartAssistAutoStop SmartAssistStop SmartAssistTest
```
The `STOP ...`, `AUTOSTOP ...`, `LONGPRESS ...` and `FALLBACK ...` lines in the perf log show what ran.

## What is new in 1.3.0
Third-party apps: **AYA TV Pro**, **Drama Live** and **Oscar TV** (needs TDM). All of it uses the App Pilot accessibility
service (see "Enabling the App Pilot accessibility service" below); nothing runs for other apps.
- **Recipes (fast path).** Each app and intent (`live_channel`, `match`, `movie`, `series`) has a recipe of selector-based
  steps (text / description / view id / class, never node numbers). It is replayed first with the title or one keyword
  substituted; each step must find its selector within 3 s, otherwise the AI pilot continues from that step. Hand-written
  seeds: Drama Live live channel (closes the pop-up, finds the tile, walks the tabs and scrolls), AYA film/series and match,
  and a basic Oscar set (live, match, film/series search). A recipe is learned (`recipes.json`) only after a verified success
  (player hand-off, or a video screen); unsafe labels are never stored.
- **Idle-time index.** `app_index.json` (about 3,000 strings, loaded lazily, dropped on memory pressure) holds AYA's match
  list and film/series lists, Drama Live's channel names from every tab, and Oscar's live channels, matches and film/series
  lists. It runs only when the TV is idle: screen off, or the launcher in front for 10+ minutes, or 02:00-06:00 (then 2+
  minutes on the launcher, so a late movie is never interrupted). Any key press, screen-on or another app in front stops it
  at once. Full refresh every 12 h, match lists every 2 h while idle (an alarm tick every ~15 min checks two timestamps).
- **One search, you choose.** "شغل X" / "play X" looks in Wizzi and in the index. One source plays directly; several show the
  picker with one row per source (app name, time and LIVE for matches); "الأول / الثاني" works by voice. Naming an app
  ("على آية", "في أوسكار") skips the question.
- **Pop-ups close themselves** in those three apps: Drama Live's modder dialog (the ✕, never موقعنا / تليجرام) and its ad
  card, a generic ✕ / إغلاق / Close rule on ad-like dialogs, and skip/close-only interstitials. Download, install, update,
  login, Telegram and website controls are never clicked. Voice: "وقف إغلاق الإعلانات" (off) / "شغل إغلاق الإعلانات" (on).
- **Health check.** A list stuck on a spinner for 20 s or an error text marks the app down for 30 minutes; a video screen with
  no audio for 20 s marks the channel down. Smart Assist says "X لا تعمل الآن" and offers the next source (Wizzi first when
  it has the title; answer "الأول"). "هل آية شغالة؟" / "is Drama Live working?" gives a status. "شنو المباريات على أوسكار
  اليوم" reads the app's match list.
- **Oscar + TDM.** Aliases أوسكار / اوسكار / Oscar. TDM counts as a player only on a player screen; a TDM download or install
  screen (download, تحميل, install, تثبيت, %, progress) is unsafe: the pilot goes back twice and reports.
- Version 1.3.0 (versionCode 4). New permission: `WAKE_LOCK` (index runs only). The accessibility service config allows
  key-event filtering (always on since 1.4.0).

### Trying the indexer by hand (adb)
```
# all three apps, ignoring the idle rule and the stop-on-input rule (needs the accessibility service)
adb shell am broadcast -a com.tv.smartassist.RUN_INDEX -n com.tv.smartassist/.ConfigReceiver
# one app only (aya | drama | oscar | package name), optionally only the match lists
adb shell am broadcast -a com.tv.smartassist.RUN_INDEX -n com.tv.smartassist/.ConfigReceiver --es pkg aya --ez matches true
adb shell am broadcast -a com.tv.smartassist.DUMP_PERF -n com.tv.smartassist/.ConfigReceiver && adb logcat -d -s SmartAssistPerfDump
```
`INDEX ...`, `PILOT recipe ...`, `PILOT learned recipe ...` and `POPUP close ...` lines in the perf log show what ran.

## What is new in 1.2.0
- **Player controls rebuilt.** OK pauses / plays on the first press (VOD and series); nothing can steal OK unless
  you open the control row. Smart seeking: ◄/► = 10 s, hold to speed up (10 s, 30 s after ~1 s, 60 s after ~2 s,
  5 min after ~4 s) with a seek-preview time on the progress bar; keys 1-9 jump to 10-90 %, 0 to the start.
- **Control row** (press ▼ while the OSD shows; Back or ▲ leaves it): -10, play/pause, +10, Episodes (series), Next Ep
  (series), Audio, Subtitles, Speed (0.75 / 1 / 1.25 / 1.5), Aspect (fit / fill / zoom). The focused button is
  highlighted in blue with a white border. On live TV, press Menu twice for the row.
- **Audio and subtitles** from the media3 tracks (embedded subtitles included, TV-sized text). The language is
  remembered per series; Arabic subtitles are selected by default when an Arabic text track exists.
- **Episode browser** (side panel): season chips, rows with S/E, title, ✓ for finished episodes and a progress bar.
- **Auto next episode:** in the last 30 s a "Next episode in 10 s" card appears (OK = play now, Back = cancel). A
  "Skip intro" shortcut (▲) shows between 0:05 and 1:30 and jumps 85 s.
- **Better live TV:** the channel list shows now / next programme from the guide, a favourites filter, and long-press
  OK on a row toggles the favourite. Number keys zap by position in the list (1.5 s entry buffer for several
  digits), `00` or the last-channel key toggles back.
- **Voice while watching:** with the player on screen the assistant knows the position and state. Examples: "وقف" /
  "كمل", "رجع 30 ثانية", "روح للدقيقة 20", "الحلقة الجاية", "ترجمة عربي", "speed 1.25".
- **Smart Assist Home** (the new launcher icon, "Smart Assist"): search box + mic, and rows for Continue Watching,
  Live Sports Now, My Teams' next matches, Favourite Channels, Recommended Movies (new picks every day), Series and
  Settings. The old diagnostics screen is in the Settings row.
- **My team mode:** "add Barcelona to my teams" / "ضيف برشلونة لفرقي", "remove ...", "my teams". Every 6 hours and at
  boot the fixtures of your teams for the next 7 days become match reminders (the channel is found when the reminder
  fires). "How did Barcelona do?" and "La Liga table" use ESPN's public results and standings.
- **App Pilot:** "شغل مباراة برشلونة على آية" / "watch the Real Madrid game on AYA" / "افتح فيلم X في دراما لايف". For apps
  without deep links (AYA TV Pro, Drama Live, and Yacine / Oscar when installed) Smart Assist opens the app, reads the
  screen through an accessibility service and lets Gemini choose the next click (12 steps, 60 s at most). Matches
  with no app named still use the Wizzi channels first.

### Enabling the App Pilot accessibility service (adb)
The service must be added **without removing** the services you already use (Key Mapper, MATVT). Read the current
value first:
```
adb shell settings get secure enabled_accessibility_services
```
Then write it back with ours appended after a colon. Example when the current value is
`io.github.sds100.keymapper/.system.accessibility.MyAccessibilityService:net.mbc.shahidTV/.MatvtService` (use your own
value from the command above):
```
adb shell settings put secure enabled_accessibility_services "<CURRENT_VALUE>:com.tv.smartassist/.PilotAccessibilityService"
adb shell settings put secure accessibility_enabled 1
```
If the value is `null` (nothing enabled yet) use only `com.tv.smartassist/.PilotAccessibilityService`. The service reads
other apps only while a pilot task runs. Clicks use accessibility actions; if the TV ignores them, Smart Assist falls
back to `input keyevent` / `input tap` through its local adb authorisation.

## Features (1.1.0 and earlier)
- **Play by voice** from an Xtream IPTV account (Wizzi on Giga): live channels, movies and series. Playback uses a
  built-in Media3 player.
- **Resume where you stopped**, "continue watching", "latest episode", favourite channels.
- **Follow-up questions:** "what is this channel showing?", "the second one", "how many seasons does it have?"
- **TV guide** from MENA XMLTV sources: "when does Barcelona play?", "what's on beIN Sports 2?", tonight's matches.
- **Match reminders:** a banner 5 minutes before kickoff, then OK to watch. **Sleep timer.**
- **Prayer times** for Tripoli, calculated on the device. **Weather** from Open-Meteo for any city.
- **Auto-detect the HDMI input** that has a signal.
- Volume, media keys, opening apps, SmartTube/YouTube search.
- Arabic interface, with instant spoken replies through the TV's own text-to-speech.

## Setup (adb)
```
adb install -r SmartAssist.apk
adb shell pm grant com.tv.smartassist android.permission.RECORD_AUDIO
adb shell appops set com.tv.smartassist GET_USAGE_STATS allow
adb shell am broadcast -a com.tv.smartassist.SET_CONFIG -n com.tv.smartassist/.ConfigReceiver --es api_key '<GEMINI_KEY>' --es iptv_server 'http://your-xtream-server' --es iptv_user '<USER>' --es iptv_pass '<PASS>'
adb shell settings put secure voice_interaction_service com.tv.smartassist/.AssistantVoiceInteractionService
```
- Get a free Gemini key at https://aistudio.google.com/apikey.
- The config broadcast is protected by the `DUMP` permission, so it only works from `adb shell`.
- No keys or passwords are stored in the source or the APK.

## Testing without the mic
```
adb shell am broadcast -a com.tv.smartassist.TEST_TEXT -n com.tv.smartassist/.ConfigReceiver --es text "متى صلاة المغرب" --es lang ar
adb logcat -s SmartAssistTest
```
1.2 examples (same broadcast, change `--es text`; add `--ez ui true` to see the overlay):
```
# player_control (start something in the built-in player first)
--es text "رجع 30 ثانية" --es lang ar        --es text "pause" --es lang en        --es text "ترجمة عربي" --es lang ar
# my team mode, results, standings
--es text "ضيف برشلونة لفرقي" --es lang ar   --es text "my teams" --es lang en
--es text "how did Barcelona do lately" --es lang en   --es text "ترتيب الدوري الإسباني" --es lang ar
# App Pilot (needs the accessibility service, see above)
--es text "شغل مباراة برشلونة على آية" --es lang ar   --es text "watch the Real Madrid game on AYA" --es lang en
# 1.3: sources, health, pop-ups
--es text "شغل ام بي سي 2 في دراما لايف" --es lang ar   --es text "هل آية شغالة؟" --es lang ar   --es text "وقف إغلاق الإعلانات" --es lang ar
```

## IPTV player compatibility
Smart Assist plays streams in its own player. If that fails, it falls back to VLC and then to IPTV Smarters' internal
player. The IPTV Smarters hook was only tested with **IPTV Smarters 3.1.5.1**.

## Build
JDK 17, Android SDK 34:
```
./gradlew assembleRelease testReleaseUnitTest
```

## Docs
- `AUDIT.md`: the 1.0 audit.
- `PLAN.md`: the 1.1 plan.
- android-tv-kit's `docs/` folder: full technical notes.

## Disclaimer
Not affiliated with Google, IPTV Smarters, beIN, MBC or any IPTV provider. Use it only with an IPTV subscription you
are entitled to. Use at your own risk.
