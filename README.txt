Music Player Android wrapper project

This project wraps the supplied Music(2).html in an Android WebView and adds Android's document picker for audio-file selection.

Build:
1. Open this folder in Android Studio.
2. Let Android Studio install the required Android SDK / build components.
3. Choose Build > Build Bundle(s) / APK(s) > Build APK(s).
4. The debug APK will be at app/build/outputs/apk/debug/app-debug.apk.

Notes:
- This is a wrapper project, not a precompiled APK.
- The HTML file is bundled unchanged as app/src/main/assets/index.html.
- Android document picker access is used for choosing files; browser-only folder APIs may not be supported by Android WebView.


DIRECT AUDIO TAG EDITING
- Metadata Studio can write title, artist, album, year, genre, and lyrics into MP3 (ID3) and M4A (MP4/iTunes) tags.
- Select the audio files through the Android file picker and allow read/write access when Android asks.
- The app edits a temporary copy first, then writes the completed tagged file back to the selected original document.
- The project uses jaudiotagger 3.0.1 for MP3 and M4A metadata writing.
- Minimum Android version is API 26 (Android 8.0) for the library's NIO-based file writer.
- If a cloud/document provider grants read-only access, the app reports the write failure instead of claiming the tags were saved.

AUTOMATED APK BUILDS
- GitHub Actions builds a debug APK when changes are pushed to main or the CI branch, when a pull request targets main, or when the workflow is run manually.
- Open the repository's Actions tab, select "Android APK", open a successful run, and download the "music-player-debug-apk" artifact.
- The artifact contains app-debug.apk. It is a debug build and is not a Play Store-signed release.
