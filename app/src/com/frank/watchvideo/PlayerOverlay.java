package com.frank.watchvideo;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.CornerPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.DecelerateInterpolator;

import java.util.Date;
import java.util.Locale;

/**
 * Round-screen playback layer drawn on one canvas.
 * Tap: show / hide controls (play-pause, -10 s / +10 s, list, a small lock at the top).
 * Draw a circle anywhere: clockwise forwards, counter-clockwise backwards; one full turn is a
 * fixed time per video (equal angle = equal time, see {@link #msPerTurn}).
 * Lock (like Bilibili): touches and the bezel are ignored; a tap only reveals the lock at the
 * top for a moment, and tapping it unlocks.
 */
final class PlayerOverlay extends View {
    interface Listener {
        void onTogglePlay();

        void onSeekBy(int deltaMs);

        void onOpenList();

        void onToggleZoom();

        /** Live playback position; the overlay's own copy is only refreshed while controls show. */
        long currentPositionMs();

        void onDialStart();

        void onDialMove(long targetMs);

        void onDialEnd(long targetMs);

        void onControlsShown(boolean shown);

        void onLockChanged(boolean locked);

        /** The picture is magnified (one finger then pans it instead of drawing the seek circle). */
        boolean isMagnified();

        /** Pinch: magnify by [factor] around a point on the screen. */
        void onMagnifyBy(float factor, float focusX, float focusY);

        /** Move the magnified picture by a drag of [dx], [dy] pixels. */
        void onPanBy(float dx, float dy);

        /** Long-press: magnify around the point (or, already magnified, back to the whole picture). */
        void onMagnifyToggle(float x, float y);
    }

    static final int ACCENT = 0xFF9B7BE8;
    static final int ACCENT_DEEP = 0xFF744DB2;
    private static final long HIDE_DELAY_MS = 3500;
    private static final long LOCK_ICONS_MS = 2500;
    private static final double TWO_PI = Math.PI * 2.0;
    private static final double ENGAGE_RAD = Math.toRadians(22);
    private static final int TICKS_PER_TURN = 24;

    private final float dp;
    private final Listener listener;
    private final GestureDetector gestures;
    private final int touchSlop;

    private final Paint scrim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint progress = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint knob = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint button = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint accentFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glyphFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glyphStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint timePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint clockPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint smallPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint bubblePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint bigPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint deltaPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint hintPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();
    private final RectF listPill = new RectF();

    private float cx, cy, radius, ringR, centerR, sideR, sideOffset, lockOffset, lockR;

    private float shown;
    private boolean controlsShown;
    private ValueAnimator showAnim;
    private final Runnable autoHide = () -> setControlsShown(false);
    private boolean playing;
    private String title = "";
    private CharSequence titleShown = "";
    private String clockText = "";
    private long position, duration;
    private boolean tapHandled;
    /** The current tap went down in the middle column while magnified (see middleWhileMagnified). */
    private boolean downMiddle;

    private boolean tracking, dialing;
    private int dialPointer = -1;
    private float downX, downY;
    private double lastAngle, sweep;
    private long dialStartMs, dialTargetMs;
    private int lastTick;
    private boolean atLimit;
    private boolean palmTouch;
    /** Two fingers pinching, or one finger moving a magnified picture: no taps, no seek circle in this touch. */
    private boolean pinching, panning, panTouch;
    /** A long-press zoomed back out: the rest of that touch is ignored. */
    private boolean longPressEnded;
    private float lastX, lastY, lastFocusX, lastFocusY;
    private final android.view.ScaleGestureDetector scaler;

    private boolean locked;
    private float lockIcons;
    private ValueAnimator lockAnim;
    private final Runnable hideLockIcons = () -> animateLockIcons(false);

    private String bubble;
    private int bubbleSide;
    private float bubbleAlpha;
    private ValueAnimator bubbleAnim;

    PlayerOverlay(Context context, Listener listener) {
        super(context);
        this.listener = listener;
        dp = getResources().getDisplayMetrics().density;
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        float sp = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 1f,
                getResources().getDisplayMetrics());

