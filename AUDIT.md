# Smart Assist — Audit (2026-11-29)

Scope: all 22 Kotlin files (~5,000 lines), manifest, build config, plus live checks on the TV
(memory, permissions, the last 45 entries of the perf log).

## Live numbers from the TV
| Metric | Value | Verdict |
|---|---|---|
| Time from pressing mic to action | ~3 s of recording + ~1.5 s Gemini, so **about 4.5–5 s** | OK, could be ~1 s faster |
| Fallback case (primary model stalls) | 6–7 s | Wastes the 5.5 s fail-fast window |
| Neural voice answer (synthesis + playback) | **13–17 s** | Up to 5 s of silence before it speaks |
| RAM, always resident (bound voice service) | **103 MB PSS** (46 MB Java heap) | Heavy on a 2 GB TV with 92 MB free |
| Misrouted commands in the log | 4 of 45 | See bugs 4–6 |

## Bugs
1. **[Security, high] `ConfigReceiver` is exported with no permission.** Any app on the TV can send
   `SET_CONFIG` to change the IPTV server, and the app then sends the saved username and password to that
   server. It can also swap the Gemini key or start playback. Fix: add `android:permission="android.permission.DUMP"`
   (adb shell still has it, normal apps don't).
2. **[Security, low] IPTV password written to logcat.** It happens inside the stream URLs, in
   `XtreamClient` (HEAD-check warning) and in `TvPlayerActivity.onPlayerError`.
3. **"Web search" never searches the web.** `answerDeepOrSearch` sends a plain prompt with no
   `google_search` tool. Real-time questions (scores, news, weather) get answers the model makes up.
4. **Real-time sports questions are misrouted.** For example, "متى مباراة برشلونة اليوم؟" went to `deep_answer`
   (and got a made-up answer) instead of `channel_epg`, which holds the real guide.
5. **Series questions are misrouted.** "How many episodes in Wednesday?" went to `recommend_series`. There's no
   series-info action and no follow-up context.
6. **Unsupported requests:**
   - "Switch to the working HDMI" was asked 3 times; there's no automatic detection.
   - "Latest episode" isn't supported; only "next" is.
7. **Resuming a series skips an episode.** Progress is saved when an episode *starts*, so "play Wednesday" later
   jumps to the next episode even if you stopped halfway. Movies and episodes never resume from where you stopped.
8. **"Close this app" doesn't work while the built-in player is open.** `com.tv.smartassist` is in `LAUNCHER_PACKAGES`,
   so the player is ignored and the previous app gets killed instead.
9. **Channel up/down cycles through every channel**, including FR:/US:/backup feeds, instead of staying in the current
   category.
10. **The catalog sync is all-or-nothing.** It downloads 6 large lists with an 8 s call timeout. If `get_vod_streams`
    times out, the whole sync fails and nothing is saved.
11. **Results disappear on their own** 1.4–2.6 s after the speech ends. You can't pick item 2 of 3 with the remote.
12. **End-of-speech detection is tight** (400 ms of trailing silence), so it cuts off people who pause mid-sentence.
    "00:00:01 on MBC 3" in the log is a sign of this.

## Code health
- No tests. Release builds are signed with the debug key. `versionCode` is 1.
- All UI and spoken errors are English only, even when you speak Arabic.
- The key, IPTV login and model can only be set via adb. That's a blocker for the friend kit.
- Model names are hard-coded in 3 places.
