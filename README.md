# UHD Stream Android project

This repository is structured as an Android Studio/Gradle project at the repository root.

## Build APK on GitHub
1. Upload the **contents** of this ZIP to the root of a new GitHub repository (keep folders such as `app/` and `.github/` intact).
2. Open the repository's **Actions** tab.
3. Run **Build UHD Stream APK** using **Run workflow**, or push a commit to `main`.
4. Open the completed workflow run and download the `UHD-Stream-debug-apk` artifact.

The workflow builds a debug APK and stores it as a downloadable Actions artifact.

## Provider reference
`provider-reference/anyfilm-provider-reference.zip` is the separate AnyFilm source archive. It is intentionally kept outside the Android Gradle source tree so its unrelated app classes/resources are not compiled into UHD Stream by accident.

## Important
- This package organizes the supplied UHD Stream project; it does not claim that provider integration changes have been implemented.
- Keep the original backup unchanged.
- If GitHub's mobile upload screen cannot preserve folder paths, use GitHub's web upload flow in a browser with **Desktop site** enabled, or upload through a Git client that supports folders.
