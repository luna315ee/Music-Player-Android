package com.lunastudio.musicplayer;

import android.app.Activity;
import android.os.Bundle;
import android.webkit.*;
import android.content.Intent;
import android.net.Uri;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.database.Cursor;
import android.provider.OpenableColumns;
import android.provider.DocumentsContract;
import android.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.util.*;
import org.jaudiotagger.audio.AudioFile;
import org.jaudiotagger.audio.AudioFileIO;
import org.jaudiotagger.tag.FieldKey;
import org.jaudiotagger.tag.Tag;
import org.jaudiotagger.tag.TagOptionSingleton;

public class MainActivity extends Activity {
    private WebView webView;
    private ValueCallback<Uri[]> fileCallback;
    private static final int FILE_PICKER = 1001;
    private static final int FOLDER_PICKER = 1002;
    private static final int LYRICS_SAVE = 1003;
    private String pendingLyricsText;
    private final Map<String, Uri> selectedFiles = new HashMap<>();

    /** JavaScript bridge used by Metadata Studio to commit tags to the real file. */
    public final class NativeTags {
        @JavascriptInterface
        public String writeTags(String originalName, String title, String artist, String album,
                                String year, String genre, String lyrics) {
            try {
                Uri uri = selectedFiles.get(originalName);
                if (uri == null) return "ERROR: Select this file again in the Android file picker to grant write access.";
                String lower = originalName == null ? "" : originalName.toLowerCase(Locale.ROOT);
                if (!(lower.endsWith(".mp3") || lower.endsWith(".m4a")))
                    return "ERROR: Writing tags is currently supported for MP3 and M4A files.";

                File temp = File.createTempFile("tag-edit-", lower.endsWith(".mp3") ? ".mp3" : ".m4a", getCacheDir());
                try {
                    try (InputStream in = getContentResolver().openInputStream(uri);
                         OutputStream out = new FileOutputStream(temp)) {
                        if (in == null) throw new IOException("Android could not open the selected file.");
                        copy(in, out);
                    }

                    // Jaudiotagger's Android compatibility mode avoids desktop-only NIO cleanup paths.
                    TagOptionSingleton.getInstance().setAndroid(true);
                    AudioFile audioFile = AudioFileIO.read(temp);
                    Tag tag = audioFile.getTagOrCreateAndSetDefault();
                    put(tag, FieldKey.TITLE, title);
                    put(tag, FieldKey.ARTIST, artist);
                    put(tag, FieldKey.ALBUM, album);
                    put(tag, FieldKey.YEAR, year);
                    put(tag, FieldKey.GENRE, genre);
                    put(tag, FieldKey.LYRICS, lyrics);
                    AudioFileIO.write(audioFile);

                    try (InputStream in = new FileInputStream(temp);
                         OutputStream out = openWriteStream(uri)) {
                        if (out == null) throw new IOException("Android denied write access to this file.");
                        copy(in, out);
                        out.flush();
                    }
                    return "OK";
                } finally {
                    //noinspection ResultOfMethodCallIgnored
                    temp.delete();
                }
            } catch (Throwable e) {
                String message = e.getMessage();
                return "ERROR:" + (message == null ? e.getClass().getSimpleName() : message);
            }
        }

        private void put(Tag tag, FieldKey key, String value) throws Exception {
            tag.setField(key, value == null ? "" : value);
        }
    }


    /** Mirrors WebView localStorage into Android app-private preferences for reliable persistence. */
    public final class NativeStorage {
        private final android.content.SharedPreferences prefs =
            getSharedPreferences("music_player_web_storage", MODE_PRIVATE);
        @JavascriptInterface public void saveItem(String key, String value) {
            if (key != null && value != null) prefs.edit().putString(key, value).commit();
        }
        @JavascriptInterface public String getItem(String key) {
            return key == null ? null : prefs.getString(key, null);
        }
        @JavascriptInterface public void removeItem(String key) {
            if (key != null) prefs.edit().remove(key).commit();
        }
        @JavascriptInterface public void clearAll() { prefs.edit().clear().commit(); }
    }

