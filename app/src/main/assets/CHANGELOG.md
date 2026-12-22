# Changelog

Shown inside the app (tap the version number) and used as the notes of each GitHub release.
Add a section for the next version before pushing: `## 1.<number of the next workflow run> (date)`.

## 1.19 (2026-12-22)
- Word and syllable timing is gone: it was not accurate enough. The whole line lights up as it is sung.
- Lyrics that had word timing are fetched again, because it could also move whole lines.
- The timing models are deleted from your phone, which frees up to 121 MB.
- The app is a much smaller download again and works on all Android 11 phones, not only 64-bit ARM.

## 1.18 (2026-12-22)
- Much better word timing: your phone now isolates the voice before listening for the words.
- Lyrics fill syllable by syllable.
- LRCLIB's word timing is no longer used, because much of it was wrong. Lines light up whole until your phone has timed the song.
- Lyrics made for a version with a longer or shorter intro are moved into place.
- If you already use AI timing, all your songs are redone in the background, starting with the one you play (26 MB extra download).

## 1.17 (2026-12-22)
- Volume slider and mute in the player.
- A button in the player shows where the music is playing and lets you switch to headphones, speakers or other devices.
- The queue only lists songs you added. The album you are playing still carries on afterwards.

## 1.16 (2026-12-22)
- Like songs with the heart in the player and mini player, in a song's menu, or for several selected songs at once.
- Liked songs appear in a Liked Songs album at the top of the library, newest first.

## 1.15 (2026-12-22)
- Library: switch between albums and a list of all songs.
- Library: search songs, artists and albums, or only one of them.
- Library: filter by year, artist, genre and lyrics, and sort by album, song, artist, year or length.
- Press and hold songs or albums to select several, then play, queue, find lyrics, get timing or remove them together.
- Switching to another app and back keeps your place.
- Fixed: removing a song could bring back a duplicate file of it.

## 1.14 (2026-12-22)
- Play queue: Play next and Add to queue on every song and album. Queued songs play before the album carries on.
- Queue screen: drag to reorder, remove songs, or tap one to jump to it. Open it from the mini player or the player.
- Lyric searches and word timing keep going in the background, with a progress notification.
- Pause and resume them, or cancel one song or everything.
- Updating no longer has to wait for anything. Waiting searches are saved and carry on after an update or restart.
- Interludes, and songs a search finds nothing for, show a music note and "Song has no lyrics".
- Changelog: tap the version number next to the Starlight title.

## 1.13 (2026-12-22)
- New Lyrics tab showing which songs have lyrics and what kind of timing.
- Find lyrics and Get timing buttons for every song and album, with a queue and a list of results.
- Tap the "Finding lyrics" bar to see how each song turned out.
- The stars move as you scroll, with a light blur when you scroll fast (Android 12 and newer).
- The glow in the background no longer has a hard edge.

## 1.12 (2026-12-22)
- Word timing can be borrowed from another release of the same recording.
- Optional AI word timing that runs on your phone, for songs nobody has timed (95 MB download, English only).
- Fixed: a song could get another artist's lyrics if the titles matched.
- The app now needs a 64-bit ARM phone and is a bigger download (17 MB).

## 1.11 (2026-12-21)
- Lyrics fill word by word at the speed they are sung, where word timing exists.
- Lines without word timing light up whole instead of at a guessed speed.
- The mini player shows how far through the song you are.

## 1.10 (2026-12-21)
- The song, queue and position are remembered when you close the app.
- The playing song shows in the notification and the island at the top of the screen, with its cover.

## 1.9 (2026-12-21)
- The mini player stays at the bottom of every menu.
- Songs show their length.
- Albums list the songs you are missing, greyed out.
- Lyrics fill in reading order instead of every row at once.

## 1.8 (2026-12-21)
- Many more lyrics found: better matching, longer waits and retries.
- Songs that are not on an album go into a Singles album.

## 1.7 (2026-12-21)
- Your music files are never moved any more.
- Share Claude's plan straight into Starlight.
- Duplicate files are hidden.
- Fixed: opening a plan could appear to do nothing.

## 1.6 (2026-12-21)
- Update Starlight from inside the app.

## 1.5 (2026-12-21)
- Share the library file straight to the Claude app.

## 1.4 (2026-12-21)
- First version signed with a permanent key, so updates install over it.

## 1.3 (2026-12-21)
- No changes in the app.

## 1.2 (2026-12-21)
- Saving the library file checks that it was really written.

## 1.1 (2026-12-21)
- First version: scan your music, let Claude sort it into albums, synced lyrics, night sky design, background playback and a blacklist.
