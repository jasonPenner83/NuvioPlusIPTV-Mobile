# Nuvio Auto: Android Auto for Nuvio + IPTV Mobile (sideload only)

The `full` Android build includes an Android Auto car app. It lets you browse your addon
catalogs, search, pick an episode and a stream, and play it on the car screen.

**This build is sideload-only.** Google Play doesn't allow video in Android Auto. Video only shows
while the car is stopped (see "Video while driving").

## How it works

- `NuvioCarAppService` declares the **navigation** category. Android Auto gives navigation apps
  a full-screen drawing surface (meant for maps). `CarVideoSurface` hands that surface to
  ExoPlayer (`CarPlayer`).
- Browse and search use car list and search templates built on the app's own addon code
  (`fetchCatalogPage`, `MetaDetailsRepository`, `StreamsRepository`,
  `DirectDebridPlaybackResolver`). The car shows the same addons as your active profile on the
  phone.
- Controls: play/pause, back 15 s and forward 30 s are in the map action strip (right side).
  Stop is in the top action strip. Tapping the video also toggles play/pause on screens that
  report taps.
- Video is letterboxed to the car screen with a Media3 `Presentation` effect. If the phone can't
  run the effect, the player retries without it and the video is stretched.

## Car screens

Nuvio Auto opens on a landing page. On cars that report Car API level 8 or newer it is a poster
grid (SectionedItemTemplate, car-app 1.8): Continue watching first (the last Live TV channel, then
the same list as the phone's home, resumed at the saved spot), then a row of shortcuts (Live TV,
Library, Collections, Browse, Search, Settings), then the phone home's catalog rows (up to 8,
each as wide as the host's grid limit). Older cars, or with *Poster grid home* switched off (phone
Settings > Android Auto, or car Settings > Picture and quality > Home layout), get the list
version. Back goes to the video screen, whose *Home* button opens the landing page again.

Library shows the phone's Library sections (saved titles, or Trakt/Simkl/MDBList lists).

Video → Browse → catalog → episodes (series only) → streams. Search replaces the Browse and
catalog steps. Collections (from the landing page or the top of Browse) lists each collection's
folders, and a folder shows all its sources merged. Keep paths to five screens or fewer, which is
the host's limit.

Videos played on the car save their position to the app's watch progress, so they show up in
Continue watching on the car and on the phone. Live TV doesn't.

## Install

1. Download `Nuvio-Auto.apk` from this fork's **nuvio-auto-latest** release (built by the
   "Nuvio Auto Build" workflow), or build `:androidApp:assembleFullDebug`. It installs as
   *Nuvio Debug* (`com.nuvio.livetv.mobile.debug`), next to the regular app.
2. Install it with **KingInstaller + Shizuku**. Since Android Auto 17.7, Car App Library apps are
   only listed when the installer is the Play Store, so "Unknown sources" alone isn't enough.
   Install every update the same way.
3. On the phone, open Android Auto settings. Tap the version number 10 times to unlock developer
   settings, then turn on **Unknown sources** in Developer settings.
4. Open the app once so your addons, profile and Live TV playlists are loaded.
5. Connect to the car. **Nuvio Auto** appears in the Android Auto launcher.

Account login needs the developer's backend keys, which fork builds don't have: use "Continue
without account" and add addons and playlists by hand.

On a head unit that blocks video while driving or blocks taps, use a proxy such as aa-proxy-rs
with its MITM options (for example `video_in_motion` and `remove_tap_restriction`). Ford Sync 3
also needs `legacy = true`.

## Nuvio Full Screen (the whole phone app, parked)

Android Auto now runs regular phone apps on the car screen while parked ("parked apps"). That's
how YouTube shows on the car. The `full` build lists Nuvio this way too, next to **Nuvio Auto**.

- It's the normal phone app (home, player, Live TV, settings) with touch, at the car screen's
  size. No Shizuku or mirroring app.
