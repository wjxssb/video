package com.frank.watchvideo;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Lazily builds small square thumbnails (and reads durations) on one low-priority thread,
 * only for rows that are actually shown. Results are cached in memory and on disk.
 */
final class ThumbLoader {
    interface Listener {
        void onThumbnailReady();

        void onDurationKnown(long id, long durationMs);
    }

    private static final String TAG = "ThumbLoader";

    private final Context app;
    private final int size;
    private final File dir;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Set<Long> inFlight = new HashSet<>();
    private final LruCache<Long, Bitmap> memory = new LruCache<Long, Bitmap>(3 * 1024 * 1024) {
        @Override
        protected int sizeOf(Long key, Bitmap value) {
            return value.getByteCount();
        }
    };
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(() -> {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
        r.run();
    }, "thumbs"));

    ThumbLoader(Context context, int sizePx, Listener listener) {
        this.app = context.getApplicationContext();
        this.size = sizePx;
        this.listener = listener;
        this.dir = new File(app.getCacheDir(), "thumbs");
    }

    void bind(VideoItem item, ImageView view) {
        Bitmap cached = memory.get(item.id);
        if (cached != null) {
            view.setImageBitmap(cached);
            return;
        }
        view.setImageDrawable(null);
        if (!inFlight.add(item.id)) return;
        final boolean needDuration = item.durationMs <= 0;
        worker.execute(() -> {
            long[] duration = new long[1];
            Bitmap bitmap = load(item, needDuration, duration);
            main.post(() -> {
                inFlight.remove(item.id);
                if (duration[0] > 0) listener.onDurationKnown(item.id, duration[0]);
                if (bitmap != null) {
                    memory.put(item.id, bitmap);
                    listener.onThumbnailReady();
                }
            });
        });
    }

    void shutdown() {
        worker.shutdownNow();
        memory.evictAll();
    }

    private Bitmap load(VideoItem item, boolean needDuration, long[] durationOut) {
        File file = new File(dir, item.id + ".jpg");
        if (file.isFile() && !needDuration) {
            Bitmap disk = BitmapFactory.decodeFile(file.getPath());
            if (disk != null) return disk;
        }
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(app, item.uri);
            String d = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            long dur = d != null ? Long.parseLong(d) : 0L;
            durationOut[0] = dur;
            if (file.isFile()) {
                Bitmap disk = BitmapFactory.decodeFile(file.getPath());
                if (disk != null) return disk;
            }
            long atUs = (dur > 0 ? Math.min(dur / 5, 60_000L) : 5_000L) * 1000L;
            Bitmap frame = retriever.getScaledFrameAtTime(atUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC, size * 2, size * 2);
            if (frame == null) return null;
            Bitmap square = centerSquare(frame);
            save(square, file);
            return square;
        } catch (IllegalArgumentException | IllegalStateException | SecurityException e) {
            Log.w(TAG, "thumbnail failed for " + item.id, e);
            return null;
        } finally {
            try {
                retriever.release();
            } catch (IOException e) {
                Log.w(TAG, "release failed", e);
            }
        }
    }

    private Bitmap centerSquare(Bitmap src) {
        int side = Math.min(src.getWidth(), src.getHeight());
        int x = (src.getWidth() - side) / 2;
        int y = (src.getHeight() - side) / 2;
        // createBitmap / createScaledBitmap may hand back their input unchanged: recycle only
        // intermediates that are not the bitmap being returned
        Bitmap cropped = Bitmap.createBitmap(src, x, y, side, side);
        Bitmap scaled = Bitmap.createScaledBitmap(cropped, size, size, true);
        if (cropped != scaled && cropped != src) cropped.recycle();
        if (src != scaled) src.recycle();
        return scaled;
    }

    private void save(Bitmap bitmap, File file) {
        if (!dir.isDirectory() && !dir.mkdirs()) return;
        File tmp = new File(dir, file.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out);
        } catch (IOException e) {
            Log.w(TAG, "cache write failed", e);
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(file)) tmp.delete();
    }
}
