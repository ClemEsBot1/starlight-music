# Starlight

A local music player for Android that lets Claude sort your library into albums and adds synced lyrics.

The look borrows from the [Starry Night](https://github.com/b-chen00/Starry-Night) Spicetify theme (an animated night sky with twinkling and shooting stars) and the [Beautiful Lyrics](https://github.com/surfbryce/beautiful-lyrics) Spotify extension (a blurred, slowly turning cover behind big bold lines that fill as they are sung). Starlight does not copy code from either project: it rebuilds the style natively in Jetpack Compose.

## How it works

1. **Scan.** Starlight looks through MediaStore for music files. It skips non-music audio: anything Android does not flag as music (ringtones, alarms, notifications, podcasts), clips shorter than 30 s, and folders such as `Recordings/`, `WhatsApp/` and `Call/`.
2. **Send to Claude.** Starlight saves `starlight-library.json`, which holds each file's name, folder, tags and length. The file also explains to Claude what to do. Send it to Claude.
3. **Claude replies** with `starlight-plan.json`, which gives each track its clean title, artist, album, album artist, track number and year. Claude can also mark files `notMusic` (voice memos and so on), and Starlight ignores those.
4. **Apply.** Open the plan in Starlight. Each file moves to `Music/<Album Artist>/<Album>/<NN> - <Title>.<ext>`. Starlight then downloads synced lyrics from [LRCLIB](https://lrclib.net), a free and open lyrics database, and saves them as `.lrc` files next to each song.
5. **Review.** Open an album, tap ⋮ on a song, then **Remove & blacklist**. The song leaves the app, and future scans and plans never bring it back. Starlight does not delete the file itself. To restore a song, go to **Organise → Blacklist**.

Starlight identifies each track by a fingerprint of its content (size + first 64 KB), not by its path. This means sorted metadata and blacklist entries still match after a file is moved or renamed.

### Plan format

```json
{
  "format": "starlight-plan/1",
  "tracks": [
    { "id": "3f2a…", "title": "Bohemian Rhapsody", "artist": "Queen", "album": "A Night at the Opera",
      "albumArtist": "Queen", "trackNumber": 11, "disc": 1, "year": 1975, "genre": "Rock", "notMusic": false }
  ]
}
```

Every field except `id` is optional. `lyrics` (LRC or plain text) is optional too. When it is missing, Starlight fetches lyrics from LRCLIB.

## Lyrics section

The **Lyrics** tab shows which songs have lyrics and what kind of timing they have. Every song and album has buttons to find lyrics and to get word timing. Requests go into a queue: 4 lyric searches run at a time, and the phone listens to one song at a time. **Queue & results** lists everything waiting, running and finished.

## Word timing

[LRCLIB](https://lrclib.net) supplies the words and the time each line starts. Your phone works out when every syllable is sung (optional, one 121 MB download):

1. **Isolate the voice**, so drums and instruments don't get in the way.
2. **Correct the lines** if the lyrics were timed on a release with a longer or shorter intro.
3. **Find each known word** in the voice with a speech model.

Your music never leaves the phone. Songs timed this way are marked **(AI)**. When the models are not confident about a line, the whole line lights up instead. When too few lines of a song match, none of them get word timing.

On 45-second clips of the 20 English songs in [JamendoLyrics](https://github.com/f90/jamendolyrics), the models were confident about 84% of lines. In those lines, 86% of words were within 0.2 seconds of the hand-made timing. The confidence cut-off was chosen on 8 of these songs.

LRCLIB also offers word times, but Starlight ignores them: many are machine-made and far off.

Models, run with [ONNX Runtime](https://onnxruntime.ai) (MIT):

- [Spleeter](https://github.com/deezer/spleeter) by Deezer (MIT), 2 stems, vocals network only, in the ONNX build from [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx). R. Hennequin, A. Khlif, F. Voituret and M. Moussallam, *Spleeter: a fast and efficient music source separation tool with pre-trained models*, JOSS, 2020.
- [wav2vec2-base-960h](https://huggingface.co/facebook/wav2vec2-base-960h) by Facebook AI (Apache-2.0). It understands English only.

## Install

Download the latest APK from [Releases](../../releases). You need Android 11 or newer on a 64-bit ARM phone. On first launch, grant **All files access**: Starlight needs it to move your files.

## Updates

On launch, Starlight checks this repo's latest release. When a newer one exists, a banner offers **Update**: Starlight downloads the APK and opens Android's installer. The first time, Android asks you to allow Starlight to install apps.

The [changelog](app/src/main/assets/CHANGELOG.md) lists what changed in every version. The app shows it when you tap the version number.

## Build

```sh
./gradlew testDebugUnitTest assembleRelease
```

Every push to `main` triggers `.github/workflows/release.yml`, which builds the APK and publishes it as a GitHub release.

Without signing secrets, each build is signed with a new debug key. A new build then cannot install over an older one, so you must uninstall first. For a stable key, add these repo secrets: `KEYSTORE_BASE64` (`base64 -w0 release.jks`), `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD`.

## License

MIT