        scrim.setColor(0xFF000000);
        track.setStyle(Paint.Style.STROKE);
        track.setStrokeWidth(4.5f * dp);
        track.setColor(0xFFFFFFFF);
        progress.setStyle(Paint.Style.STROKE);
        progress.setStrokeWidth(4.5f * dp);
        progress.setStrokeCap(Paint.Cap.ROUND);
        progress.setColor(ACCENT);
        knob.setColor(0xFFFFFFFF);
        button.setColor(0xFFFFFFFF);
        accentFill.setColor(ACCENT_DEEP);
        glyphFill.setColor(0xFFFFFFFF);
        glyphFill.setPathEffect(new CornerPathEffect(2.5f * dp));
        glyphStroke.setColor(0xFFFFFFFF);
        glyphStroke.setStyle(Paint.Style.STROKE);
        glyphStroke.setStrokeWidth(2.2f * dp);
        glyphStroke.setStrokeCap(Paint.Cap.ROUND);

        Typeface medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        titlePaint.setColor(0xFFFFFFFF);
        titlePaint.setTextSize(13.5f * sp);
        titlePaint.setTypeface(medium);
        titlePaint.setTextAlign(Paint.Align.CENTER);
        timePaint.setColor(0xFFFFFFFF);
        timePaint.setTextSize(12.5f * sp);
        timePaint.setTextAlign(Paint.Align.CENTER);
        timePaint.setFontFeatureSettings("tnum");
        clockPaint.setColor(0xFFFFFFFF);
        clockPaint.setTextSize(13f * sp);
        clockPaint.setTypeface(medium);
        clockPaint.setTextAlign(Paint.Align.CENTER);
        smallPaint.setColor(0xFFFFFFFF);
        smallPaint.setTextSize(8.5f * sp);
        smallPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        smallPaint.setTextAlign(Paint.Align.CENTER);
        bubblePaint.setColor(0xFFFFFFFF);
        bubblePaint.setTextSize(14f * sp);
        bubblePaint.setTypeface(medium);
        bubblePaint.setTextAlign(Paint.Align.CENTER);
        bigPaint.setColor(0xFFFFFFFF);
        bigPaint.setTextSize(26f * sp);
        bigPaint.setTypeface(medium);
        bigPaint.setTextAlign(Paint.Align.CENTER);
        bigPaint.setFontFeatureSettings("tnum");
        deltaPaint.setColor(ACCENT);
        deltaPaint.setTextSize(14f * sp);
        deltaPaint.setTypeface(medium);
        deltaPaint.setTextAlign(Paint.Align.CENTER);
        deltaPaint.setFontFeatureSettings("tnum");
        hintPaint.setColor(0x99FFFFFF);
        hintPaint.setTextSize(11f * sp);
        hintPaint.setTextAlign(Paint.Align.CENTER);

