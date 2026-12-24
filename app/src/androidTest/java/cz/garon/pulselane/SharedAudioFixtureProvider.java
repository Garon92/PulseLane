package cz.garon.pulselane;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Runs in the test APK's provider process; needs no classes from the target APK or Kotlin. */
public final class SharedAudioFixtureProvider extends ContentProvider {
    public static final String AUTHORITY = "cz.garon.pulselane.test.sharedaudio";
    private final ConcurrentHashMap<String, AtomicInteger> opens = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CountDownLatch> gates = new ConcurrentHashMap<>();

    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) { return "audio/wav"; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        int seed = seed(uri);
        String[] columns = projection == null ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE} : projection;
        MatrixCursor cursor = new MatrixCursor(columns);
        MatrixCursor.RowBuilder row = cursor.newRow();
        for (String column : columns) {
            if (OpenableColumns.DISPLAY_NAME.equals(column)) row.add("Shared fixture " + seed + ".wav");
            else if (OpenableColumns.SIZE.equals(column)) row.add(44 + 12 * 22050 * 2);
            else row.add(null);
        }
        return cursor;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("Read only fixture");
        final int seed = seed(uri);
        final String key = uri.toString();
        final CountDownLatch gate = gates.computeIfAbsent(key,
            ignored -> new CountDownLatch("1".equals(uri.getQueryParameter("hold")) ? 1 : 0));
        final ParcelFileDescriptor[] pipe;
        try { pipe = ParcelFileDescriptor.createPipe(); }
        catch (IOException error) { throw new FileNotFoundException(error.toString()); }
        opens.computeIfAbsent(key, ignored -> new AtomicInteger()).incrementAndGet();
        Thread writer = new Thread(() -> {
            try (ParcelFileDescriptor.AutoCloseOutputStream output = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                // Finite fallback prevents a failed instrumentation run leaving a permanent reader.
                if (gate.await(45, TimeUnit.SECONDS)) output.write(wav(seed));
            } catch (IOException | InterruptedException ignored) {
                // Cancellation closes the read end; a broken pipe is expected.
            }
        }, "Shared audio fixture");
        writer.setDaemon(true);
        writer.start();
        return pipe[0];
    }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        Bundle result = new Bundle();
        if ("opens".equals(method)) result.putInt("count", opens.getOrDefault(arg, new AtomicInteger()).get());
        else if ("release".equals(method)) {
            CountDownLatch gate = gates.get(arg);
            if (gate != null) gate.countDown();
        } else if ("releaseAll".equals(method)) gates.values().forEach(CountDownLatch::countDown);
        else throw new IllegalArgumentException("Unknown fixture command");
        return result;
    }

    private static int seed(Uri uri) {
        if (!AUTHORITY.equals(uri.getAuthority()) || uri.getPathSegments().size() != 2)
            throw new IllegalArgumentException("Invalid fixture URI");
        int value = Integer.parseInt(uri.getLastPathSegment());
        if (value < 1 || value > 100) throw new IllegalArgumentException("Invalid fixture seed");
        return value;
    }

    public static byte[] wav(int seed) {
        int rate = 22050, frames = 12 * rate;
        ByteBuffer wav = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN);
        wav.put(new byte[]{'R','I','F','F'}).putInt(36 + frames * 2)
            .put(new byte[]{'W','A','V','E','f','m','t',' '}).putInt(16).putShort((short) 1).putShort((short) 1)
            .putInt(rate).putInt(rate * 2).putShort((short) 2).putShort((short) 16)
            .put(new byte[]{'d','a','t','a'}).putInt(frames * 2);
        for (int frame = 0; frame < frames; frame++) {
            double time = frame / (double) rate;
            double phase = (time - .3) % .43;
            double value = time >= .3 && time < 11.5 && phase < .14
                ? .58 * Math.exp(-phase * 36) * Math.sin(2 * Math.PI * (173 + seed * 7) * phase) : 0;
            wav.putShort((short) Math.round(value * 32767));
        }
        return wav.array();
    }
}
