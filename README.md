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

Each word lights up as it is sung when Starlight knows the timing of every word. It tries these sources in order:

1. **LRCLIB** word timing for your version of the song.
2. **Another release.** If only a version with a different length has word timing, Starlight moves that timing onto yours. It does this only when the lines show it is the same recording.
3. **AI on your phone** (optional, 95 MB download). A speech model listens to the song and finds each known word. Your music never leaves the phone. The lyrics screen shows **AI-timed** for these songs.

When the model is not confident about a line, the whole line lights up instead. On 12 songs from [JamendoLyrics](https://github.com/f90/jamendolyrics) that were not used for tuning, it accepted 33% of lines. In those lines, 88% of words were within 0.3 seconds of the hand-made timing. Clear rap and sparse mixes do best; dense rock does worst.

The model is [wav2vec2-base-960h](https://huggingface.co/facebook/wav2vec2-base-960h) by Facebook AI (Apache-2.0), run with [ONNX Runtime](https://onnxruntime.ai) (MIT). It understands English only.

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