- Manifest only (`androidApp/src/full`): `android:appCategory="video"` on the application, and
  a `MAIN` + `android.intent.category.CAR_LAUNCHER` filter on the app-icon activities
  (`AppIconDefault` etc., the ones with the phone `LAUNCHER` filter). Putting it on
  `MainActivity`, which has no `LAUNCHER` filter, wasn't listed. `density` is in
  `configChanges` so moving between the phone and car screens doesn't restart playback.
- Needs Android 15+ and Android Auto with parked apps. Install with KingInstaller + Shizuku.
- When the car moves, Android Auto covers the app itself; Nuvio Auto's driving cover and
  aa-proxy-rs `video_in_motion` don't apply to this mode.
- `parked-hello/` is a minimal test app (video / game / no-category flavors, "Parked Hello
  Build" workflow, `parked-hello-latest` release). The video flavor was listed by Android Auto
  when sideloaded.

### Nuvio Full Screen as its own install

Nuvio Debug (which also declares the Nuvio Auto car app) didn't get a full-screen entry, while
apps with no car-app declaration (Parked Hello, Aircraft Radar) did. So the workflow also builds
**Nuvio Full Screen** (`-Pnuvio.parked=true`, app id `com.nuvio.livetv.mobile.fullscreen`,
`Nuvio-Full-Screen.apk` in the nuvio-auto-latest release). It is the same app with
`androidApp/src/parked/AndroidManifest.xml` removing the car-app meta-data, the CarAppService and
the media browser service. It has its own data (sign in and add playlists again).

On the car screen (`CarScreenMode`, androidFull) it hides the system bars and covers the app when
aa-proxy-rs reports the truck above 15 km/h three times in a row (GET 10.0.0.1/speed over the Pi's
Wi-Fi, `collect_speed = true`); no reading counts as parked, the same rule as Aircraft Radar.
Sound keeps playing under the cover.

## Sending videos from a phone

A real Google Cast target isn't possible: only Google-certified Chromecast and Android TV
devices can receive Cast. These two options cover the same idea:

- **Share sheet ("Play on car")**, on the phone running Android Auto. In YouTube, a browser, or
  any app that shares a link, tap Share → *Play on car*. YouTube links are resolved on the phone
  (separate video and audio tracks merged). Direct video links (mp4, m3u8, mkv, webm…) play
  as they are. If Nuvio isn't open on the car yet, the video plays when it opens.
- **Passenger page**, for any phone on the same Wi-Fi as the Android Auto phone (for example the
  aa-proxy-rs Pi's network or the phone's hotspot). While Nuvio is open on the car, the idle
  screen shows an address like `http://192.168.4.23:8765`. Open it in any browser, paste a
  link, and tap *Play on car*. The page also has play/pause, seek and stop buttons. There's no
  login: anyone on that Wi-Fi can use it.
- **DLNA receiver ("Nuvio Auto")**, for passenger phones on the same Wi-Fi. While Nuvio is open
  on the car, it shows up as a cast target called *Nuvio Auto* in DLNA apps such as Web Video
  Caster, BubbleUPnP or LocalCast. Those apps find videos on most websites and send the direct
  stream, and their play, pause, seek and stop buttons work. Volume is the truck's own. Some
  networks (or a VPN on the passenger's phone) block discovery; if *Nuvio Auto* doesn't appear,
  use the passenger page instead.

Letterboxing: videos keep their shape on the car screen, with black bars as needed. If a phone's
decoder can't apply that effect, the app falls back to plain stretched playback automatically.

Web pages that aren't YouTube or a direct video file (Netflix, Twitch pages…) are rejected.

## Settings on the phone

**Settings > Android Auto** (under System) sets Nuvio Auto up from the phone: picture size,
highest stream quality, sound sync, the passenger web page and cast receiver switches, and a
setup check that says whether the app was installed in a way Android Auto will list (installer
record = Play Store, via KingInstaller), with a shortcut to Android Auto's app settings.

## Picture size and sound sync

While a video plays, the sliders button (bottom right, next to forward) opens *Picture and
sound*:

- **Picture size** switches between *Fit* (whole picture, black bars), *Fill* (fills the screen,
  trims the edges) and *Stretch* (fills the screen, slightly stretched). The video reopens at the
  same spot when it changes.
- **Highest stream quality** (720p, 1080p or Any; 1080p by default) hides streams sharper than
  that in the car stream list, judged from the stream's name. Streams with no resolution in the
  name stay. If every stream would be hidden, all of them are shown. Adaptive streams (HLS, DASH,
  YouTube) also stop fetching renditions sharper than the car screen.
- **Sound sync** opens a menu: *Sound comes after the picture* (lips move first; offsets 100 to
  800 ms) or *Sound comes before the picture* (50 to 500 ms), each with ready-made offsets, plus
  50 ms nudges and *In sync*. It applies straight away and is remembered. The phone's
  Settings > Android Auto page has the same offsets.

## Live TV

The car's TV button opens the same Live TV as the phone app: your playlists (M3U, Xtream,
Stalker portals), groups, favorites, recently watched and the guide's "on now". There is nothing
separate to set up for the car. Hidden channels, groups and playlists stay hidden. Long lists
page with Previous/Next rows. While a channel plays, the left and right buttons change channel.
DRM-protected channels don't play on the car yet.

## Video while driving

Video is for when the car is stopped. Nuvio Auto reads the car's speed: above about 5 km/h (or if
the car won't report its speed), a full-screen "Video pauses while driving" screen covers the
video. The sound keeps playing, with Pause/Play and Stop buttons, and the picture comes back when
the car stops.

Reading the speed needs the car speed permission. Nuvio Auto asks for it the first time it opens
on the car (the prompt shows on the phone), and Settings > Android Auto > Video while driving has
a button for it too. The driving screen says why it's showing (the speed, a missing permission,
or no speed from the car). For setups that hide the speed from apps, that page also has "Show
video when the car doesn't report its speed" (off by default).

