package cz.garon.pulselane;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.FileNotFoundException;
import java.io.IOException;

/** Non-exported test APK provider: only an actual per-URI grant permits target UID reads. */
public final class GrantAudioFixtureProvider extends ContentProvider {
    public static final String AUTHORITY = "cz.garon.pulselane.test.grantaudio";
    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) { return "audio/wav"; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }

    private static void validate(Uri uri) {
        if (!AUTHORITY.equals(uri.getAuthority()) || uri.getPathSegments().size() != 2 ||
            !uri.getPathSegments().get(0).matches("[a-f0-9]{32}") || !"83".equals(uri.getLastPathSegment()))
            throw new IllegalArgumentException("Invalid owned fixture URI");
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        validate(uri);
        String[] columns = projection == null ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE} : projection;
        MatrixCursor cursor = new MatrixCursor(columns);
        MatrixCursor.RowBuilder row = cursor.newRow();
        for (String column : columns) {
            if (OpenableColumns.DISPLAY_NAME.equals(column)) row.add("Private grant fixture 83.wav");
            else if (OpenableColumns.SIZE.equals(column)) row.add(44 + 12 * 22050 * 2);
            else row.add(null);
        }
        return cursor;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        validate(uri);
        if (!"r".equals(mode)) throw new FileNotFoundException("Read only fixture");
        final ParcelFileDescriptor[] pipe;
        try { pipe = ParcelFileDescriptor.createPipe(); }
        catch (IOException error) { throw new FileNotFoundException(error.toString()); }
        Thread writer = new Thread(() -> {
            try (ParcelFileDescriptor.AutoCloseOutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                out.write(SharedAudioFixtureProvider.wav(83));
            } catch (IOException ignored) { }
        }, "Granted WAV fixture");
        writer.setDaemon(true);
        writer.start();
        return pipe[0];
    }
}
