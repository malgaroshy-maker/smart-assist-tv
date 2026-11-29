# Smart Assist (Android TV)

Smart Assist is a Gemini voice assistant for budget Android TVs. It understands Arabic (including Libyan/Maghrebi
dialect) and English. It replaces Google Assistant on the remote's mic button.

It was built and tested on an Evvoli R4 (Android TV 11, Realtek RTD2851M, 2 GB RAM) on the Giga ISP in Libya. It's
part of [android-tv-kit](https://github.com/malgaroshy-maker/android-tv-kit), which installs and configures it with
Claude Code.

## Features (1.1.0)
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
