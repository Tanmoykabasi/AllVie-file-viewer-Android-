package com.allvie.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.FileNotFoundException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Framework-only provider so its separate test-APK process needs no target-APK dependencies. */
public final class ExternalImportFixtureProvider extends ContentProvider {
    private static final class Fixture {
        final byte[] bytes;
        final Long declaredSize;
        final String mode;
        final AtomicInteger opens = new AtomicInteger();
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch finished = new CountDownLatch(1);
        volatile boolean holding;

        Fixture(byte[] bytes, Long declaredSize, String mode) {
            this.bytes = bytes.clone();
            this.declaredSize = declaredSize;
            this.mode = mode;
        }
    }

    private final ConcurrentHashMap<String, Fixture> fixtures = new ConcurrentHashMap<>();

    @Override public boolean onCreate() { return true; }

    private void checkCaller() {
        int caller = Binder.getCallingUid();
        if (caller == android.os.Process.myUid()) return;
        String[] packages = getContext().getPackageManager().getPackagesForUid(caller);
        if (packages != null) {
            for (String name : packages) if ("com.allvie.app.qa".equals(name)) return;
        }
        throw new SecurityException("Only the QA instrumentation fixture caller is allowed.");
    }

    private Fixture fixture(Uri uri) throws FileNotFoundException {
        checkCaller();
        Fixture item = fixtures.get(uri.getLastPathSegment());
        if (item == null) throw new FileNotFoundException("Unknown test fixture");
        return item;
    }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        checkCaller();
        if (arg == null) throw new IllegalArgumentException("Fixture ID required");
        if ("register".equals(method)) {
            byte[] bytes = extras == null ? null : extras.getByteArray("bytes");
            if (bytes == null || bytes.length > 1024) throw new IllegalArgumentException("Fixtures must remain small");
            Long size = extras.containsKey("size") ? extras.getLong("size") : null;
            Fixture old = fixtures.put(arg, new Fixture(bytes, size, extras.getString("mode", "normal")));
            if (old != null) old.release.countDown();
            return Bundle.EMPTY;
        }
        Fixture item = fixtures.get(arg);
        if ("status".equals(method)) {
            if (item == null) throw new IllegalArgumentException("Unknown test fixture");
            Bundle result = new Bundle();
            result.putInt("opens", item.opens.get());
            result.putBoolean("holding", item.holding);
            result.putBoolean("finished", item.finished.getCount() == 0);
            return result;
        }
        if ("release".equals(method) || "remove".equals(method)) {
            if (item != null) item.release.countDown();
            if ("remove".equals(method)) fixtures.remove(arg);
            return Bundle.EMPTY;
        }
        throw new IllegalArgumentException("Unknown fixture command");
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) {
        Fixture item;
        try { item = fixture(uri); }
        catch (FileNotFoundException e) { throw new IllegalArgumentException(e); }
        String[] columns = projection == null
                ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE} : projection;
        Object[] row = new Object[columns.length];
        for (int i = 0; i < columns.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(columns[i])) row[i] = "fixture.txt";
            else if (OpenableColumns.SIZE.equals(columns[i])) row[i] = item.declaredSize;
        }
        MatrixCursor cursor = new MatrixCursor(columns);
        cursor.addRow(row);
        return cursor;
    }

    @Override public String getType(Uri uri) {
        try { fixture(uri); }
        catch (FileNotFoundException e) { throw new IllegalArgumentException(e); }
        return "text/plain";
    }

    @Override public AssetFileDescriptor openAssetFile(Uri uri, String mode) throws FileNotFoundException {
        return openAssetFile(uri, mode, null);
    }

    @Override public AssetFileDescriptor openAssetFile(Uri uri, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("Read-only fixture");
        Fixture item = fixture(uri);
        if (signal != null) signal.throwIfCanceled();
        final ParcelFileDescriptor[] pipe;
        try { pipe = ParcelFileDescriptor.createReliablePipe(); }
        catch (java.io.IOException e) { throw new FileNotFoundException(e.getMessage()); }
        ParcelFileDescriptor writer = pipe[1];
        item.opens.incrementAndGet();
        if (signal != null) signal.setOnCancelListener(() -> {
            item.release.countDown();
            try { writer.closeWithError("Fixture cancelled"); } catch (java.io.IOException ignored) { }
        });
        Thread thread = new Thread(() -> {
            try {
                ParcelFileDescriptor.AutoCloseOutputStream output =
                        new ParcelFileDescriptor.AutoCloseOutputStream(writer);
                output.write(item.bytes);
                output.flush();
                if ("slow".equals(item.mode)) {
                    item.holding = true;
                    // openAssetFileDescriptor detaches its remote CancellationSignal after open.
                    // Tiny bounded heartbeats detect a closed reader and unblock an in-flight read;
                    // the writer never waits indefinitely, even if cancellation is broken.
                    for (int tick = 0; tick < 100 && !item.release.await(50, TimeUnit.MILLISECONDS); tick++) {
                        output.write(0);
                        output.flush();
                    }
                }
                if ("failure".equals(item.mode)) writer.closeWithError("Deliberate fixture read failure");
                else output.close();
            } catch (Exception ignored) {
                try { writer.close(); } catch (java.io.IOException ignoredClose) { }
            } finally {
                item.holding = false;
                item.finished.countDown();
            }
        }, "external-import-fixture");
        thread.setDaemon(true);
        thread.start();
        return new AssetFileDescriptor(pipe[0], 0, AssetFileDescriptor.UNKNOWN_LENGTH);
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException();
    }
}
