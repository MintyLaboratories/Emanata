<img src="tools/icon/icon.png" alt="Emanata Comic Reader" width="96" align="right" />

# Emanata Comic Reader

An ad-free, offline comic & PDF reader for Android, focused on image quality,
features and customizability.

- **Formats:** CBZ / CBR / CB7 / CBT / PDF, folders of images; WebP, JPEG XL,
  AVIF, TIFF and more.
- **Rendering:** Lanczos3 scaling everywhere, including GPU Lanczos3 while
  zooming (Android 13+).
- **Private:** see [PRIVACY.md](PRIVACY.md).

Based on [ComicReader by infinity6901](https://github.com/infinity6901/ComicReader), which is MIT-licensed.

## Download

No APK is published yet: build the app from source (see [BUILDING.md](BUILDING.md)).

The app id is `minty.emanata` (debug: `minty.emanata.debug`), so it installs
beside ComicReader rather than over it. To bring your library across, back it up
in ComicReader (Settings → Your data) and restore the file in Emanata.

## Features

See the [reference manual](docs/README.md).

## Architecture

See [ARCHITECTURE.md](ARCHITECTURE.md).

## Building

See [BUILDING.md](BUILDING.md).

## License

Emanata is free software under the [GNU GPL, version 3 or later](LICENSE), and so are contributions ([CONTRIBUTING.md](CONTRIBUTING.md)).\
Parts come from [ComicReader](https://github.com/infinity6901/ComicReader), under the [MIT License](LICENSE-MIT-upstream).\
Other components keep their own licenses: [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).
