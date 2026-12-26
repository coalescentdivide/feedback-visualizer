# Kaleidolon for Android

The website's visualizer as an app, with one thing a browser can't do: it reacts to the sound the phone itself is playing, from any app, without the microphone.

- `app/` is the app. It shows `../index.html`, copied in when the app is built, and adds a small object, `AndroidApp`, that the page uses if it is there.
  - `PhoneAudio` hears the phone's final sound mix through Android's `Visualizer` effect. (`AudioPlaybackCapture`, the usual way, gives silence for music apps that refuse to be recorded.)
  - `ClipSound` records what the phone plays, for the sound of a clip, through `AudioPlaybackCapture`. Android asks first, and an app that refuses to be recorded stays silent. `ClipSoundService` is the notice Android wants while the app has that permission; it ends when you leave the app.
  - `SoundLag` tells how far that recording runs ahead of what is heard (Bluetooth is late), so the page can line it up with the picture.
  - `SampleWindow` joins its short overlapping snapshots into one longer stretch of sound.
  - `VolumeGain` undoes the media volume, so quiet music moves the picture as much as loud music.
  - `FileSaver` puts pictures and clips in the phone's photos, and finds them again.
- `tone/` is a helper used only by the automated test. It plays a tone from a separate app, either normally or marked "do not record".
- `ci/check.py` uses the app on a virtual phone.

GitHub builds and tests it on every push to `android-app` or `android-app-next`, and publishes it from `android-app` only. Needs Android 10 or newer.

The app has no internet permission, so nothing it sees or hears can leave the phone.

`app/app.keystore` is public, because this repository is. It lets each build install over the last one, but it doesn't prove who built the app. Use a private key before putting it in a store.
