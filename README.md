# Frankie's Films · 1.2.8.1

**Based on StreamVault** by [David Nashash (Davidona)](https://github.com/Davidona/StreamVault-IPTV). This independent, non-commercial Android player builds on [StreamVault 1.2.8](https://github.com/Davidona/StreamVault-IPTV/tree/v1.2.8). [Support the original developer on Ko-fi](https://ko-fi.com/davidona).

Frankie's Films started on an Android tablet. I wanted to find Dutch titles quickly, save a season on an SD card and watch offline while travelling. I'm sharing the changes so other people can use and improve them too.

**[Downloads](https://github.com/fvanbrandwijk/FrankiesFilms/releases)** · [Source code](https://github.com/fvanbrandwijk/FrankiesFilms) · [License](LICENSE)

## Nederlands

Voeg je eigen legale mediabron toe. De app bevat geen zenders, films, abonnementen of inloggegevens. De nieuwe bediening is grotendeels Nederlandstalig.

- **Nederland** toont films en series uit NL-categorieën. De indeling van je aanbieder bepaalt wat je ziet. **Alles** opent het oorspronkelijke overzicht.
- **Mijn lijst** bewaart films per aanbieder. Tik bij een film op **+ Mijn lijst** en tik nogmaals om hem te verwijderen.
- **Downloads** laat je een map op een SD-kaart kiezen als Android die toegang toestaat. Bij minder dan 10 GB vrije ruimte verschijnt een waarschuwing als het toestel de ruimte kan uitlezen.
- **Seizoen downloaden** zet ontbrekende afleveringen in de wachtrij. Bij automatisch afspelen gaat de speler door naar de volgende volledig gedownloade aflevering binnen hetzelfde seizoen.
- **Ondertiteling** werkt met ingebouwde sporen en lokale SRT-bestanden. De publieke APK bevat geen OpenSubtitles-sleutel. Voor automatisch zoeken naar Nederlandse ondertitels heb je een eigen build met een eigen sleutel nodig.

## English

Add a media source you are authorized to use. No playlists, streams, accounts or subscriptions are included. Some additional controls are in Dutch.

Browse Dutch provider categories, switch to the full home screen, or save movies to a provider-specific watchlist. Choose a writable download folder, queue a season and play consecutive completed episodes offline. Casting and playback depend on your source, device and network. This build uses a separate Android package and does not import data from other installations.

### Build your own copy

Use Android Studio with JDK 17 and Android SDK 36. From the project root run `./gradlew :app:assembleDebug` (Windows command prompt: `gradlew.bat :app:assembleDebug`). For a release build use `:app:assembleRelease` and your own Android signing key.

Optional OpenSubtitles integration uses the `OPENSUBTITLES_API_KEY` environment variable at build time. The key can be extracted from a compiled APK. **Keep any build containing a personal key private.** With this feature enabled the player queries OpenSubtitles for newly completed downloads using title or catalog identifiers, season and episode information. Results depend on matching subtitles and account limits. Embedded or local tracks work independently.

### Sharing and contributions

Use the [StreamVault Source-Available License (Non-Commercial)](LICENSE) included here. Keep the original credits and links visible, share complete corresponding source under that same license and respect the original developer's terms. This fork is maintained independently. See [third-party notices](docs/THIRD-PARTY-LICENSES.md).

When reporting a problem, include the Android version, device type and steps to reproduce it. Please remove private URLs, account details, API keys and viewing history first.
