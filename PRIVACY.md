# Privacy

- **Private:** no ads, no analytics, no tracking.
- **No required connection:** works offline. The network is used only for the network shares you add, while the app shows something on them: a folder, a book, a cover, a favorite, or a share's free space in the Locations sheet; to download the AI models you choose and, the first time a cover needs it, the 2.4 MB cover text detector (to tell a wraparound cover's front or a book's reading direction). By default each of these downloads asks first (Settings → AI processing → AI model downloads). The search sites you keep enabled (Settings → Library → Search sites) are asked for their icons (by their address alone, never what you search for), and, with Site icons from DuckDuckGo on, DuckDuckGo for those of sites without one; not on a metered connection unless you allow it. The app sends nothing else on its own.
- **Searching a site:** what you search for goes to that site, opened over the app (Custom Tabs, run by your browser) or in your browser.
- **Feedback:** About's feedback buttons open a GitHub issue in your browser, prefilled with the app and Android versions and, for bugs, the device, screen and app language. Nothing is sent unless you submit it there.

## Permissions

- `MANAGE_EXTERNAL_STORAGE` ("All files access", Android 11+): browse and open comics in any folder, on SD cards and USB drives; rename and delete them. The app asks on first launch.
- `READ_EXTERNAL_STORAGE` (Android 8–10) and `WRITE_EXTERNAL_STORAGE` (Android 8–9): the same on older versions.
- `INTERNET` and `ACCESS_NETWORK_STATE` (network): only for network shares you add, AI models you download, the cover text detector's model (the first time a cover needs it) and search sites' icons; the app sends nothing else on its own.
- `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC` and `WAKE_LOCK`: a copy, move or delete goes on with the app in the background or the screen off, shown in a notification with its progress (and Cancel). The device is kept awake only while it makes progress, 10 minutes at most past the last.
