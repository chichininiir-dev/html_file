# TV Player - First Playback Test

This is a minimal full-screen image slideshow for Android TV browser testing.

## Add images
Upload images into `tv-player/images/` and list their relative paths in `playlist.json`.

## Playback
- Full-screen image display
- 15 seconds per image by default (editable in playlist.json)
- Loops in order
- Remote: right/down/enter = next; left/up = previous
- Click/tap advances

This stage is intentionally network-based. Offline caching, video playback, server sync and native Android APK are planned after image playback is confirmed.