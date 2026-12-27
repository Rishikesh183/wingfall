# Wingfall

**Tell Drift what you want done on your phone, and watch it do it.**

Wingfall is an Android assistant that works across your apps. Say or type a goal. Drift reads the screen, takes one step at a time, checks each result and tells you what it found. You can stop it at any moment.

> "Search Google Maps for Taj Mahal and note its rating, then Eiffel Tower, then note the first YouTube video for Telugu cooking, work out 72 × 38 in Calculator, open the Stopwatch in Clock, then tell me all the results."

[![Drift finds a mouse on Amazon, asks before adding it to the cart and looks up a review on YouTube, then compares cinemas on BookMyShow and District](docs/demo.gif)](docs/demo.mp4)

**[Watch the full demo](docs/demo.mp4)** (2 min 16 s, no sound): planning an afternoon, shopping, picking a movie show and drafting a news post. Recorded on a real phone, with the working parts at 3× speed, waiting cut and private details blurred.

## What it can do

- **Long tasks across apps.** It keeps notes as it goes, for up to 60 steps or 10 minutes.
- **Follow-ups.** Ask "which of the two has more reviews?" and it answers from what it already saw.
- **Voice.** Speak a request, have a live talk, or turn on the "hey rishi" wake phrase.
- **Quick answers on the phone.** Sums, conversions, timers, world time and app launches need no model.
- **English, Telugu and Hindi.** Simple commands and questions work in all three, spoken or typed. The app's own texts are in English.
- **Your choice of model.** Gemini Nano on the phone, a hosted model, your own server, or Claude Code or Codex on your laptop.

## How it stays safe

```text
goal → read the screen → choose one step → safety check → look again → act → verify
```

- It never pays, books, sends or deletes by itself.
- It asks before changes, and an approval works once.
- Payment apps can be opened but are never read or operated.
- Text on the screen is treated as information, never as instructions.
- Sharing the screen with a model is off until you turn it on.

## Build

You need JDK 17, the Android SDK and a phone with Android 12 or later.

```bash
./gradlew assembleDebug
adb install -r build/outputs/apk/debug/wingfall-debug.apk
```

Then open Wingfall, choose a model, and turn on **Wingfall Control** in Android's Accessibility settings. To use your laptop as the model, see [laptop/README.md](laptop/README.md).

Run the tests with `./gradlew testDebugUnitTest`.

## Status

Experimental, and tested mainly on one Samsung phone with Android 16. Reading busy websites is still unreliable: some pages show Drift too little to work with.

## Credits

Inspired by other open source projects, and built on ideas and some code from them. Their notices are in [LICENSE](LICENSE) and [the licenses folder](src/main/assets/licenses).

Wingfall is under the [MIT license](LICENSE).
