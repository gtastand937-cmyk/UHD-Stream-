# Catalogue-
A App With Player, Stream Providers And Catalogue Providers To Stream Movies For Free


## Catalogue and providers

- **TMDB / Cinemeta is the catalogue layer** (home shelves, search, details, seasons, cast, trailers).
- **Streaming providers come from our manifest:** `https://cdn.jsdelivr.net/gh/gtastand937-cmyk/vega-providers@main/manifest.json`. On first launch every working provider is downloaded once and cached in IndexedDB (progress shows in Settings > Providers). Each provider has its own on/off switch.
- **All 71 manifest providers are listed** in Settings > Providers with on/off switches (the 29 flagged broken upstream start switched off).
- **Default streaming providers** (Settings > Default streaming providers): Castle, MovieBox Web, 1Flex, HdHub4u, MX Player, in that order. They are tried first for every title; if none has it, the other enabled providers are used automatically.
- Tapping Play opens a full-screen 16:9 poster with a white shine line immediately; playback starts with the first working stream. The in-player provider list only shows providers that resolved a playable stream, and quality, audio/dub and subtitles are switched within the selected provider. Downloads use the same providers.

## Project layout

```
.github/workflows/build.yml          CI: debug/release APKs, ABI splits, release on v* tags
app/src/main/
  assets/                            WebView UI (index.html), Vega bundle, ad-block list, intro videos
  java/com/uhdstream/app/
    MainActivity.kt, PlayerActivity.kt, MpvPlayer.kt, ...   app + players
    providers/
      ProviderHub.kt                 single entry point for the JS bridge (search / streams)
      ProviderHttp.kt, AppDohDns.kt  shared HTTP + DNS-over-HTTPS
      castle/                        Castle client
      moviebox/                      MovieBox Web client
      dramachi/, bdix/               providers ported from MovieBox-Tv
      ExternalSources.kt, StremioAddons.kt, PlaylistParser.kt, LocalPlaylistServer.kt
```

## Native providers

`ProviderHub` serves these ids to the UI (they are registered in `PROVS` in `index.html`): `castle`, `movieBoxWeb`, `dramachi`, `circleftp`.
`dramachi` and `circleftp` are Kotlin ports of the matching providers in [MovieBox-Tv](https://github.com/MrGodFavourite/MovieBox-Tv). CircleFTP only works on BDIX (Bangladesh) networks.
To add one: create a provider object, add a branch to `search()` and `streams()` in `ProviderHub.kt`, and add an entry to `PROVS`.

## Build

- **CI:** push to `main`, open a PR, or run the workflow manually. Pushing a tag like `v1.2.0` builds signed release APKs and attaches them to a GitHub Release.
- **Signing (optional):** set the repository secrets `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`. Without them release APKs use the debug key.
- **Local:** `gradle assembleDebug` (JDK 17, Gradle 8.9). APKs land in `app/build/outputs/apk/`.

Then test catalogue browsing, search, details, playback, downloads and Live TV on a device.

## Streaming and downloading providers

- **Streaming providers** (Settings): only the manifest providers that work are listed; the ones the manifest marks disabled are left out completely.
- **Downloading providers** (Settings): a separate list that is empty for now. Downloads no longer use the streaming providers. To add one, push an entry to `DL_PROVS` in `index.html` (see the comment above it).
- **All working providers are bundled inside the app** (`providers_bundle.js`, built from the manifest), so they are installed and cached from the first launch with no download. When the manifest lists a newer version of a provider, that provider is downloaded and cached automatically.
- **Adding a downloading provider:** open `downloading_providers.js`, paste the provider link into one of the two empty slots and rebuild. The file explains the exact format a provider link must answer.
