# Filmr cumulative draft — 2026-12-26

Base: b0b429d2399227053ae92f39b42f9916e756b571 (last verified CloudStream/artwork delivery).
This branch is intentionally not built or merged yet. Do not treat it as a tested release.

- Detail hero: RTL-aware local contrast gradient, disabled during trailers.
- CloudStream: full searches keep all compatible enabled providers, preferred continuation behavior preserved.
- Torrent: exclude torrent from unused HTTP parallel allocation reservation; forward buffering and rebuffer threshold adjusted only for default playback settings. Native engine and original storage/piece prioritization unchanged. Real performance requires measurement.
- Intro skip: more explicit localized chapter names, successful lookups bounded, missing results retried, cancellation respected. No audio fingerprint model.
- MAL: bounded alias lookup concurrency, image window prefetch, seasonal ranked rows, verified complete single-entry episode layout without changing source video coordinates. Ambiguous, incomplete, multi-entry, or unrecognized data retains the original source grouping; no false episode matching.
- MAL client ID: use MAL_CLIENT_ID environment variable during build or private local properties. No raw ID committed. Use repository Actions secret MAL_CLIENT_ID in the future build step. Existing in-app settings and explicit disable retained. A public API client ID is not a client secret; any value embedded in an APK can be extracted.
- Turkish originals: prefer Turkish audio and Arabic subtitles when user has not specified a language. No external streaming service added or verified.
- Regression tests added for MAL layout and ranking and localized chapters. Android Gradle build and runtime tests pending per owner instructions.
