package com.frank.watchvideo;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.database.Cursor;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Log;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.AbsListView;
import android.widget.FrameLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * One activity, one MediaPlayer. Opening the app resumes the last video where it stopped;
 * leaving it pauses, saves the position and releases the decoder (nothing runs in background).
 */
public final class MainActivity extends Activity implements SurfaceHolder.Callback,
        PlayerOverlay.Listener, ThumbLoader.Listener {

    private static final String TAG = "WatchVideo";
    private static final int REQ_MEDIA = 1;
    private static final int ROTARY_STEP_MS = 5_000;
    private static final long SEEK_HOLD_MS = 1200;

    private final Handler ui = new Handler(Looper.getMainLooper());
    /** One thread for blocking player work (open file, release decoder), kept in order. */
    private final ExecutorService media = Executors.newSingleThreadExecutor(r -> new Thread(r, "media"));
    private int openGen;
    private final List<VideoItem> videos = new ArrayList<>();

    private Store store;
    private ThumbLoader thumbs;
    private VideoAdapter adapter;
    private AudioManager audio;
    private AudioFocusRequest focusRequest;

    private FrameLayout root;
    /** The player itself (picture, controls, status page): what a back swipe slides. The root under it stays put,
     *  so the edge where a swipe starts is always the screen's edge. */
    private FrameLayout content;
    private SurfaceView surface;
    private PlayerOverlay overlay;
    private FrameLayout drawer;
    private ListView list;
    private TextView header;
    private StatusView status;
    private ContentObserver mediaObserver;

    private MediaPlayer player;
    private boolean surfaceReady;
    private boolean prepared;
    /** setDataSource of the current player is running on the media thread. */
    private boolean opening;
    private boolean started;
    private boolean wantPlay = true;
    private boolean drawerOpen;
    private boolean askedPermission;
    private boolean noisyRegistered;
    private boolean backCallbackRegistered;
    private final OnBackInvokedCallback closeDrawerOnBack = this::closeDrawer;
    private int current = -1;
    private long pendingSeekMs;
    private long seekTarget = -1;
    private long seekTargetAt;
    private boolean scrubActive;
    private boolean resumeAfterScrub;
    private long scrubPreviewTarget;
    private float rotaryAccum;
    private int videoW, videoH;
    private final float[] dp = new float[1];

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (player != null && prepared && overlay.controlsShown()) {
                overlay.setProgress(currentPosition(), player.getDuration());
                ui.postDelayed(this, 500);
            }
        }
    };

    /** End-of-video list; cancelled whenever playback restarts or another video is opened. */
    private final Runnable drawerAfterEnd = () -> {
        if (!isPlaying()) openDrawer();
    };

    private final Runnable refreshList = () -> {
        if (adapter != null) adapter.notifyDataSetChanged();
    };

    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            pause();
        }
    };

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            pause();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        dp[0] = getResources().getDisplayMetrics().density;
        store = new Store(this);
        audio = getSystemService(AudioManager.class);
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(movieAttributes())
                .setOnAudioFocusChangeListener(focusListener, ui)
                .build();
        thumbs = new ThumbLoader(this, Math.round(46 * dp[0]), this);
        adapter = new VideoAdapter(this, videos, store, thumbs);
        buildUi();
    }

    private AudioAttributes movieAttributes() {
        return new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build();
    }

    // ---------------------------------------------------------------- UI

    private void buildUi() {
        // A swipe from the left edge goes back, as everywhere on the watch (see EdgeSwipeLayout).
        root = new EdgeSwipeLayout(this, new EdgeSwipeLayout.Host() {
            @Override
            public boolean backBlocked() {
                return overlay.isLocked();
            }

            @Override
            public void showBackBlocked() {
                overlay.showLockHint();
            }

            @Override
            public View swipeTarget() {
                return drawerOpen ? drawer : content;
            }

            @Override
            public void swipedBack(View target) {
                // Checked again at the moment it happens: the player may have been locked meanwhile.
                if (overlay.isLocked()) {
                    target.animate().translationX(0f).setDuration(180).start();
                    overlay.showLockHint();
                    return;
                }
                if (target == drawer) {
                    closeDrawer(); // the list was the last thing opened: it closes, the video stays
                } else {
                    // Same as the side button with nothing open: the player is left (paused, position saved).
                    moveTaskToBack(true); // onStart puts the player back in place when it returns
                }
            }
        });
        root.setBackgroundColor(0xFF000000);

        surface = new SurfaceView(this);
        surface.getHolder().addCallback(this);
        // The magnified view is kept in bounds against the surface's laid-out size, whenever that size changes
        // (another resolution, fit/fill), not against the size it had before the layout.
        surface.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol || b - t != ob - ot) applyMagnify();
        });
        content = new FrameLayout(this);
        content.setBackgroundColor(0xFF000000);
        root.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        content.addView(surface, new FrameLayout.LayoutParams(1, 1, Gravity.CENTER));

        overlay = new PlayerOverlay(this, this);
        content.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        status = new StatusView(this);
        status.setVisibility(View.GONE);
        content.addView(status, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        buildDrawer();
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol || b - t != ob - ot) {
                layoutSurface();
                int pad = (b - t) / 2 - Math.round(34 * dp[0]);
                list.setPadding(list.getPaddingLeft(), pad, list.getPaddingRight(), pad);
                if (!drawerOpen) drawer.setTranslationX(r - l);
            }
        });
        setContentView(root);
    }

    private void buildDrawer() {
        drawer = new FrameLayout(this);
        GradientDrawable shade = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0x99000000, 0xD9100C18, 0xF0100C18});
        drawer.setBackground(shade);
        drawer.setVisibility(View.INVISIBLE);
        drawer.setClickable(true);

        list = new ListView(this);
        list.setDivider(null);
        list.setDividerHeight(0);
        list.setSelector(new GradientDrawable());
        list.setVerticalScrollBarEnabled(false);
        list.setClipToPadding(false);
        int side = Math.round(20 * dp[0]);
        list.setPadding(side, 0, side, 0);

        header = new TextView(this);
        header.setTextColor(PlayerOverlay.ACCENT);
        header.setTextSize(14f);
        header.setGravity(Gravity.CENTER);
        header.setPadding(0, 0, 0, Math.round(8 * dp[0]));
        list.addHeaderView(header, null, false);
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            int index = position - list.getHeaderViewsCount();
            if (index < 0 || index >= videos.size()) return;
            view.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
            if (index != current) {
                saveCurrentPosition();
                openVideo(index, true);
            } else if (!isPlaying()) {
                play();
            }
            closeDrawer();
        });
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(AbsListView view, int scrollState) {
            }

            @Override
            public void onScroll(AbsListView view, int first, int visible, int total) {
                applyCurve();
            }
        });
        // Two fingers are never "back": a touch that had a second finger at any point cannot fling the list shut.
        final boolean[] multiTouch = {false};
        final GestureDetector closer = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                if (multiTouch[0]) return false;
                if (e1 != null && vx > 500 && Math.abs(vx) > Math.abs(vy) * 1.5f
                        && e2.getX() - e1.getX() > 36 * dp[0]) {
                    closeDrawer();
                    return true;
                }
                return false;
            }
        });
        list.setOnTouchListener((v, e) -> {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) multiTouch[0] = false;
            if (e.getPointerCount() > 1) multiTouch[0] = true;
            closer.onTouchEvent(e);
            return false;
        });
        drawer.addView(list, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(drawer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    /** One UI style curved list: rows shrink and fade towards the round edge. */
    private void applyCurve() {
        float mid = list.getHeight() / 2f;
        if (mid <= 0) return;
        for (int i = 0; i < list.getChildCount(); i++) {
            View child = list.getChildAt(i);
            float c = (child.getTop() + child.getBottom()) / 2f;
            float t = Math.min(1f, Math.abs(c - mid) / mid);
            float s = 1f - 0.2f * t * t;
            child.setScaleX(s);
            child.setScaleY(s);
            child.setAlpha(1f - 0.6f * t * t);
        }
    }

    private void openDrawer() {
        // checked when it runs, not only when scheduled: the lock may be set in between
        if (drawerOpen || videos.isEmpty() || !started || overlay.isLocked()) return;
        // A back swipe under way was about the player: it no longer applies once the list is up.
        ((EdgeSwipeLayout) root).cancelSwipe(true);
        drawerOpen = true;
        setBackClosesDrawer(true);
        overlay.setControlsShown(false);
        header.setText("视频 · " + videos.size());
        adapter.setCurrent(current);
        int rowCenterOffset = Math.round(34 * dp[0]);
        list.setSelectionFromTop(Math.max(0, current) + list.getHeaderViewsCount(),
                root.getHeight() / 2 - rowCenterOffset);
        drawer.setVisibility(View.VISIBLE);
        drawer.animate().translationX(0f).setDuration(240)
                .setInterpolator(new DecelerateInterpolator(1.6f)).start();
        list.requestFocus();
    }

    private void closeDrawer() {
        if (!drawerOpen) return;
        // A swipe moving the list stops here; the list closes from where it is.
        ((EdgeSwipeLayout) root).cancelSwipe(false);
        drawerOpen = false;
        setBackClosesDrawer(false);
        drawer.animate().translationX(root.getWidth()).setDuration(200)
                .setInterpolator(new DecelerateInterpolator())
                .withEndAction(() -> {
                    if (!drawerOpen) drawer.setVisibility(View.INVISIBLE);
                }).start();
    }

    /** A state page replaces the player: controls are hidden, never drawn underneath it. */
    private void showStatus(String title, String body, String action, Runnable onAction) {
        releasePlayer();
        closeDrawerImmediately();
        overlay.clearLock(); // a lock left on a hidden player would trap back and taps
        overlay.setControlsShown(false);
        overlay.setVisibility(View.GONE);
        surface.setVisibility(View.INVISIBLE);
        status.show(title, body, action, onAction);
    }

    private void hideStatus() {
        status.setVisibility(View.GONE);
        surface.setVisibility(View.VISIBLE);
        overlay.setVisibility(View.VISIBLE);
    }

    private void showPermissionStatus() {
        showStatus("需要视频访问权限", "允许后即可播放手表中的视频", "授权", this::requestMediaPermission);
    }

    private void showEmptyStatus() {
        showStatus("没有视频", "在电脑上运行 watch-transfer\n把视频传到手表即可", "刷新", this::loadAndResume);
    }

    private void watchMediaStore(boolean on) {
        if (on && mediaObserver == null) {
            mediaObserver = new ContentObserver(ui) {
                @Override
                public void onChange(boolean selfChange) {
                    ui.removeCallbacks(mediaChanged);
                    ui.postDelayed(mediaChanged, 1500);
                }
            };
            getContentResolver().registerContentObserver(
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), true, mediaObserver);
        } else if (!on && mediaObserver != null) {
            getContentResolver().unregisterContentObserver(mediaObserver);
            mediaObserver = null;
            ui.removeCallbacks(mediaChanged);
        }
    }

    /** Library changed while visible: refresh the list; start playing only if nothing was there. */
    private final Runnable mediaChanged = () -> {
        if (!started || !hasMediaPermission()) return;
        if (videos.isEmpty()) {
            loadAndResume();
            return;
        }
        // save against the current video while the old list is still in place
        saveCurrentPosition();
        long keepId = current >= 0 && current < videos.size() ? videos.get(current).id : -1;
        queryVideos();
        int index = -1;
        for (int i = 0; i < videos.size(); i++) {
            if (videos.get(i).id == keepId) index = i;
        }
        if (videos.isEmpty()) {
            current = -1;
            showEmptyStatus();
        } else if (index >= 0) {
            current = index;
            adapter.setCurrent(index);
        } else {
            current = -1; // the playing video is gone; nothing may be saved under the old index
            pause();      // the replacement opens paused: give back audio focus and the receiver
            openVideo(0, false);
        }
    };

    private void layoutSurface() {
        int w = root.getWidth(), h = root.getHeight();
        if (w == 0 || h == 0 || videoW == 0 || videoH == 0) return;
        float scale;
        if (store.zoom() == Store.ZOOM_FILL) {
            scale = Math.max((float) w / videoW, (float) h / videoH);
        } else {
            // whole frame inside the round screen: frame diagonal equals the screen diameter
            float diag = (float) Math.sqrt((double) videoW * videoW + (double) videoH * videoH);
            scale = Math.min(w, h) / diag;
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) surface.getLayoutParams();
        lp.width = Math.round(videoW * scale);
        lp.height = Math.round(videoH * scale);
        lp.gravity = Gravity.CENTER;
        surface.setLayoutParams(lp);
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        content.setTranslationX(0f); // back from an edge swipe: the player is in place again
        if (hasMediaPermission()) {
            watchMediaStore(true);
            loadAndResume();
        } else if (!askedPermission) {
            requestMediaPermission();
        } else {
            showPermissionStatus();
        }
    }

    @Override
    protected void onStop() {
        started = false;
        ui.removeCallbacks(drawerAfterEnd);
        watchMediaStore(false);
        saveCurrentPosition();
        releasePlayer();
        closeDrawerImmediately();
        super.onStop();
        ((EdgeSwipeLayout) root).cancelSwipe(true); // a swipe still animating must not act once the player is back
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        thumbs.shutdown();
        media.shutdown(); // pending releases still run
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
    }

    private void closeDrawerImmediately() {
        // Any swipe ends here, its callbacks too, and what it moved is back in place (the list is then hidden below).
        ((EdgeSwipeLayout) root).cancelSwipe(true);
        drawerOpen = false;
        setBackClosesDrawer(false);
        drawer.animate().cancel();
        drawer.setTranslationX(root.getWidth());
        drawer.setVisibility(View.INVISIBLE);
    }

    private boolean hasMediaPermission() {
        return checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestMediaPermission() {
        askedPermission = true;
        requestPermissions(new String[]{Manifest.permission.READ_MEDIA_VIDEO}, REQ_MEDIA);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQ_MEDIA) return;
        if (hasMediaPermission()) {
            if (started) {
                watchMediaStore(true);
                loadAndResume();
            }
        } else {
            showPermissionStatus();
        }
    }

    private void loadAndResume() {
        long keepId = current >= 0 && current < videos.size() ? videos.get(current).id : store.lastId();
        queryVideos();
        if (videos.isEmpty()) {
            showEmptyStatus();
            return;
        }
        hideStatus();
        int index = 0;
        for (int i = 0; i < videos.size(); i++) {
            if (videos.get(i).id == keepId) {
                index = i;
                break;
            }
        }
        wantPlay = true;
        openVideo(index, true);
        overlay.setControlsShown(true);
    }

    private void queryVideos() {
        videos.clear();
        Uri collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL);
        String[] projection = {MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.DURATION};
        String selection = MediaStore.Video.Media.RELATIVE_PATH + " LIKE ?";
        String[] args = {"Movies/%"};
        try (Cursor c = getContentResolver().query(collection, projection, selection, args,
                MediaStore.Video.Media.DISPLAY_NAME + " COLLATE NOCASE ASC")) {
            if (c == null) return;
            int idCol = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID);
            int nameCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME);
            int durCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION);
            while (c.moveToNext()) {
                long id = c.getLong(idCol);
                String name = c.getString(nameCol);
                int dot = name != null ? name.lastIndexOf('.') : -1;
                String title = dot > 0 ? name.substring(0, dot) : String.valueOf(name);
                long dur = c.isNull(durCol) ? 0L : c.getLong(durCol);
                if (dur <= 0) dur = store.duration(id);
                videos.add(new VideoItem(id, ContentUris.withAppendedId(collection, id), title, dur));
            }
        }
        adapter.notifyDataSetChanged();
    }

    // ---------------------------------------------------------------- playback

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        if (started && current >= 0 && player == null) openVideo(current, wantPlay);
        else if (player != null) player.setDisplay(holder);
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        saveCurrentPosition();
        releasePlayer();
    }

    private void openVideo(int index, boolean autoplay) {
        // Another video starts whole; reopening the same one (back from the background, a new surface) keeps the
        // magnified view, which may be locked in place.
        if (index < 0 || index >= videos.size()) return;
        if (videos.get(index).id != magnifiedVideo) resetMagnify();
        magnifiedVideo = videos.get(index).id;
        ui.removeCallbacks(drawerAfterEnd);
        current = index;
        wantPlay = autoplay;
        VideoItem v = videos.get(index);
        store.setLastId(v.id);
        overlay.setTitle(v.title);
        overlay.setProgress(0, v.durationMs);
        overlay.setPlaying(autoplay); // shows the intended state while opening; the button toggles it
        adapter.setCurrent(index);
        long saved = store.position(v.id);
        pendingSeekMs = (v.durationMs > 0 && saved > v.durationMs - 3_000) ? 0 : saved;
        resetSeekState();
        if (!surfaceReady || !started) return;

        // Tearing down a running decoder and opening a file through MediaStore each block for
        // hundreds of milliseconds, so both happen on the media thread, never on the UI thread.
        discardPlayer();
        // nothing plays while the new video opens: give back focus and the noisy receiver now;
        // play() takes them again only when playback really starts
        abandonFocus();
        final MediaPlayer mp = newPlayer();
        player = mp;
        final int gen = openGen;
        final Uri uri = v.uri;
        opening = true;
        media.execute(() -> {
            boolean ok;
            try (ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r")) {
                if (pfd == null) throw new IOException("no descriptor for " + uri);
                mp.setDataSource(pfd.getFileDescriptor());
                ok = true;
            } catch (IOException | IllegalStateException | SecurityException | IllegalArgumentException e) {
                Log.w(TAG, "cannot open " + uri, e);
                ok = false;
            }
            final boolean opened = ok;
            ui.post(() -> {
                if (gen != openGen || player != mp) return; // superseded; already handed to release
                opening = false;
                if (!opened) {
                    failOpen();
                    return;
                }
                try {
                    mp.setDisplay(surface.getHolder());
                    mp.setScreenOnWhilePlaying(true);
                    mp.prepareAsync();
                } catch (IllegalStateException e) {
                    Log.w(TAG, "prepare failed", e);
                    failOpen();
                }
            });
        });
    }

    private MediaPlayer newPlayer() {
        MediaPlayer mp = new MediaPlayer(); // created on the UI thread: callbacks arrive here
        mp.setAudioAttributes(movieAttributes());
        mp.setOnPreparedListener(this::onPrepared);
        mp.setOnCompletionListener(p -> onCompleted());
        mp.setOnErrorListener((p, what, extra) -> {
            Log.w(TAG, "playback error what=" + what + " extra=" + extra);
            if (p != player) return true;
            saveCurrentPosition();
            prepared = false; // in the Error state: discardPlayer must only release it
            ui.removeCallbacks(ticker);
            resetSeekState();
            discardPlayer(); // a failed player is never reused; play() opens the video again
            wantPlay = false;
            abandonFocus();
            overlay.setPlaying(false);
            overlay.showBubble("无法播放此视频", 0);
            return true;
        });
        mp.setOnVideoSizeChangedListener((p, w, h) -> {
            if (w > 0 && h > 0 && (w != videoW || h != videoH)) {
                videoW = w;
                videoH = h;
                layoutSurface();
            }
        });
        return mp;
    }

    /** Opening failed: drop the player so that play() or picking the video retries the open. */
    private void failOpen() {
        discardPlayer();
        wantPlay = false;
        abandonFocus(); // focus and the noisy receiver may still be held from the previous video
        overlay.setPlaying(false);
        overlay.showBubble("无法打开此视频", 0);
    }

    /** Silences the current player at once and releases it on the media thread. */
    private void discardPlayer() {
        openGen++;
        final boolean wasPrepared = prepared;
        final boolean wasOpening = opening;
        prepared = false;
        opening = false;
        final MediaPlayer old = player;
        player = null;
        if (old == null) return;
        if (wasOpening) {
            // setDataSource may still be running on the media thread: the UI thread must not touch
            // this player at all. The release is queued behind the open on the same single thread,
            // so it runs only after setDataSource has returned; the open's own completion is ignored
            // (openGen changed) and an unprepared player never calls back or makes sound.
            media.execute(old::release);
            return;
        }
        old.setOnPreparedListener(null);
        old.setOnCompletionListener(null);
        old.setOnErrorListener(null);
        old.setOnSeekCompleteListener(null);
        old.setOnVideoSizeChangedListener(null);
        if (wasPrepared) old.setVolume(0f, 0f); // only a prepared player makes sound
        media.execute(old::release);
    }

    private void onPrepared(MediaPlayer mp) {
        if (mp != player || current < 0 || current >= videos.size()) return;
        prepared = true;
        VideoItem v = videos.get(current);
        long dur = mp.getDuration();
        if (dur > 0 && dur != v.durationMs) {
            v.durationMs = dur;
            store.setDuration(v.id, dur);
            scheduleListRefresh();
        }
        if (pendingSeekMs > 0) {
            // key frame at or before the saved spot: starts at once, never skips ahead
            seekTo(pendingSeekMs, MediaPlayer.SEEK_PREVIOUS_SYNC); // tracked like every other seek
        }
        overlay.setProgress(pendingSeekMs, dur);
        pendingSeekMs = 0;
        if (wantPlay) play(); else overlay.setPlaying(false);
        startTicker();
    }

    private void onCompleted() {
        if (current < 0 || current >= videos.size()) return;
        VideoItem v = videos.get(current);
        store.setPosition(v.id, 0);
        overlay.setPlaying(false);
        overlay.setProgress(v.durationMs, v.durationMs);
        abandonFocus();
        scheduleListRefresh();
        // one video at a time: stop here and offer the list for the next pick (not while locked)
        ui.removeCallbacks(drawerAfterEnd);
        if (!overlay.isLocked()) ui.postDelayed(drawerAfterEnd, 600);
    }

    private void play() {
        if (player == null) {
            // no player (released, or the last open failed): open the current video again
            if (started && surfaceReady && current >= 0 && current < videos.size()) {
                openVideo(current, true);
            } else {
                wantPlay = true;
            }
            return;
        }
        if (!prepared) {
            wantPlay = true; // still opening; onPrepared starts it
            return;
        }
        if (audio.requestAudioFocus(focusRequest) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            // e.g. during a call: stay paused and show it
            wantPlay = false;
            overlay.setPlaying(false);
            return;
        }
        ui.removeCallbacks(drawerAfterEnd);
        if (!noisyRegistered) {
            registerReceiver(noisyReceiver, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
            noisyRegistered = true;
        }
        player.start();
        wantPlay = true;
        overlay.setPlaying(true);
        startTicker();
    }

    private void pause() {
        wantPlay = false;
        resumeAfterScrub = false; // focus loss during a dial gesture must not restart playback
        if (player != null && prepared && player.isPlaying()) player.pause();
        overlay.setPlaying(false);
        saveCurrentPosition();
        abandonFocus();
    }

    private void abandonFocus() {
        audio.abandonAudioFocusRequest(focusRequest);
        if (noisyRegistered) {
            unregisterReceiver(noisyReceiver);
            noisyRegistered = false;
        }
    }

    private boolean isPlaying() {
        return player != null && prepared && player.isPlaying();
    }

    private long currentPosition() {
        if (holdingSeekTarget()) return seekTarget;
        return player != null && prepared ? player.getCurrentPosition() : 0;
    }

    /** During a dial gesture, and briefly after any seek request. */
    private boolean holdingSeekTarget() {
        return seekTarget >= 0 && (scrubActive || System.currentTimeMillis() - seekTargetAt < SEEK_HOLD_MS);
    }

    /** Saves the target of a seek still in progress, not the spot the decoder is leaving. */
    private void saveCurrentPosition() {
        if (current < 0 || current >= videos.size() || player == null || !prepared) return;
        store.setPosition(videos.get(current).id, currentPosition());
    }

    private void releasePlayer() {
        ui.removeCallbacks(ticker);
        boolean keep = wantPlay;
        discardPlayer();
        wantPlay = keep;
        resetSeekState();
        abandonFocus();
        overlay.setPlaying(false);
    }

    private void startTicker() {
        ui.removeCallbacks(ticker);
        ui.post(ticker);
    }

    private void scheduleListRefresh() {
        ui.removeCallbacks(refreshList);
        ui.postDelayed(refreshList, 250);
    }

    /**
     * Every seek goes straight to the player; the player itself drops a pending seek when a
     * newer one arrives, and the callers keep the rate low (dial previews are debounced, buttons
     * are single key-frame seeks). Nothing here waits for a seek-complete callback, because the
     * player may merge seeks and answer only once: no lost or late callback can stall seeking.
     * The requested target is shown and used as the base for the next relative seek for a short
     * time, so repeated presses add up exactly even before the decoder has landed.
     */
    private void seekTo(long target, int mode) {
        if (player == null || !prepared) return;
        long dur = player.getDuration();
        target = Math.max(0, Math.min(target, Math.max(0, dur - 500)));
        seekTarget = target;
        seekTargetAt = System.currentTimeMillis();
        overlay.setProgress(target, dur);
        player.seekTo(target, mode);
    }

    private void resetSeekState() {
        ui.removeCallbacks(scrubPreview);
        seekTarget = -1;
        scrubActive = false;
        resumeAfterScrub = false;
    }

    // ---------------------------------------------------------------- overlay callbacks

    @Override
    public void onTogglePlay() {
        if (player != null && !prepared) {
            // still opening: the button toggles whether it starts once ready
            wantPlay = !wantPlay;
            overlay.setPlaying(wantPlay);
            return;
        }
        if (isPlaying()) pause(); else play();
    }

    @Override
    public void onSeekBy(int deltaMs) {
        if (player == null || !prepared) return;
        long base = holdingSeekTarget() ? seekTarget : player.getCurrentPosition();
        // nearest key frame (every ~3 s in these files): lands at once instead of decoding up to
        // 3 s of 1080p frames per press; repeated presses still add up exactly from the target
        seekTo(base + deltaMs, MediaPlayer.SEEK_CLOSEST_SYNC);
        startTicker();
    }

    @Override
    public void onOpenList() {
        openDrawer();
    }

    @Override
    public void onToggleZoom() {
        int mode = store.zoom() == Store.ZOOM_FIT ? Store.ZOOM_FILL : Store.ZOOM_FIT;
        store.setZoom(mode);
        resetMagnify();
        layoutSurface();
        overlay.showBubble(mode == Store.ZOOM_FILL ? "铺满屏幕" : "完整画面", 0);
    }

    // ---------------------------------------------------------------- magnifying (a closer look at part of the picture)

    /** How much the picture is magnified beyond its fit/fill size, and where it was moved (from centred), in pixels. */
    private float magnify = 1f, panX, panY;
    /** The video the magnified view belongs to (another one starts whole). */
    private long magnifiedVideo = -1;
    private static final float MAX_MAGNIFY = 6f;

    @Override
    public boolean isMagnified() {
        return magnify > 1.01f;
    }

    @Override
    public void onMagnifyBy(float factor, float focusX, float focusY) {
        magnifyAround(magnify * factor, focusX, focusY);
    }

    @Override
    public void onMagnifyToggle(float x, float y) {
        if (isMagnified()) {
            resetMagnify();
            overlay.showBubble("完整画面", 0);
        } else {
            magnifyAround(2.5f, x, y);
        }
    }

    @Override
    public void onPanBy(float dx, float dy) {
        if (!isMagnified()) return;
        panX += dx;
        panY += dy;
        applyMagnify();
    }

    /** Magnify to [to] keeping the picture's point under ([fx], [fy]) where it is. */
    private void magnifyAround(float to, float fx, float fy) {
        float old = magnify;
        float next = Math.max(1f, Math.min(MAX_MAGNIFY, to));
        // the point's offset from the screen centre, and from the picture's centre before magnifying
        float dx = fx - root.getWidth() / 2f, dy = fy - root.getHeight() / 2f;
        float qx = (dx - panX) / old, qy = (dy - panY) / old;
        magnify = next;
        panX = dx - qx * next;
        panY = dy - qy * next;
        // Snapped to whole only at (not near) 1: a slow pinch adds up from tiny steps instead of being swallowed.
        if (next <= 1f) {
            magnify = 1f;
            panX = panY = 0f;
        }
        applyMagnify();
        int tenths = Math.round(magnify * 10);
        overlay.showBubble(magnify <= 1.01f ? "完整画面" : (tenths / 10) + "." + (tenths % 10) + "×", 0);
    }

    private void resetMagnify() {
        magnify = 1f;
        panX = panY = 0f;
        applyMagnify();
    }

    /**
     * The picture scaled and moved by the GPU (no relayout, no new decoder buffers). It may move a little past its
     * edges, so its corners can be brought into the round screen; a side that fits stays centred.
     */
    private void applyMagnify() {
        if (surface == null || root == null) return;
        float w = root.getWidth(), h = root.getHeight();
        float sw = surface.getWidth() * magnify, sh = surface.getHeight() * magnify;
        float margin = Math.min(w, h) * 0.146f;
        // Whole: centred. Magnified: either axis may go [margin] past the screen, so every corner can be brought
        // inside the round display.
        panX = magnify <= 1.01f ? 0f : clampAxis(panX, sw, w, margin);
        panY = magnify <= 1.01f ? 0f : clampAxis(panY, sh, h, margin);
        surface.setScaleX(magnify);
        surface.setScaleY(magnify);
        surface.setTranslationX(panX);
        surface.setTranslationY(panY);
    }

    private static float clampAxis(float v, float size, float screen, float margin) {
        float lim = Math.max(0f, size - screen) / 2f + margin;
        return Math.max(-lim, Math.min(lim, v));
    }

    /*
     * Circular seek. While the finger moves the decoder is left alone (video paused, dimmed by
     * the seek display): only the target number changes. When the finger rests for a moment one
     * key-frame preview is decoded; on release a single key-frame seek lands and playback resumes.
     * Key-frame seeks need no decoding of the frames in between, so they are fast on the watch.
     */
    @Override
    public long currentPositionMs() {
        return currentPosition();
    }

    @Override
    public void onDialStart() {
        if (player == null || !prepared) return;
        scrubActive = true;
        resumeAfterScrub = player.isPlaying();
        if (resumeAfterScrub) player.pause();
        ui.removeCallbacks(ticker);
    }

    @Override
    public void onDialMove(long targetMs) {
        if (!scrubActive) return;
        scrubPreviewTarget = targetMs;
        seekTarget = targetMs;
        seekTargetAt = System.currentTimeMillis();
        ui.removeCallbacks(scrubPreview);
        ui.postDelayed(scrubPreview, 260);
    }

    @Override
    public void onDialEnd(long targetMs) {
        ui.removeCallbacks(scrubPreview);
        if (player == null || !prepared) return;
        scrubActive = false;
        seekTo(targetMs, MediaPlayer.SEEK_CLOSEST_SYNC);
        boolean resume = resumeAfterScrub;
        resumeAfterScrub = false;
        if (resume) play(); // through audio focus, never a bare start()
        startTicker();
    }

    private final Runnable scrubPreview = () -> {
        if (scrubActive) seekTo(scrubPreviewTarget, MediaPlayer.SEEK_CLOSEST_SYNC);
    };

    @Override
    public void onLockChanged(boolean locked) {
        // Locked, nothing goes back: a back swipe under way (or still animating out) is dropped and undone.
        if (locked) ((EdgeSwipeLayout) root).cancelSwipe(true);
        if (locked) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_OVERLAY, backWhileLocked);
        } else {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backWhileLocked);
        }
    }

    /** Locked: a stray back swipe or key must not leave the video. */
    private final OnBackInvokedCallback backWhileLocked = () -> overlay.showLockHint();

    @Override
    public void onControlsShown(boolean shown) {
        if (shown) startTicker(); else ui.removeCallbacks(ticker);
    }

    // ---------------------------------------------------------------- thumbnails

    @Override
    public void onThumbnailReady() {
        scheduleListRefresh();
    }

    @Override
    public void onDurationKnown(long id, long durationMs) {
        store.setDuration(id, durationMs);
        for (VideoItem v : videos) {
            if (v.id == id && v.durationMs <= 0) v.durationMs = durationMs;
        }
        scheduleListRefresh();
    }

    // ---------------------------------------------------------------- input

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent ev) {
        if (ev.getAction() == MotionEvent.ACTION_SCROLL
                && ev.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)) {
            float delta = -ev.getAxisValue(MotionEvent.AXIS_SCROLL);
            if (overlay.isLocked()) {
                overlay.showLockHint();
                return true;
            }
            if (drawerOpen) {
                float factor = ViewConfiguration.get(this).getScaledVerticalScrollFactor();
                list.scrollListBy(Math.round(delta * factor));
                return true;
            }
            if (player == null || !prepared) return true;
            rotaryAccum += delta;
            if (Math.abs(rotaryAccum) >= 0.9f) {
                int dir = rotaryAccum > 0 ? 1 : -1;
                rotaryAccum = 0f;
                overlay.setControlsShown(true);
                overlay.seekWithFeedback(dir * ROTARY_STEP_MS, dir);
            }
            return true;
        }
        return super.dispatchGenericMotionEvent(ev);
    }

    private void setBackClosesDrawer(boolean enabled) {
        if (enabled == backCallbackRegistered) return;
        if (enabled) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, closeDrawerOnBack);
        } else {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(closeDrawerOnBack);
        }
        backCallbackRegistered = enabled;
    }
}
