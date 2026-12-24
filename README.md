<p align="center">
  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="96" alt="DwnRace icon" />
</p>

<h1 align="center">DwnRace</h1>

<p align="center">
  A clean, fast, light-themed Android browser and media downloader with a modern cyan aesthetic.
</p>

<p align="center">
  <a href="https://github.com/RaceAnime/dwnrace/releases/latest">
    <img src="https://img.shields.io/github/v/release/RaceAnime/dwnrace?color=008B9C&label=Download" alt="Latest release" />
  </a>
  <a href="https://github.com/RaceAnime/dwnrace/actions/workflows/build.yml">
    <img src="https://img.shields.io/github/actions/workflow/status/RaceAnime/dwnrace/build.yml?branch=main&color=008B9C&label=Build" alt="Build status" />
  </a>
  <a href="LICENSE">
    <img src="https://img.shields.io/badge/License-MIT-008B9C.svg" alt="MIT License" />
  </a>
</p>

---

## Download & Install

1. Open the [**Releases**](https://github.com/RaceAnime/dwnrace/releases/latest) page.
2. Download **`DwnRace-release.apk`** (arm64-v8a, Android 8.0 / API 26+).
3. Open the APK on your device and allow installs from your browser or file manager if prompted.
4. *(Optional)* Verify the file integrity against **`SHA256SUMS`** attached to the release.

## Highlights

- **Light, Modern Design** — Ships in Light mode by default with an airy `#F6FAFC` canvas, crisp cyan accents (`#007E8F` / `#6BE4F2`), custom speed-chevron branding, and a matching dark-cyan palette if you switch themes in Settings.
- **Full Browser Engine** — Powered by GeckoView with tabs, bookmarks, history, private browsing, picture-in-picture video playback, DNS-over-HTTPS, and Firefox/Mozilla add-on support (including uBlock Origin).
- **Smart Media Downloader** — Detects streaming video and audio directly as you browse, with quality selection, background downloading, and resume support.
- **Built-in Media Tools** — Powered by FFmpeg for extracting audio, creating GIFs, saving video frames, and handling archives without leaving the app.
- **Safe Folder & Encrypted Backup** — Keep private files locked locally, or back up encrypted downloads to a folder you choose, WebDAV server, or S3-compatible bucket.
- **Direct P2P Share** — Send files directly between devices using `dwnrace://p2p` links or QR codes.
- **Independent Install** — Uses its own package ID (`com.dwnrace.app`) and stores downloads in `Download/DwnRace`.

## Privacy

- **No ads, no Firebase, no Play Services, and no built-in telemetry.**
- GeckoView's crash-reporter libraries are stripped at build time.
- Automatic background update checks and external sync/telemetry endpoints are **disabled by default** in this build. You can optionally configure your own endpoints in `app/src/main/java/com/solarized/firedown/Preferences.java`.

## Building from Source

DwnRace builds automatically via [GitHub Actions](.github/workflows/build.yml) on every push to `main` and publishes a GitHub Release whenever a `v*` tag is pushed.

```bash
git clone https://github.com/RaceAnime/dwnrace.git
cd dwnrace
```

- **Automated build:** Push to `main` and grab the APK artifact from **Actions → Build DwnRace APK**.
- **Release build:** Tag and push (e.g., `git tag v1.0.1 && git push origin v1.0.1`) to publish a new release with `DwnRace-release.apk` and `SHA256SUMS`.
- **Optional persistent signing:** Add these repository secrets under **Settings → Secrets and variables → Actions** so future builds can upgrade cleanly over previous installs:
  - `KEYSTORE_BASE64`
  - `KEYSTORE_PASSWORD`
  - `KEY_ALIAS`
  - `KEY_PASSWORD`

Without those secrets, CI signs builds with a temporary debug key so the APK is still immediately installable.

## Acknowledgments & License

DwnRace is an open-source downstream project built on [**Firedown**](https://github.com/solarizeddev/firedown) (`v1.2.16`) by **Solarized**, whose MIT-licensed codebase provides the core browser, media capture, FFmpeg, and backup architecture. Native engine prebuilts are fetched from the public [`firedown-geckoview`](https://github.com/solarizeddev/firedown-geckoview) and [`firedown-ffmpeg`](https://github.com/solarizeddev/firedown-ffmpeg) releases.

Original copyright and license notices are preserved untouched in [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE).

Licensed under the **MIT License**.
