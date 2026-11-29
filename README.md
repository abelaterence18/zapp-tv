# Zapp TV

A fast IPTV player for Android TV boxes (Xtream Codes and M3U), built for personal and family use.

## Install on a box
1. Install **Downloader** (by AFTVnews) on the box.
2. Enter the Downloader code **9164540** and press Go — or type this link:
   `https://github.com/abelaterence18/zapp-tv/releases/latest/download/ZappTV.apk`
3. Install, open Zapp TV and add your playlist.

The app checks this repository for new versions and offers a one-click update.

## Features
- Live TV, Movies and Series in the account's original categories and order
- Handles 100k+ channels, movies and series: streamed import, indexed database, paged lists
- Fast zapping: one shared player, keep-alive connections, TS fast-start, channel up/down, number entry
- Auto-reconnect: a dead or frozen stream keeps retrying until it is back
- TV guide: provider XMLTV + free country guides, automatic name/country matching, manual linking, guide grid
- Football tab: Premier League, Serie A, LaLiga, Bundesliga, Ligue 1, UCL, UEL, UECL and internationals, with the channel found in your own playlist
- Subtitles: embedded tracks plus automatic download from OpenSubtitles (free API key)
- Six colour themes, parental PIN for adult categories
- Scheduled playlist/guide updates (every N hours or daily at a set time), plus "update now"
- Encrypted backup: file, URL, or direct box-to-box transfer on your home network
- Logins encrypted with a hardware-backed Android Keystore key

## TV rights table
`app/src/main/assets/rights.json` lists which channels hold the rights to each competition per country.
Edit it here on GitHub when TV deals change; every box picks up the new version within a day.

## Building
Every push to `main` builds a signed APK with GitHub Actions and publishes it as a release.
The signing key is stored encrypted in `keystore/`; the build needs the repository secret `KEYSTORE_PASSWORD`.
