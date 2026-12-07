# Rift Recorder

An offline Android screen recorder and clip editor built for recording Wild Rift on a 6 GB POCO X5 5G.

[Download the Android APK](https://github.com/allen-m-e/Rift-Recorder/releases/latest) · [Build from source](#build-from-source)

## Why it exists

The built-in recorder took too many resources away from the game. And when a match ended, making a simple highlight meant opening a second app and waiting for a project import. Rift Recorder was built to do both in one place: record gameplay with Android’s hardware video encoder, then open the saved clip directly to trim, crop, and share it. The 1600 × 720 / 60 FPS setting was tested in Wild Rift on the POCO X5 5G. Performance on other phones and at higher resolutions depends on the device and game.

## What it can do

| Capture | Edit |
| --- | --- |
| Record portrait or landscape to local MP4. Orientation is picked when recording starts. | Trim on one timeline with two draggable handles. |
| Choose the resolution and 30 or 60 FPS independently. | Step one frame at a time around either cut, with nearby previews preloaded. |
| Capture eligible game audio without recording the microphone. | Drag a custom crop or use 16:9, square, or 9:16 presets. |
| Start from the app or a small, movable floating red dot. Shake twice or tap **Stop & save** in the notification. | Save a separate MP4 without changing the original, then play or share the copy. |
| Use **Arm once** for multiple clips in one Android screen-sharing session. | Edit the latest recording or pick another local video, without importing a project. |


## Quick start

1. Download the signed APK from [Releases](https://github.com/allen-m-e/Rift-Recorder/releases/latest). Android 10 or newer is required; the APK includes ARM64 and x86-64. If you already have a compatible Rift Recorder build, install it as an update rather than uninstalling.
2. On **Capture**, choose your resolution, frame rate, and whether to capture game audio. Start recording directly, or enable the floating dot under **Floating controls**.
3. To record more than one clip, tap **Arm once** beside **Record** and accept the Android prompt. You can also add **Rift Arm once** to Android Quick Settings. The shortcut skips the Capture dashboard, not Android consent. Arming alone does not record anything.
4. Stop the clip, then choose **Edit** on **Latest clip**. Drag the trim handles, use the frame arrows to fine-tune, and select **Save edited copy**. Originals go to **Movies / WildRiftRecorder**; edits go to its **Edits** folder.

## Privacy and limits

- No account, ads, paywall, or internet permission. Capture and editing run on the phone. Sharing uses Android’s share sheet and is optional.
- Android’s screen-sharing indicator stays visible during an armed session. **Disarm** when done. The idle session also ends after 15 minutes.
- Some apps block internal audio capture. Higher resolutions and 60 FPS depend on codec support; choose 30 FPS if gameplay starts to stutter.
- Cropping re-encodes the clip. A jump to a distant cut may need a moment before its frame preview is ready.

## Build from source

The Kotlin Android app handles capture, playback and UI. `MediaProjection` provides screen capture, `MediaCodec` and `MediaMuxer` write MP4 recordings, and AndroidX Media3 handles editing exports. The Rust library supplies recording presets through JNI; it is not in the video-frame processing path.

Use JDK 17, Android SDK 36, Build Tools 36.0.0, NDK `27.1.12297006`, the included Gradle wrapper, Rust `1.85.1`, and `cargo-ndk` `4.1.2`. Set `ANDROID_HOME` to your Android SDK. No signing key is included.

```sh
cargo install cargo-ndk --version 4.1.2 --locked
cd rust
cargo test --locked
cargo ndk -t arm64-v8a -t x86_64 -p 29 -o ../app/src/main/jniLibs build --release --locked
cd ..
./gradlew :app:assembleDebug
```

On Windows, use `gradlew.bat :app:assembleDebug`. A self-built APK with a different signature will not install over the published APK. The [on-phone QA checklist](docs/1.4.2-consent-only-qa.md) covers the notification and Quick Settings shortcuts.

Rift Recorder is an independent utility and is not affiliated with Riot Games.
