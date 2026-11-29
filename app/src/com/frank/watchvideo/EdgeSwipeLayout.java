package com.frank.watchvideo;

import android.content.Context;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;

/**
 * The root of the player: a swipe that starts at the left edge and moves right is "go back", like the
 * watch's own swipe-to-dismiss (which this app turns off, because drawing circles on the screen seeks).
 * Only touches that begin within {@link #EDGE_DP} of the left edge are considered; everything else goes
 * to the player and the list exactly as before.
 *
 * While the finger moves, {@link Host#swipeTarget()} follows it (the whole player, or the open list);
 * past a third of the width, or with a quick flick, the back action runs; otherwise it springs back.
 */
final class EdgeSwipeLayout extends FrameLayout {

    interface Host {
        /** Locked: no back. The swipe only reminds the wearer why (the lock hint). */
        boolean backBlocked();

        void showBackBlocked();

        /** The view that follows the finger: the open list, else the whole player. */
        View swipeTarget();

        /** The back action itself (close the list, or leave the player), after the view has slid out. */
        void swipedBack(View target);
    }

    private static final float EDGE_DP = 22f;
    private static final float FLING_DP_PER_S = 900f;

    private final Host host;
    private final float edge;
    private final float flingSpeed;
    private final int slop;

    private boolean candidate;
    private boolean dragging;
    private float downX, downY;
    private View target;
    private VelocityTracker velocity;

    EdgeSwipeLayout(Context context, Host host) {
        super(context);
        this.host = host;
        float dp = context.getResources().getDisplayMetrics().density;
        edge = EDGE_DP * dp;
        flingSpeed = FLING_DP_PER_S * dp;
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                candidate = e.getX() <= edge;
                dragging = false;
                // Screen coordinates: the view that follows the finger may be this one.
                downX = e.getRawX();
                downY = e.getRawY();
                if (candidate) track(e);
                return false;
            case MotionEvent.ACTION_MOVE:
                if (!candidate || dragging) return dragging;
                track(e);
                float dx = e.getRawX() - downX, dy = e.getRawY() - downY;
                if (dx > slop && dx > Math.abs(dy) * 1.2f) {
                    // From here the gesture is "back": the player and the list get a cancel.
                    dragging = true;
                    downX = e.getRawX();
                    if (host.backBlocked()) {
                        host.showBackBlocked();
                        target = null;
                    } else {
                        target = host.swipeTarget();
                        if (target != null) target.animate().cancel();
                    }
                    getParent().requestDisallowInterceptTouchEvent(true);
                    return true;
                }
                if (Math.abs(dy) > slop * 2 || dx < -slop) candidate = false; // a scroll or a circle, not back
                return false;
            case MotionEvent.ACTION_POINTER_DOWN:
                candidate = false; // two fingers: never back
                return false;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                reset();
                return false;
            default:
                return false;
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (!dragging) return false;
        track(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                if (target != null) target.setTranslationX(Math.max(0f, e.getRawX() - downX + slop));
                return true;
            case MotionEvent.ACTION_UP:
                finish(true);
                return true;
            case MotionEvent.ACTION_CANCEL:
                finish(false);
                return true;
            default:
                return true;
        }
    }

    private void finish(boolean lifted) {
        View t = target;
        float speed = 0f;
        if (velocity != null) {
            velocity.computeCurrentVelocity(1000);
            speed = velocity.getXVelocity();
        }
        reset();
        if (t == null) return;
        float width = getWidth();
        float moved = t.getTranslationX();
        boolean go = lifted && (moved > width / 3f || (speed > flingSpeed && moved > slop));
        if (go) {
            t.animate().translationX(width).setDuration(160).setInterpolator(new DecelerateInterpolator())
                    .withEndAction(() -> host.swipedBack(t)).start();
        } else {
            t.animate().translationX(0f).setDuration(180).setInterpolator(new DecelerateInterpolator()).start();
        }
    }

    private void track(MotionEvent e) {
        if (velocity == null) velocity = VelocityTracker.obtain();
        // In screen coordinates, so a view that moves with the finger still measures its speed.
        MotionEvent screen = MotionEvent.obtain(e);
        screen.setLocation(e.getRawX(), e.getRawY());
        velocity.addMovement(screen);
        screen.recycle();
    }

    private void reset() {
        candidate = false;
        dragging = false;
        target = null;
        if (velocity != null) {
            velocity.recycle();
            velocity = null;
        }
    }
}
