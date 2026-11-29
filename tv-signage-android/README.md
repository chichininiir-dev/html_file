# TV Signage Android Player

Starter project for a native Android TV signage player.

## Current prototype
- Android 10+ (API 29 minimum)
- Landscape, immersive fullscreen playback surface
- Screen kept awake during playback
- Three offline placeholder slides
- Remote navigation: Right/Enter = next, Left = previous
- Launcher and Android TV Leanback launcher entries

## Open in Android Studio
1. Install Android Studio on Windows.
2. Download or clone this repository.
3. In Android Studio, choose **Open** and select the `tv-signage-android` folder.
4. Allow Android Studio to sync Gradle and install any requested Android SDK platform (API 35).
5. If Gradle sync asks for a compatible Gradle version, use Gradle 8.9 with Android Gradle Plugin 8.7.3.
6. Build > Build Bundle(s) / APK(s) > Build APK(s).

This is an early scaffold. The first test uses colored offline placeholder slides; real image assets, timed playback, local media storage, and server sync are the next development steps.
