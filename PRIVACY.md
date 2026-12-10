# Privacy

- **Private:** no ads, no analytics, no tracking.
- **No required connection:** works offline. The network is used only for the network shares you add, while the app shows something on them: a folder, a book, a cover, a favorite, or a share's free space in the Locations sheet; to download the AI models you choose and, the first time a cover needs it, the 2.4 MB cover text detector (to tell a wraparound cover's front or a book's reading direction). By default each of these downloads asks first (Settings → AI processing → AI model downloads). When you open a list of search sites to pick one (in the search field or Search…), the enabled sites (Settings → Library → Search sites) are asked for their icons: each site's home page, its /favicon.ico and the icon files the page names (redirects included), which may be on another server the site uses; never what you search for. Outside your own network they are asked over HTTPS only; `.onion` sites are never asked. With Site icons from DuckDuckGo on, DuckDuckGo is asked for those of public sites without one. Not on a metered connection unless you allow it. The app sends nothing else on its own.
- **Searching a site:** what you search for goes to that site, opened over the app (Custom Tabs, run by your browser) or in your browser. Your browser loads it, on any connection: the metered connection setting covers only the app's own network use. The browser may tell the site the search came from this app (as the page that sent you there).
- **Feedback:** About's feedback buttons open a GitHub issue in your browser, prefilled with the app and Android versions and, for bugs, the device, screen and app language. Nothing is sent unless you submit it there.

## Permissions

- `MANAGE_EXTERNAL_STORAGE` ("All files access", Android 11+): browse and open comics in any folder, on SD cards and USB drives; rename and delete them. The app asks on first launch.
- `READ_EXTERNAL_STORAGE` (Android 8–10) and `WRITE_EXTERNAL_STORAGE` (Android 8–9): the same on older versions.
- `INTERNET` and `ACCESS_NETWORK_STATE` (network): only for network shares you add, AI models you download, the cover text detector's model (the first time a cover needs it) and search sites' icons; the app sends nothing else on its own.
- `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC` and `WAKE_LOCK`: a copy, move or delete goes on with the app in the background or the screen off, shown in a notification with its progress (and Cancel). The device is kept awake only while it makes progress, 10 minutes at most past the last.