        scaler = new android.view.ScaleGestureDetector(context, new android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScaleBegin(android.view.ScaleGestureDetector d) {
                lastFocusX = d.getFocusX();
                lastFocusY = d.getFocusY();
                return true;
            }

            @Override
            public boolean onScale(android.view.ScaleGestureDetector d) {
                // Two fingers: magnify around them, and follow them as they move together.
                listener.onMagnifyBy(d.getScaleFactor(), d.getFocusX(), d.getFocusY());
                listener.onPanBy(d.getFocusX() - lastFocusX, d.getFocusY() - lastFocusY);
                lastFocusX = d.getFocusX();
                lastFocusY = d.getFocusY();
                return true;
            }
        });
        scaler.setQuickScaleEnabled(false); // double-tap keeps its own meaning (seek / fit)

        gestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                // Where the tap went down decides how it is taken, the same way as double-taps are (their down).
                downMiddle = middleWhileMagnified(e);
                return true;
            }

            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                // Magnified, a tap in the middle column may be the first half of "show it whole" (double-tap): its
                // control (play, list, lock) waits until the tap is confirmed as single.
                if (downMiddle) {
                    tapHandled = false;
                    return false;
                }
                tapHandled = controlsShown && pressButtonAt(e.getX(), e.getY());
                return tapHandled;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                if (tapHandled) {
                    tapHandled = false;
                    return true;
                }
                if (middleWhileMagnified(e) && controlsShown && pressButtonAt(e.getX(), e.getY())) return true;
                setControlsShown(!controlsShown);
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                float third = radius / 3f;
                // Magnified, a double-tap in the middle always shows the whole picture again. If its first tap pressed
                // a control, the second presses it again (a double-tap on a control has always been two presses).
                if (middleWhileMagnified(e)) {
                    listener.onMagnifyToggle(e.getX(), e.getY()); // nothing else: its taps pressed no control
                    return true;
                }
                if (controlsShown && pressButtonAt(e.getX(), e.getY())) return true;
                if (e.getX() < cx - third) {
                    seekWithFeedback(-10_000, -1);
                } else if (e.getX() > cx + third) {
                    seekWithFeedback(10_000, 1);
                } else if (listener.isMagnified()) {
                    listener.onMagnifyToggle(e.getX(), e.getY()); // magnified: the middle double-tap shows it whole again
                } else {
                    listener.onToggleZoom();
                }
                return true;
            }

            @Override
            public void onLongPress(MotionEvent e) {
                // Look closer at a spot (one finger, no pinch needed); again, and the whole picture is back.
                if (pinching || panning || dialing) return;
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                listener.onMagnifyToggle(e.getX(), e.getY());
                // The rest of this touch: magnified, the finger now moves the picture (from here, no jump);
                // whole again, it does nothing more (no seek circle from a press that was a zoom).
                tracking = false;
                panTouch = listener.isMagnified();
                lastX = panDownX = e.getX();
                lastY = panDownY = e.getY();
                if (!panTouch) longPressEnded = true;
            }
        });
    }

    // ------------------------------------------------------------------ state from the activity

    void setTitle(String t) {
        title = t == null ? "" : t;
        titleShown = TextUtils.ellipsize(title, titlePaint, 150 * dp, TextUtils.TruncateAt.END);
        invalidate();
    }

    void setProgress(long positionMs, long durationMs) {
        duration = durationMs;
        if (dialing) return;
        position = positionMs;
        if (shown > 0f) {
            updateClock();
            invalidate();
        }
    }

    void setPlaying(boolean p) {
        playing = p;
        if (p) {
            scheduleHide();
        } else if (!locked && !dialing) {
            removeCallbacks(autoHide);
            setControlsShown(true);
        }
        invalidate();
    }

    boolean controlsShown() {
        return controlsShown;
    }

    boolean isLocked() {
        return locked;
    }

    void setControlsShown(boolean show) {
        if (show && locked) return;
        if (show) scheduleHide(); else removeCallbacks(autoHide);
        if (controlsShown == show) return;
        controlsShown = show;
        if (show) updateClock();
        if (showAnim != null) showAnim.cancel();
        showAnim = ValueAnimator.ofFloat(shown, show ? 1f : 0f);
        showAnim.setDuration(180);
        showAnim.setInterpolator(new DecelerateInterpolator());
        showAnim.addUpdateListener(a -> {
            shown = (float) a.getAnimatedValue();
            invalidate();
        });
        showAnim.start();
        listener.onControlsShown(show);
    }

    void showBubble(String text, int side) {
        bubble = text;
        bubbleSide = side;
        if (bubbleAnim != null) bubbleAnim.cancel();
        bubbleAnim = ValueAnimator.ofFloat(1f, 1f, 0f);
        bubbleAnim.setDuration(1000);
        bubbleAnim.addUpdateListener(a -> {
            bubbleAlpha = (float) a.getAnimatedValue();
            invalidate();
        });
        bubbleAnim.start();
    }

    void seekWithFeedback(int deltaMs, int side) {
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        listener.onSeekBy(deltaMs);
        showBubble((deltaMs > 0 ? "+" : "−") + Math.abs(deltaMs / 1000) + " 秒", side);
    }

    /** Bezel or back while locked: reveal the lock buttons so it is clear why nothing happens. */
    void showLockHint() {
        if (locked) revealLockIcons();
    }

    private void updateClock() {
        clockText = DateFormat.getTimeFormat(getContext()).format(new Date());
    }

    private void scheduleHide() {
        removeCallbacks(autoHide);
        if (playing && !dialing) postDelayed(autoHide, HIDE_DELAY_MS);
    }

    // ------------------------------------------------------------------ lock

    private void setLocked(boolean lock) {
        if (locked == lock) return;
        locked = lock;
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        if (lock) {
            setControlsShown(false);
            revealLockIcons();
            showBubble("屏幕已锁定", 0);
        } else {
            removeCallbacks(hideLockIcons);
            animateLockIcons(false);
            showBubble("已解锁", 0);
            setControlsShown(true);
        }
        listener.onLockChanged(lock);
    }

    /** Unlock silently (no bubble, no haptics), e.g. when the player is replaced by a status page. */
    void clearLock() {
        if (!locked) return;
        locked = false;
        removeCallbacks(hideLockIcons);
        if (lockAnim != null) lockAnim.cancel();
        lockIcons = 0f;
        listener.onLockChanged(false);
        invalidate();
    }

    private void revealLockIcons() {
        animateLockIcons(true);
        removeCallbacks(hideLockIcons);
        postDelayed(hideLockIcons, LOCK_ICONS_MS);
    }

    private void animateLockIcons(boolean in) {
        float to = in ? 1f : 0f;
        if (lockIcons == to) return;
        if (lockAnim != null) lockAnim.cancel();
        lockAnim = ValueAnimator.ofFloat(lockIcons, to);
        lockAnim.setDuration(160);
        lockAnim.addUpdateListener(a -> {
            lockIcons = (float) a.getAnimatedValue();
            invalidate();
        });
        lockAnim.start();
    }

    /** The icon is small; the touch target is larger so it is still easy to hit. */
    private boolean onLockButton(float x, float y) {
        return dist(x, y, cx, cy - lockOffset) <= lockR + 7 * dp; // stays clear of the clock below
    }

    // ------------------------------------------------------------------ buttons

    private boolean pressButtonAt(float x, float y) {
        if (onLockButton(x, y)) {
            setLocked(true);
            return true;
        }
        if (dist(x, y, cx, cy) <= centerR + 8 * dp) {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            listener.onTogglePlay();
            scheduleHide();
            return true;
        }
        if (dist(x, y, cx - sideOffset, cy) <= sideR + 6 * dp) {
            seekWithFeedback(-10_000, -1);
            scheduleHide();
            return true;
        }
        if (dist(x, y, cx + sideOffset, cy) <= sideR + 6 * dp) {
            seekWithFeedback(10_000, 1);
            scheduleHide();
            return true;
        }
        if (x >= listPill.left - 8 * dp && x <= listPill.right + 8 * dp
                && y >= listPill.top - 8 * dp && y <= listPill.bottom + 8 * dp) {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            listener.onOpenList();
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ touch

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        cx = w / 2f;
        cy = h / 2f;
        radius = Math.min(w, h) / 2f;
        ringR = radius - 6.5f * dp;
        centerR = 28 * dp;
        sideR = 19 * dp;
        sideOffset = 52 * dp;
        lockR = 11 * dp;
        lockOffset = radius - 25 * dp; // single lock at the top, clear of the progress ring
        float pillY = cy + radius - 30 * dp;
        listPill.set(cx - 26 * dp, pillY - 13 * dp, cx + 26 * dp, pillY + 13 * dp);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int action = e.getActionMasked();
        if (locked) {
            if (action == MotionEvent.ACTION_UP) {
                if (lockIcons > 0.5f && onLockButton(e.getX(), e.getY())) setLocked(false);
                else revealLockIcons();
            }
            return true;
        }
        // palm, sleeve or wrist contact: a large touch is not input. A second small finger is a pinch (zoom).
        if (action == MotionEvent.ACTION_DOWN) { palmTouch = e.getSize() > 0.45f; pinching = false; panning = false; longPressEnded = false; }
        if (longPressEnded) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) longPressEnded = false;
            return true;
        }
        // During a seek circle a small second finger is ignored, but a palm (a large contact) still ends it.
        if (action == MotionEvent.ACTION_POINTER_DOWN && dialing && !palmTouch && e.getSize(e.getActionIndex()) > 0.45f) {
            rejectAsPalm(e);
        }
        if (action == MotionEvent.ACTION_POINTER_DOWN && !dialing && !palmTouch) {
            if (e.getSize(e.getActionIndex()) > 0.45f) {
                rejectAsPalm(e); // a pinch in progress is reset too
            } else if (!pinching) {
                pinching = true;
                cancelGestures(e.getX(), e.getY());
            }
        }
        // A contact that grows into a palm mid-gesture (or is large when it lifts) is rejected too: whatever it was
        // doing ends cleanly and nothing is pressed.
        if (!palmTouch && (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP
                || action == MotionEvent.ACTION_POINTER_UP)) {
            for (int i = 0; i < e.getPointerCount(); i++) {
                if (e.getSize(i) > 0.45f) {
                    rejectAsPalm(e);
                    break;
                }
            }
        }
        if (pinching && !palmTouch) {
            scaler.onTouchEvent(e);
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) pinching = false;
            return true;
        }
        if (palmTouch) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) palmTouch = false;
            cancelGestures(e.getX(), e.getY());
            return true;
        }

        // Magnified: one finger moves the picture (the seek circle waits until it is whole again).
        if (action == MotionEvent.ACTION_DOWN) {
            panTouch = listener.isMagnified();
            lastX = panDownX = e.getX();
            lastY = panDownY = e.getY();
        }
        if (panTouch) {
            if (action == MotionEvent.ACTION_MOVE) {
                if (!panning && Math.hypot(e.getX() - panDownX, e.getY() - panDownY) > touchSlop) {
                    panning = true;
                    cancelGestures(e.getX(), e.getY());
                }
                if (panning) {
                    listener.onPanBy(e.getX() - lastX, e.getY() - lastY);
                    lastX = e.getX();
                    lastY = e.getY();
                    return true;
                }
            }
            if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) && panning) {
                panning = false;
                return true;
            }
            if (panning) return true;
            return gestures.onTouchEvent(e);
        }
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                tracking = duration > 0;
                dialing = false;
                dialPointer = e.getPointerId(0);
                downX = e.getX();
                downY = e.getY();
                lastAngle = angleOf(downX, downY);
                sweep = 0;
                break;
            case MotionEvent.ACTION_MOVE:
                if (tracking) {
                    // Only the finger that started the circle draws it; another contact is ignored.
                    int p = e.findPointerIndex(dialPointer);
                    if (p < 0) break;
                    for (int i = 0; i < e.getHistorySize(); i++) {
                        trackDial(e.getHistoricalX(p, i), e.getHistoricalY(p, i));
                    }
                    trackDial(e.getX(p), e.getY(p));
                }
                break;
            case MotionEvent.ACTION_POINTER_UP:
                // The circle's own finger lifted (another still down): the circle ends here, the rest of the touch
                // does nothing.
                if (e.getPointerId(e.getActionIndex()) == dialPointer) {
                    tracking = false;
                    if (dialing) finishDial();
                    longPressEnded = true;
                    cancelGestures(e.getX(), e.getY());
                    return true;
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                tracking = false;
                if (dialing) {
                    finishDial();
                    return true;
                }
                break;
            default:
                break;
        }
        if (dialing) return true;
        return gestures.onTouchEvent(e);
    }

    private float panDownX, panDownY;

    /** A tap in the middle column while the picture is magnified (where a double-tap shows it whole). */
    private boolean middleWhileMagnified(MotionEvent e) {
        return listener.isMagnified() && Math.abs(e.getX() - cx) <= radius / 3f;
    }

    /** The touch became a palm: a pinch is reset, a seek circle is finished where it stands, nothing else acts. */
    private void rejectAsPalm(MotionEvent e) {
        palmTouch = true;
        if (pinching) {
            MotionEvent cancel = MotionEvent.obtain(e);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            scaler.onTouchEvent(cancel);
            cancel.recycle();
            pinching = false;
        }
        panning = false;
        panTouch = false;
        tracking = false;
        if (dialing) finishDial();
        cancelGestures(e.getX(), e.getY());
    }

    private void cancelGestures(float x, float y) {
        MotionEvent cancel = MotionEvent.obtain(0, 0, MotionEvent.ACTION_CANCEL, x, y, 0);
        gestures.onTouchEvent(cancel);
        cancel.recycle();
    }

    private void trackDial(float x, float y) {
        double a = angleOf(x, y);
        if (dist(x, y, cx, cy) < 22 * dp) {
            lastAngle = a; // near the centre the angle is noise
            return;
        }
        double d = a - lastAngle;
        if (d > Math.PI) d -= TWO_PI;
        else if (d < -Math.PI) d += TWO_PI;
        lastAngle = a;
        sweep += d;

        if (!dialing) {
            if (dist(x, y, downX, downY) > touchSlop && Math.abs(sweep) >= ENGAGE_RAD) startDial(x, y);
            return;
        }
        long raw = dialStartMs + Math.round(sweep / TWO_PI * msPerTurn(duration));
        boolean limit = raw <= 0 || raw >= duration;
        long target = Math.max(0, Math.min(duration, raw));
        if (limit && !atLimit) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        atLimit = limit;
        int tick = (int) Math.floor(sweep / TWO_PI * TICKS_PER_TURN);
        if (tick != lastTick && !limit) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        lastTick = tick;
        if (target != dialTargetMs) {
            dialTargetMs = target;
            listener.onDialMove(target);
            postInvalidateOnAnimation();
        }
    }

    private void startDial(float x, float y) {
        dialing = true;
        removeCallbacks(autoHide);
        cancelGestures(x, y);
        tapHandled = false;
        position = listener.currentPositionMs();
        dialStartMs = position;
        dialTargetMs = position;
        sweep = 0; // the engage angle itself does not move time
        lastTick = 0;
        atLimit = false;
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
        listener.onDialStart();
        invalidate();
    }

    private void finishDial() {
        dialing = false;
        position = dialTargetMs;
        listener.onDialEnd(dialTargetMs);
        long delta = dialTargetMs - dialStartMs;
        if (Math.abs(delta) >= 1000) {
            showBubble((delta > 0 ? "快进 " : "后退 ") + format(Math.abs(delta)), 0);
        }
        scheduleHide();
        invalidate();
    }

    /**
     * Time moved by one full turn, fixed per video so equal angles always move equal time:
     * one eighth of the length, at least 30 s and at most 5 min, rounded to 5 s.
     * Examples: 3.5 min video 30 s per turn; 30 min video 3:45; 2 h video 5:00.
     */
    static long msPerTurn(long durationMs) {
        long ms = Math.max(30_000L, Math.min(300_000L, durationMs / 8));
        return Math.round(ms / 5000.0) * 5000L;
    }

    // ------------------------------------------------------------------ drawing

    @Override
    protected void onDraw(Canvas canvas) {
        if (dialing) {
            drawDial(canvas);
        } else if (shown > 0f) {
            drawControls(canvas);
        }
        if (lockIcons > 0f && locked) drawLockButtons(canvas, lockIcons, true);
        if (bubbleAlpha > 0f && bubble != null) drawBubble(canvas);
    }

    private void drawRing(Canvas c, float f, int a, boolean bigKnob) {
        track.setAlpha(60 * a / 255);
        c.drawCircle(cx, cy, ringR, track);
        rect.set(cx - ringR, cy - ringR, cx + ringR, cy + ringR);
        progress.setAlpha(a);
        if (f > 0f) c.drawArc(rect, -90f, 360f * f, false, progress);
        double ang = Math.toRadians(-90.0 + 360.0 * f);
        knob.setAlpha(a);
        c.drawCircle(cx + ringR * (float) Math.cos(ang), cy + ringR * (float) Math.sin(ang),
                (bigKnob ? 7f : 5f) * dp, knob);
    }

    private void drawControls(Canvas c) {
        int a = (int) (255 * shown);
        scrim.setAlpha((int) (140 * shown));
        c.drawCircle(cx, cy, radius, scrim);
        drawRing(c, duration > 0 ? Math.min(1f, (float) position / duration) : 0f, a, false);

        accentFill.setAlpha(a);
        c.drawCircle(cx, cy, centerR, accentFill);
        glyphFill.setAlpha(a);
        if (playing) drawPause(c, cx, cy); else drawPlay(c, cx, cy);

        button.setAlpha((int) (46 * shown));
        c.drawCircle(cx - sideOffset, cy, sideR, button);
        c.drawCircle(cx + sideOffset, cy, sideR, button);
        glyphStroke.setAlpha(a);
        smallPaint.setAlpha(a);
        drawSkip(c, cx - sideOffset, cy, false);
        drawSkip(c, cx + sideOffset, cy, true);

        drawLockButtons(c, shown, false);

        clockPaint.setAlpha(a);
        c.drawText(clockText, cx, cy - 53 * dp, clockPaint);
        titlePaint.setAlpha(a);
        c.drawText(titleShown, 0, titleShown.length(), cx, cy - 34 * dp, titlePaint);
        timePaint.setAlpha(a);
        c.drawText(format(position) + "  /  " + format(duration), cx, cy + 50 * dp, timePaint);

        button.setAlpha((int) (46 * shown));
        c.drawRoundRect(listPill, listPill.height() / 2f, listPill.height() / 2f, button);
        drawListGlyph(c, listPill.centerX(), listPill.centerY(), a);
    }

    /** Seek display while drawing a circle: target time, change, length and time per turn. */
    private void drawDial(Canvas c) {
        scrim.setAlpha(170);
        c.drawCircle(cx, cy, radius, scrim);
        drawRing(c, duration > 0 ? (float) dialTargetMs / duration : 0f, 255, true);

        float big = cy - (bigPaint.ascent() + bigPaint.descent()) / 2f;
        c.drawText(format(dialTargetMs), cx, big, bigPaint);
        long delta = dialTargetMs - dialStartMs;
        c.drawText((delta >= 0 ? "+" : "−") + format(Math.abs(delta)), cx, big - 38 * dp, deltaPaint);
        c.drawText("总长 " + format(duration), cx, big + 26 * dp, hintPaint);
        c.drawText("每圈 " + format(msPerTurn(duration)), cx, big + 42 * dp, hintPaint);
        drawDirectionArrows(c);
    }

    /** Two faint arcs with heads showing the clockwise direction. */
    private void drawDirectionArrows(Canvas c) {
        float r = ringR - 16 * dp;
        glyphStroke.setAlpha(110);
        glyphFill.setAlpha(110);
        rect.set(cx - r, cy - r, cx + r, cy + r);
        c.drawArc(rect, -60f, 40f, false, glyphStroke);
        c.drawArc(rect, 120f, 40f, false, glyphStroke);
        drawArrowHead(c, r, -20f);
        drawArrowHead(c, r, 160f);
    }

    private void drawArrowHead(Canvas c, float r, float deg) {
        double th = Math.toRadians(deg);
        float px = cx + r * (float) Math.cos(th), py = cy + r * (float) Math.sin(th);
        float tx = (float) -Math.sin(th), ty = (float) Math.cos(th);
        float nx = (float) Math.cos(th), ny = (float) Math.sin(th);
        float head = 4.5f * dp;
        path.reset();
        path.moveTo(px + tx * head, py + ty * head);
        path.lineTo(px + nx * head * 0.8f - tx * head * 0.4f, py + ny * head * 0.8f - ty * head * 0.4f);
        path.lineTo(px - nx * head * 0.8f - tx * head * 0.4f, py - ny * head * 0.8f - ty * head * 0.4f);
        path.close();
        c.drawPath(path, glyphFill);
    }

    private void drawLockButtons(Canvas c, float alpha, boolean closed) {
        int a = (int) (255 * alpha);
        float y = cy - lockOffset;
        scrim.setAlpha((int) (120 * alpha));
        c.drawCircle(cx, y, lockR, scrim);
        button.setAlpha((int) (40 * alpha));
        c.drawCircle(cx, y, lockR, button);
        drawLockGlyph(c, cx, y + 1.5f * dp, 0.62f, a, closed);
    }

    private void drawPlay(Canvas c, float x, float y) {
        path.reset();
        path.moveTo(x - 7f * dp, y - 10.5f * dp);
        path.lineTo(x + 11f * dp, y);
        path.lineTo(x - 7f * dp, y + 10.5f * dp);
        path.close();
        c.drawPath(path, glyphFill);
    }

    private void drawPause(Canvas c, float x, float y) {
        float w = 5.5f * dp, h = 19f * dp, gap = 3.5f * dp, r = 2f * dp;
        rect.set(x - gap - w, y - h / 2, x - gap, y + h / 2);
        c.drawRoundRect(rect, r, r, glyphFill);
        rect.set(x + gap, y - h / 2, x + gap + w, y + h / 2);
        c.drawRoundRect(rect, r, r, glyphFill);
    }

    /** Circular arrow with "10"; forward points clockwise, backward is mirrored. */
    private void drawSkip(Canvas c, float x, float y, boolean forward) {
        float r = 10f * dp;
        c.save();
        if (!forward) c.scale(-1f, 1f, x, y);
        rect.set(x - r, y - r, x + r, y + r);
        c.drawArc(rect, -60f, 300f, false, glyphStroke);
        double th = Math.toRadians(-120.0);
        float px = x + r * (float) Math.cos(th), py = y + r * (float) Math.sin(th);
        float dx = (float) -Math.sin(th), dy = (float) Math.cos(th);
        float nx = (float) Math.cos(th), ny = (float) Math.sin(th);
        float head = 4f * dp;
        path.reset();
        path.moveTo(px + dx * head, py + dy * head);
        path.lineTo(px + nx * head * 0.85f - dx * head * 0.3f, py + ny * head * 0.85f - dy * head * 0.3f);
        path.lineTo(px - nx * head * 0.85f - dx * head * 0.3f, py - ny * head * 0.85f - dy * head * 0.3f);
        path.close();
        c.drawPath(path, glyphFill);
        c.restore();
        float baseline = y - (smallPaint.ascent() + smallPaint.descent()) / 2f;
        c.drawText("10", x, baseline, smallPaint);
    }

    private void drawListGlyph(Canvas c, float x, float y, int alpha) {
        glyphStroke.setAlpha(alpha);
        float w = 7f * dp, gap = 4.2f * dp;
        for (int i = -1; i <= 1; i++) {
            float ly = y + i * gap;
            c.drawPoint(x - w - 2.5f * dp, ly, glyphStroke);
            c.drawLine(x - w + 1.5f * dp, ly, x + w + 1.5f * dp, ly, glyphStroke);
        }
    }

    /** Padlock centred on (x, y); the shackle is lifted (open) when unlocked. */
    private void drawLockGlyph(Canvas c, float x, float y, float s, int alpha, boolean closed) {
        float bw = 7f * dp * s, bh = 5.5f * dp * s, top = y - 1f * dp * s;
        glyphFill.setAlpha(alpha);
        rect.set(x - bw, top, x + bw, top + 2 * bh);
        c.drawRoundRect(rect, 2f * dp * s, 2f * dp * s, glyphFill);
        float sw = glyphStroke.getStrokeWidth();
        glyphStroke.setStrokeWidth(2f * dp * s);
        glyphStroke.setAlpha(alpha);
        float r = 4.4f * dp * s;
        float lift = closed ? 0f : 2.6f * dp * s;
        rect.set(x - r, top - 1.6f * r - lift, x + r, top + 0.4f * r - lift);
        c.drawArc(rect, 180f, 180f, false, glyphStroke);
        c.drawLine(x - r, top - 0.6f * r - lift, x - r, top - lift, glyphStroke);
        c.drawLine(x + r, top - 0.6f * r - lift, x + r, top, glyphStroke);
        glyphStroke.setStrokeWidth(sw);
    }

    private void drawBubble(Canvas c) {
        float bx = cx + bubbleSide * radius * 0.5f;
        float by = bubbleSide == 0 ? cy + radius * 0.48f : cy;
        int a = (int) (255 * bubbleAlpha);
        float w = bubblePaint.measureText(bubble) / 2f + 12 * dp;
        float h = 15 * dp;
        rect.set(bx - w, by - h, bx + w, by + h);
        scrim.setAlpha((int) (170 * bubbleAlpha));
        c.drawRoundRect(rect, h, h, scrim);
        bubblePaint.setAlpha(a);
        c.drawText(bubble, bx, by - (bubblePaint.ascent() + bubblePaint.descent()) / 2f, bubblePaint);
    }

    static String format(long ms) {
        long s = Math.max(0, ms / 1000);
        long h = s / 3600, m = (s % 3600) / 60, sec = s % 60;
        return h > 0 ? String.format(Locale.ROOT, "%d:%02d:%02d", h, m, sec)
                : String.format(Locale.ROOT, "%02d:%02d", m, sec);
    }

    private double angleOf(float x, float y) {
        return Math.atan2(y - cy, x - cx);
    }

    private static float dist(float x1, float y1, float x2, float y2) {
        float dx = x1 - x2, dy = y1 - y2;
        return (float) Math.sqrt(dx * dx + dy * dy);
    }
}
