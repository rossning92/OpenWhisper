# Open Whisper

Speech-to-text for Android. Dictate into other apps with a floating button using on-device models or your own transcription server.

https://github.com/user-attachments/assets/49acff04-5619-49ba-93c3-5d43468ca49a

On-device dictation demonstrated in a local chat.

<p>
  <img src="docs/screenshots/01-ready.png" width="240" alt="Settings and floating dictation button">
  <img src="docs/screenshots/02-models.png" width="240" alt="Offline model picker">
</p>

Open Whisper uses Parakeet or Qwen3-ASR via transcribe.cpp, or an OpenAI-compatible self-hosted transcription server. Recordings are limited to 5 minutes.

Parakeet transcription streams while recording, so long dictations need little final processing. Qwen3-ASR uses batch transcription.

- Requirements: Android 8.0+ and an ARM64 CPU with FP16 SIMD and dot-product support.
- Setup: open the app, grant microphone and overlay permissions, choose Parakeet (English, 731 MB) or Qwen3-ASR (multilingual, 850 MB), then download it. Internet is needed for the download; transcription works offline afterward.
- Self-hosted setup: select **Self-hosted (OpenAI-compatible)** in the transcription model picker, enter the server API base URL (ending in `/v1`) and model ID. The defaults are `http://127.0.0.1:8000/v1` and `Qwen/Qwen3-ASR-1.7B`. Self-hosted transcription requires Android 10 or later and a server that accepts Ogg/Opus. Audio is compressed to 32 kbps while recording and sent when you finish. No on-device transcription model download is needed. HTTP is supported for private networks; use HTTPS for other connections. For a server bound to desktop loopback, connect Android via ADB and run `adb reverse tcp:8000 tcp:8000` (the connection must remain available).
- Custom dictionary: in Settings, enter one word or phrase per line, most important first. Qwen3-ASR uses these as hints; Parakeet and self-hosted transcription correct similar English words and phrases after transcription. Blank lines and duplicates are ignored. Clear the list to disable it. Long Qwen lists may be shortened to fit the model's context. Other apps and Termux can update it directly. See [matching rules and update API](docs/dictionary.md).
- Use: focus a text field, tap the floating button to record, then tap Send to transcribe. Enable Accessibility Service from the app's main screen to insert text. Without a focused field or accessibility, choose the fallback destination in Settings. Tap X to cancel; drag the control to move it.
- Voice detection: on-device Silero VAD 6.2 removes sustained silence before transcription while retaining short pauses and about 480 ms around speech boundaries. Enable "Auto-finish after speech" to also send after 1.5 seconds of silence following speech. Auto-finish is off by default; Send and X still work manually.
- When no input field is focused: choose "Copy to clipboard" (default) or "Run Termux command" in Settings. Also applies when accessibility is unavailable. Changes take effect immediately.
- Optional Termux action: set "Termux script paths" in Settings to one absolute path or `~/` path per line, e.g. `~/bin/handle_transcription.sh`. Requires Termux, your script, and permission to run Termux commands. The script runs with Bash from the Termux home directory and receives the transcription as its first argument. No path is configured by default; an unset or incorrectly formatted path shows an error. The first script is also used for the no-input-field action. Existing single paths keep working.
- Direct Termux button: configure script paths in Settings to show one terminal button per nonblank path while recording. Buttons follow the listed order from left to right on either screen edge. Swipe the row if needed. Each button transcribes and sends to its own script. Clear all script paths to hide the buttons.

## Development

- [Build and install the app](docs/development.md)
- [Capture the demo and screenshots](docs/demo.md)
- [Create a release](docs/releases.md)
