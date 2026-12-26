package io.github.coalescentdivide.feedback;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Log;

import java.io.IOException;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;

/** Writes files the page hands over in pieces: pictures and clips to Photos, the rest to Download. */
final class FileSaver {
    private static final String TAG = "FeedbackFiles";
    private static final String ALBUM = "/Kaleidolon";

    private static final class Open {
        Uri uri;
        OutputStream out;
    }

    private final ContentResolver resolver;
    private final Map<Integer, Open> files = new HashMap<>();
    private int lastId;

    FileSaver(ContentResolver resolver) {
        this.resolver = resolver;
    }

    private static Uri collection(String type) {
        if (type.startsWith("image/")) return MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        if (type.startsWith("video/")) return MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        return MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
    }

    private static String folder(String type) {
        if (type.startsWith("image/")) return Environment.DIRECTORY_PICTURES + ALBUM;
        if (type.startsWith("video/")) return Environment.DIRECTORY_MOVIES + ALBUM;
        return Environment.DIRECTORY_DOWNLOADS;
    }

    /** The finished file the app saved under this name, or null if it isn't there or was deleted. */
    Uri find(String name, String type) {
        Uri collection = collection(type);
        try (Cursor found = resolver.query(collection, new String[] {MediaStore.MediaColumns._ID},
                MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.IS_PENDING + "=0", new String[] {name}, null)) {
            if (found == null || !found.moveToFirst()) return null;
            return ContentUris.withAppendedId(collection, found.getLong(0));
        } catch (RuntimeException e) {
            Log.e(TAG, "could not look for " + name, e);
            return null;
        }
    }

    /** Returns an id for the calls below, or 0 if the file could not be made. */
    synchronized int open(String name, String type) {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, type);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, folder(type));
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Open file = new Open();
        try {
            file.uri = resolver.insert(collection(type), values);
            if (file.uri == null) return 0;
            file.out = resolver.openOutputStream(file.uri);
            if (file.out == null) throw new IOException("no output stream");
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "could not make " + name, e);
            if (file.uri != null) resolver.delete(file.uri, null, null);
            return 0;
        }
        files.put(++lastId, file);
        return lastId;
    }

    synchronized boolean write(int id, String base64) {
        Open file = files.get(id);
        if (file == null) return false;
        try {
            file.out.write(Base64.decode(base64, Base64.DEFAULT));
            return true;
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "could not write", e);
            return false;
        }
    }

    /** Finishes the file, or removes it if keep is false or finishing fails. */
    synchronized boolean close(int id, boolean keep) {
        Open file = files.remove(id);
        if (file == null) return false;
        try {
            file.out.close();
            if (keep) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                resolver.update(file.uri, done, null, null);
                return true;
            }
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "could not finish", e);
        }
        resolver.delete(file.uri, null, null);
        return false;
    }
}
