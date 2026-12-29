# Stingray for Android TV

Stingray for Android TV, Google TV and Fire TV: a free, open-source app for watching a Jellyfin server, the Android
TV sibling of [Stingray for Roku](https://github.com/sudoicezen/stingray). It works best with the optional
Stingray Server plugin (guide filters, Game Day, teams, local channels, recordings, Stingray Web).

**Based on [Jellyfin for Android TV](https://github.com/jellyfin/jellyfin-androidtv)** by the Jellyfin team and
contributors. Stingray is not made by or affiliated with the Jellyfin project. Like the original, it is licensed
under the GNU General Public License v2.0 (see [LICENSE](LICENSE)).

## Getting it

- From your Jellyfin server: Stingray Web's **Get the TV app** tab (`<your server>/Stingray/Get`), when your
  server has Stingray Server.
- Or download `stingray-androidtv.apk` from this repository's
  [releases](https://github.com/sudoicezen/stingray-androidtv/releases) and install it (on Google TV and Fire TV,
  with the free Downloader app).

Stingray installs beside Jellyfin's own app (its app id is `io.github.sudoicezen.stingray.tv`); it never replaces it.

## Building

Needs JDK 21 and the Android SDK. `./gradlew assembleDebug` builds a debug app in `app/build/outputs/apk/debug`.
A `v*` tag builds the signed release and attaches it to a GitHub release.

The `stingray` branch is based on Jellyfin's `release-0.20.z` branch; their fixes are merged from there.