## Play next episode

With *Play next episode* on (the default; car Settings or the phone's Settings > Android Auto),
when an episode plays to the end Nuvio Auto finds the next one (specials skipped), picks a stream
from the same binge group (same release and quality) when an addon offers one, else the same
addon, else the first usable stream, and starts it. A car message says what's up next.

## What's playing (Android Auto taskbar)

Nuvio Auto also registers as a media app, so Android Auto knows what's playing: the taskbar's
now-playing card (when another app, like maps, is open) shows the show or channel with its
artwork, and play/pause and next/previous work (next/previous change channel on Live TV and skip
on videos), including steering-wheel buttons. It also adds a "Nuvio Auto Audio" entry to Android
Auto's media apps listing favorite and recent Live TV channels for audio-only listening. Hide it
in Android Auto's Customize launcher if you don't want it.

## Updating

Settings > Android Auto > Updates > *Check for update* compares the nuvio-auto-latest build with
this copy. *Update now* downloads it and installs it over this copy through Shizuku, with the Play
Store installer record (like KingInstaller). Don't uninstall first: installing over keeps logins,
playlists and settings. Shizuku has to be running, and Nuvio asks for Shizuku permission once.

## Car settings and profiles

The landing page's gear button opens car Settings: Profile (switch profiles; PIN-protected ones
are switched on the phone), Picture and quality, Sound sync, and Video while driving (what the
speed check sees, with a button to ask for the speed permission again).

## Not in this milestone

- Live TV's On Demand (provider movies/series), catch-up and a full guide grid on the car.

- Torrent/P2P, YouTube and external-only streams. They're hidden in the car stream list.
- Resume points and watch progress sync. Subtitles and audio track picking.
- Continue Watching and Library rows on the car home screen.
