package com.ross.speechtotext;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Log;

import androidx.preference.PreferenceManager;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

final class DictionaryFile {
    private static final String KEY = "custom_dictionary_uri";
    private static final int READ = Intent.FLAG_GRANT_READ_URI_PERMISSION;

    private DictionaryFile() {}

    static Uri selected(Context context) {
        String uri = PreferenceManager.getDefaultSharedPreferences(context).getString(KEY, null);
        return uri == null ? null : Uri.parse(uri);
    }

    static String displayName(ContentResolver resolver, Uri uri) {
        try (Cursor cursor = resolver.query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) return null;
            int column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
            return column < 0 ? null : cursor.getString(column);
        } catch (SecurityException | IllegalArgumentException unavailable) {
            return null;
        }
    }

    static void set(Context context, Uri uri) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        String previous = prefs.getString(KEY, null);
        String selected = uri == null ? null : uri.toString();
        if (uri != null) context.getContentResolver().takePersistableUriPermission(uri, READ);
        prefs.edit().putString(KEY, selected).apply();
        if (previous != null && !previous.equals(selected)) {
            try {
                context.getContentResolver().releasePersistableUriPermission(
                        Uri.parse(previous), READ);
            } catch (SecurityException revoked) {
                Log.w("DictionaryFile", "Previous dictionary access was revoked", revoked);
            }
        }
    }

    static String load(Context context) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        String manual = prefs.getString("custom_dictionary", "");
        String linked = prefs.getString(KEY, null);
        if (linked == null) return manual;
        try {
            return DictionaryUpdateReceiver.normalize(manual + "\n" + read(context, Uri.parse(linked)));
        } catch (IOException | SecurityException error) {
            Log.w("DictionaryFile", "Could not read linked dictionary", error);
            return manual;
        }
    }

    private static String read(Context context, Uri uri) throws IOException {
        InputStream stream = context.getContentResolver().openInputStream(uri);
        if (stream == null) throw new IOException("Could not open dictionary");
        StringBuilder text = new StringBuilder();
        try (InputStreamReader reader = new InputStreamReader(stream,
                StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT))) {
            char[] buffer = new char[4096];
            int count;
            while ((count = reader.read(buffer)) != -1) {
                if (text.length() + count > DictionaryUpdateReceiver.MAX_LENGTH) {
                    throw new IOException("Dictionary file is too large");
                }
                for (int i = 0; i < count; i++) {
                    char character = buffer[i];
                    if (Character.isISOControl(character)
                            && !Character.isWhitespace(character) && character != '\u0085') {
                        throw new IOException("Dictionary file contains non-text data");
                    }
                }
                text.append(buffer, 0, count);
            }
        }
        if (text.length() > 0 && text.charAt(0) == '\uFEFF') text.deleteCharAt(0);
        return text.toString();
    }
}