    /** Keeps the WebView audio engine alive with a foreground media-playback service. */
    public final class NativePlayback {
        @JavascriptInterface public void setActive(boolean active, String title, String artist) {
            runOnUiThread(() -> {
                if (active) {
                    Intent intent = new Intent(MainActivity.this, PlaybackKeepAliveService.class);
                    intent.putExtra("title", title == null ? "Music Player" : title);
                    intent.putExtra("artist", artist == null ? "" : artist);
                    if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(intent);
                    else startService(intent);
                } else {
                    stopService(new Intent(MainActivity.this, PlaybackKeepAliveService.class));
                }
            });
        }
    }

    /** Native Android document picker for exporting embedded song lyrics. */
    public final class NativeLyrics {
        @JavascriptInterface
        public void saveLyrics(String filename, String lyrics) {
            runOnUiThread(() -> {
                try {
                    pendingLyricsText = lyrics == null ? "" : lyrics;
                    Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("text/plain");
                    intent.putExtra(Intent.EXTRA_TITLE, filename == null ? "lyrics.txt" : filename);
                    intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    startActivityForResult(intent, LYRICS_SAVE);
                } catch (Exception e) {
                    notifyLyricsExport(false, "Android could not open the save dialog.");
                }
            });
        }
    }

    private void notifyLyricsExport(boolean success, String message) {
        if (webView == null) return;
        webView.post(() -> webView.evaluateJavascript(
            "window.onAndroidLyricsSaved && window.onAndroidLyricsSaved(" + success + "," + JSONObject.quote(message) + ")", null));
    }

    /** Native SAF folder access for Android WebView. */
    public final class NativeFolder {
        /** Returns a fresh file listing for the previously granted Android folder, if any. */
        @JavascriptInterface
        public String getSavedFolderData() {
            try {
                android.content.SharedPreferences prefs = getSharedPreferences("music_player_web_storage", MODE_PRIVATE);
                String saved = prefs.getString("androidSavedFolderUri", null);
                if (saved == null || saved.isEmpty()) return "";
                Uri treeUri = Uri.parse(saved);
                JSONArray files = new JSONArray();
                int[] count = new int[]{0};
                collectAudioFiles(treeUri, DocumentsContract.getTreeDocumentId(treeUri), files, count);
                JSONObject result = new JSONObject();
                result.put("folderName", displayName(treeUri));
                result.put("files", files);
                return result.toString();
            } catch (Exception e) { return ""; }
        }

        @JavascriptInterface
        public void chooseFolder() {
            runOnUiThread(() -> {
                try {
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                    startActivityForResult(intent, FOLDER_PICKER);
                } catch (Exception e) {
                    notifyFolderError("Android could not open the folder picker.");
                }
            });
        }

        @JavascriptInterface
        public String readFileBase64(String uriText) {
            try (InputStream in = getContentResolver().openInputStream(Uri.parse(uriText));
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                if (in == null) return "";
                byte[] buffer = new byte[64 * 1024];
                int n;
                long total = 0;
                while ((n = in.read(buffer)) != -1) {
                    total += n;
                    if (total > 128L * 1024L * 1024L) return "";
                    out.write(buffer, 0, n);
                }
                return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
            } catch (Exception e) {
                return "";
            }
        }
    }

    private void notifyFolderError(String message) {
        if (webView == null) return;
        webView.post(() -> webView.evaluateJavascript(
            "window.onAndroidFolderError && window.onAndroidFolderError(" + JSONObject.quote(message) + ")", null));
    }

