# Level meter (Android)

A tiny test app. It shows whether we can hear the sound another app is playing on the phone, which decides whether an Android version of the visualizer is worth building.

- `meter/` is the app. It reads the phone's final sound mix through Android's `Visualizer` effect. The first version used `AudioPlaybackCapture`, which music apps can and do block.
- `tone/` is a helper used only by the automated test. It plays a tone from a separate app, either normally or marked "do not record".
- `ci/check.py` drives both on a virtual phone.

GitHub builds, tests and publishes it on every push to this branch. Needs Android 10 or newer.

`meter/test.keystore` is deliberately public, so that each test build installs over the last one. Never sign a real release with it.
