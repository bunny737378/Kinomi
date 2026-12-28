# Kinomi

Lightweight native Android streaming app built with Kotlin, Jetpack Compose, and pure **Media3 ExoPlayer** (HLS `.m3u8`/`.txt`, DASH `.mpd`, MP4, MKV) with dynamic JS providers hosted on the [`provider`](https://github.com/bunny737378/Kinomi/tree/provider) branch.

## Highlights
- **Lightweight (< 30 MB release APK):** Pure Media3 ExoPlayer with R8 minification and resource shrinking — zero custom FFmpeg/MPV/libtorrent native libraries.
- **Dynamic JS Provider Engine:** Runs lightweight JS providers via Mozilla Rhino (ES6) loading from `https://raw.githubusercontent.com/bunny737378/Kinomi/provider/pro.json`.
- **Default Provider:** Ships preconfigured with **AniDap** (Sub/Dub/Vidcloud HLS + WebVTT subtitles).
- **UI & Animations:** Full-bleed Home slider, Meta details screen, episode selector, Search, See All, Watchlist, Downloads, Settings, and smooth Compose transitions.

## Branches
- `main` — Android Gradle project (`:app`, `:provider`, `:player`) and GitHub Actions release build workflow.
- `provider` — Dynamic provider catalog (`pro.json`) and JS providers (`anidap/`).