    private void collectAudioFiles(Uri treeUri, String parentId, JSONArray output, int[] count) {
        if (count[0] >= 1000) return;
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId);
        String[] columns = {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        };
        try (Cursor cursor = getContentResolver().query(childrenUri, columns, null, null, null)) {
            if (cursor == null) return;
            int idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID);
            int nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
            int mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE);
            while (cursor.moveToNext() && count[0] < 1000) {
                String id = cursor.getString(idCol);
                String name = cursor.getString(nameCol);
                String mime = cursor.getString(mimeCol);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    collectAudioFiles(treeUri, id, output, count);
                } else if (name != null && name.toLowerCase(Locale.ROOT).matches(
                        ".*\\.(mp3|m4a|wav|flac|aac|ogg|opus|mp4)$")) {
                    Uri fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id);
                    JSONObject item = new JSONObject();
                    item.put("name", name);
                    item.put("uri", fileUri.toString());
                    item.put("mime", mime == null ? "application/octet-stream" : mime);
                    output.put(item);
                    count[0]++;
                }
            }
        } catch (Exception ignored) {}
    }

    private OutputStream openWriteStream(Uri uri) throws IOException {
        try {
            OutputStream stream = getContentResolver().openOutputStream(uri, "wt");
            if (stream != null) return stream;
        } catch (Exception ignored) {}
        OutputStream stream = getContentResolver().openOutputStream(uri, "w");
        if (stream == null) throw new IOException("Android denied write access to this file.");
        return stream;
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        int count;
        while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
    }

    private String displayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) return cursor.getString(index);
            }
        } catch (Exception ignored) {}
        return uri.getLastPathSegment();
    }

    private void rememberUri(Uri uri) {
        if (uri == null) return;
        selectedFiles.put(displayName(uri), uri);
        try {
            getContentResolver().takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (Exception ignored) {}
    }

    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(android.graphics.Color.rgb(7,4,5));
        getWindow().setNavigationBarColor(android.graphics.Color.rgb(7,4,5));
        webView = new WebView(this);
        webView.setBackgroundColor(android.graphics.Color.rgb(7,4,5));
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        webView.addJavascriptInterface(new NativeTags(), "AndroidTags");
        webView.addJavascriptInterface(new NativeFolder(), "AndroidFolder");
        webView.addJavascriptInterface(new NativeLyrics(), "AndroidLyrics");
        webView.addJavascriptInterface(new NativeStorage(), "AndroidStorage");
        webView.addJavascriptInterface(new NativePlayback(), "AndroidPlayback");
        settings.setSupportMultipleWindows(false);
        webView.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"audio/*", "video/mp4", "application/octet-stream"});
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                try { startActivityForResult(intent, FILE_PICKER); return true; }
                catch (Exception e) { fileCallback = null; return false; }
            }
        });
        webView.setWebViewClient(new WebViewClient());
        setContentView(webView);
        webView.loadUrl("file:///android_asset/index.html");
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == LYRICS_SAVE) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                try (OutputStream out = getContentResolver().openOutputStream(data.getData(), "w")) {
                    if (out == null) throw new IOException("Android couldn't write the lyrics file.");
                    out.write((pendingLyricsText == null ? "" : pendingLyricsText).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    out.flush();
                    notifyLyricsExport(true, "Lyrics saved.");
                } catch (Exception e) {
                    notifyLyricsExport(false, "Couldn't save lyrics: " + e.getMessage());
                }
            }
            pendingLyricsText = null;
            return;
        }
        if (requestCode == FOLDER_PICKER) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                Uri treeUri = data.getData();
                try {
                    getContentResolver().takePersistableUriPermission(treeUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    getSharedPreferences("music_player_web_storage", MODE_PRIVATE).edit()
                        .putString("androidSavedFolderUri", treeUri.toString()).commit();
                    String treeId = DocumentsContract.getTreeDocumentId(treeUri);
                    JSONArray files = new JSONArray();
                    int[] count = new int[]{0};
                    collectAudioFiles(treeUri, treeId, files, count);
                    String folderName = displayName(treeUri);
                    if (folderName == null || folderName.trim().isEmpty()) folderName = "Selected folder";
                    JSONObject result = new JSONObject();
                    result.put("folderName", folderName);
                    result.put("files", files);
                    String payload = result.toString();
                    webView.post(() -> webView.evaluateJavascript(
                        "window.onAndroidFolderPicked && window.onAndroidFolderPicked(" + payload + ")", null));
                } catch (Exception e) {
                    notifyFolderError("Couldn't read that folder. Please choose it again.");
                }
            }
            return;
        }
        if (requestCode == FILE_PICKER && fileCallback != null) {
            Uri[] results = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int n = data.getClipData().getItemCount();
                    results = new Uri[n];
                    for (int i=0; i<n; i++) {
                        Uri uri = data.getClipData().getItemAt(i).getUri();
                        results[i] = uri;
                        rememberUri(uri);
                    }
                } else if (data.getData() != null) {
                    Uri uri = data.getData();
                    results = new Uri[]{uri};
                    rememberUri(uri);
                }
            }
            fileCallback.onReceiveValue(results);
            fileCallback = null;
        }
    }

    @Override public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }
}
