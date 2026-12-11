# UHD Stream – Player enhancements

Updated `app/src/main/java/com/moviebox/app/PlayerActivity.kt`.

## Added
- Playback speed selector: 0.25×, 0.5×, 0.75×, 1.0×, 1.25×, 1.5×, 1.75× and 2.0×.
- Playback speed preference persists between sessions.
- Sleep timer: 15, 30, 45, 60 and 90 minutes.
- End-of-episode sleep option uses the player's actual `STATE_ENDED` event.
- Playback position is saved every 15 seconds and when the activity stops/destroys.
- Resume position is restored when no explicit start position is passed.
- Progress keys distinguish seasons and episodes; positions close to completion are cleared.
- Timer and progress callbacks are removed during activity teardown.

## Validation
The source archive did not include a Gradle wrapper and this environment does not have Gradle installed. An Android Gradle build and device playback test could therefore not be run here. Build and test with Android Studio/Gradle before release.
