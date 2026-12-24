# DwnRace

A light, modern cyan-accented Android browser & media downloader based on [Firedown](https://github.com/solarizeddev/firedown) `v1.2.16` (MIT license).

## What changed from Firedown
- **App name & branding:** Renamed to **DwnRace**, with a new cyan speed-chevron vector icon, adaptive launcher icons, splash screen, TV banners, and `dwnrace://p2p` deep-link scheme.
- **Package ID:** Changed `applicationId` to `com.dwnrace.app` so DwnRace installs alongside Firedown without conflicts. (`namespace` stays `com.solarized.firedown` so JNI/Room/Hilt bindings remain intact.)
- **Theme:** Defaulted to **Light** theme (`MODE_NIGHT_NO`) with a crisp light slate-white canvas (`#F6FAFC`) and high-contrast **cyan** accent palette (`#007E8F` primary, `#6BE4F2` FAB container, `#D2F3F8` secondary containers, plus a matching dark-cyan night palette if you switch themes in Settings).
- **Decoupled servers:** Disabled automatic update checks and detached `api.firedown.app` / `www.firedown.app` / `solarizeddev/firedown` status endpoints so your fork does not hit Firedown's servers. You can plug in your own URLs in `app/src/main/java/com/solarized/firedown/Preferences.java` if desired.
- **All core features kept:** GeckoView browser engine, media capture & downloader, FFmpeg tools (GIF maker, audio extract, frame save, archive tools), encrypted local Safe Folder, WebDAV/S3/folder backup, P2P direct share, DoH DNS, uBlock Origin support, and PiP playback.

## Building with GitHub Actions

This repo includes [`.github/workflows/build.yml`](.github/workflows/build.yml), which fetches the pinned public prebuilts (`firedown-ffmpeg` and `firedown-geckoview`), builds the APK, signs it, and uploads `DwnRace-release.apk` + `SHA256SUMS` as workflow artifacts (and creates a GitHub Release automatically on `v*` tag pushes).

### 1. Push to GitHub
```bash
git init
git add .
git commit -m "Initial DwnRace release"
git branch -M main
git remote add origin https://github.com/<RaceAnime>/dwnrace.git
git push -u origin main
```

Also replace `RaceAnime` placeholders in `app/src/main/res/values/strings.xml` (`settings_solarized_support`, `settings_sync_help_url`, `share_app_url`) with your GitHub username.

### 2. Download the APK
Open your repository on GitHub → **Actions** → latest **Build DwnRace APK** run → download the `DwnRace-release-apk` artifact.

To publish a release automatically:
```bash
git tag v1.0.0
git push origin v1.0.0
```

### 3. Persistent Release Signing (recommended for updates)
Without secrets, GitHub Actions signs each APK with a temporary debug keystore so it installs right away, **but** Android won't let you install a newer build over an older one unless the signing key stays the same.

To use your own persistent keystore, generate one locally (`keytool -genkeypair -v -keystore dwnrace.jks -keyalg RSA -keysize 2048 -validity 10000 -alias dwnrace`), base64-encode it, and add these 4 **Repository Secrets** (Settings → Secrets and variables → Actions):
- `KEYSTORE_BASE64`
- `KEYSTORE_PASSWORD`
- `KEY_ALIAS`
- `KEY_PASSWORD`

## Privacy and Security
- No ads, no Firebase, no Play Services, and GeckoView's crash reporter libs remain excluded.
- Automatic update checks and backend calls to `api.firedown.app` are disabled out of the box.

## License & Attribution
DwnRace is a fork of [Firedown](https://github.com/solarizeddev/firedown) `v1.2.16` by Solarized, released under the **MIT License**. Original `LICENSE` and `NOTICE` files are preserved untouched in this repository.
