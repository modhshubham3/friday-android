# Friday (Android voice assistant)

Personal voice assistant in Kotlin. Free-tier LLMs with automatic failover.

## Status

- [x] Typed chat and push-to-talk with Gemini model chain, Groq fallback
- [x] Chat bubbles, 8 colour themes, 4 text sizes, conversation history
- [x] In-app updates
- [x] Five looks (Standard, Animated, Minimal, iOS Dark, iOS Light), icon buttons with motion
- [x] Chats saved on the phone, with a list of old chats
- [x] Wake word service (on-device Vosk model, downloaded from Settings > Hey Friday setup)
- [x] Hey Friday survives being closed only if the phone allows it: a Quick Settings tile and opening the app both turn it back on
- [x] A living screen: an orb that shows listening / thinking / speaking, drifting light, a greeting with suggestions, text that writes itself
- [x] Inbox for WhatsApp and Gmail: notifications kept (locked) on the phone, scored by a classifier that learns from thumbs up/down, read out in drive mode with spoken replies, evening summary
- [x] Tool calling: set an alarm, call a contact (opens the dialer), flashlight
- [x] Friday persona (F.R.I.D.A.Y. / J.A.R.V.I.S. style): calls you Sir or Boss, reports the result first, name and tagline on top of the chat, "FRIDAY" above each reply
- [x] Apps she looks after: Watchlist (summary, top picks by IMDb / Rotten Tomatoes / Metacritic, search, add, mark watched, rate) and a `briefing` status report across alarm, messages and Watchlist
- [ ] Week 2: tool calling (alarm, call, flashlight, music)
- [ ] Week 3: "Friday" wake word + foreground service
- [ ] Week 4: lock screen + battery-optimization handling

## Install and updates

1. First install: open https://friday-android.vercel.app on the phone and download the APK.
2. Open the app, tap Settings, and paste the Gemini API key. Keys stay on the phone only.
3. After that the app updates itself: on launch it reads `version.json` from the site and
   offers any newer build.

Every push to `main` is built in GitHub Actions. A commit whose message contains `[publish]` also commits the APK to `site/`, which Vercel serves.

## Layout

- `MainActivity.kt` - UI, SpeechRecognizer, TextToSpeech
- `Settings.kt` - API keys, model names, theme and text size saved on the phone
- `Look.kt` - colour themes, looks and text sizes, combined into one Style
- `llm/ModelHealth.kt` - remembers which models just failed so they are skipped for a while
- `inbox/` - the inbox: `FridayNotificationService` -> `NotificationParser` -> `Classifier` + `Scorer` -> `InboxDb` (sealed by `Vault`), `Inbox`, `InboxVoice`, `DriveMode`, `Digest`, `InboxActivity`
- `ui/` - `OrbView` (Friday's face) and `AuroraView` (drifting light), both drawn by hand
- `voice/` - "Hey Friday": `FridayService` (foreground service), `WakeWord` (Vosk), `ModelStore`, `Listener`, `Speaker`, `VoicePrompts`, `VoiceLog`
- `Assistant.kt` - which models to ask and the system prompt, shared by the screen and the voice service
- `Persona.kt` - how she sounds: the model's character prompt, Sir/Boss, the greeting, the wake-word acknowledgements
- `tools/PhoneTools.kt` - what Friday can do on the phone: alarm, call, flashlight, `briefing`, Watchlist
- `tools/WatchlistApp.kt` - reads and changes the Watchlist app through its `/api/sync` (one JSON per title, newest edit wins)
- `ChatStore.kt` - saved chats, one JSON file each
- `Updater.kt` - checks the site for a newer build, downloads and verifies it
- `llm/LlmProvider.kt` - interface every model backend implements
- `llm/LlmRouter.kt` - tries providers in order, falls over on failure
- `llm/GeminiProvider.kt`, `llm/GroqProvider.kt` - the two free backends

## Apps Friday looks after

Settings > Apps: paste the **Watchlist sync code** (Watchlist app > Sync > shows the code) and, if it moves, the site address.
Then: "Friday, watchlist mein kya hai?", "aaj kya dekhein?", "Dune add karo", "Oppenheimer dekh li, 5 star", "status report".

A change is called done only when the server's merged copy shows it. To add another app, give it a class like `WatchlistApp`,
two tool specs in `PhoneTools` (a view and an update), and list the view in `MODEL_WORDED` so the model analyses the facts instead of reading them out.
