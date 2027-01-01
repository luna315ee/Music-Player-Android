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
