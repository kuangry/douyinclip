package com.douyinclip.mobile;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;

/** Three visible pages, with the video surface travelling with the finger. No player ownership. */
final class FeedPager extends FrameLayout {
    interface Listener {
        void onPage(int index);
        void onBoundary(boolean first);
        void onTap();
        void onDoubleTap(float x, float y);
    }
    private final Listener listener;
    private final GestureDetector taps;
    private final int slop;
    private final float density;
    private VelocityTracker velocity;
    private ValueAnimator animator;
    private int index, count;
    private float downX, downY, offset;
    private boolean dragging, settling, ignorePointers;

    FeedPager(Context context, Listener listener) {
        super(context);
        this.listener = listener;
        density = getResources().getDisplayMetrics().density;
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        setTag("feed_surface");
        setContentDescription("视频画面，上滑下一条，下滑上一条，点按暂停，双击收藏");
        setClipChildren(true);
        setClickable(true);
        taps = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                if (!settling && !dragging) FeedPager.this.listener.onTap();
                return true;
            }
            @Override public boolean onDoubleTap(MotionEvent e) {
                if (!settling && !dragging) FeedPager.this.listener.onDoubleTap(e.getX(), e.getY());
                return true;
            }
        });
        taps.setIsLongpressEnabled(false);
    }

    void setPages(int selected, int total, View previous, View current, View next) {
        cancelMotion();
        index = selected;
        count = total;
        removeAllViews();
        if (previous != null) addPage(previous, -1);
        if (current != null) addPage(current, 0);
        if (next != null) addPage(next, 1);
        arrange();
    }

    private void addPage(View page, int relative) {
        page.setTag(relative);
        addView(page, new FrameLayout.LayoutParams(-1, -1));
    }

    private void arrange() {
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            child.setTranslationY(((Integer) child.getTag()) * getHeight() + offset);
        }
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        cancelMotion();
        arrange();
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent event) { return true; }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (settling) return true;
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            cancelMotion(); ignorePointers = true; return true;
        }
        if (ignorePointers) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) ignorePointers = false;
            return true;
        }
        if (action == MotionEvent.ACTION_DOWN) {
            recycleVelocity();
            velocity = VelocityTracker.obtain();
            downX = event.getX(); downY = event.getY();
            dragging = false;
        }
        if (velocity != null) velocity.addMovement(event);
        if (action == MotionEvent.ACTION_MOVE) {
            float dy = event.getY() - downY, dx = event.getX() - downX;
            if (!dragging && Math.abs(dy) > slop && Math.abs(dy) > Math.abs(dx)) {
                dragging = true;
                MotionEvent cancel = MotionEvent.obtain(event);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                taps.onTouchEvent(cancel);
                cancel.recycle();
                getParent().requestDisallowInterceptTouchEvent(true);
            }
            if (dragging) {
                boolean edge = dy > 0 && index == 0 || dy < 0 && index == count - 1;
                offset = Math.max(-getHeight(), Math.min(getHeight(), dy * (edge ? .25f : 1f)));
                arrange();
            }
        }
        if (!dragging) taps.onTouchEvent(event);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (dragging) {
                float speed = 0;
                if (velocity != null) {
                    velocity.computeCurrentVelocity(1000);
                    speed = velocity.getYVelocity();
                }
                int direction = offset < 0 ? 1 : -1;
                boolean edge = index + direction < 0 || index + direction >= count;
                boolean commit = action == MotionEvent.ACTION_UP && !edge
                        && (Math.abs(offset) > getHeight() * .22f
                        || Math.abs(offset) > 40 * density && Math.abs(speed) > 650 * density
                        && Math.signum(speed) == Math.signum(offset));
                if (edge && action == MotionEvent.ACTION_UP) listener.onBoundary(index == 0);
                settle(commit ? direction : 0);
            }
            recycleVelocity();
            dragging = false;
        }
        return true;
    }

    private void settle(final int direction) {
        settling = true;
        animator = ValueAnimator.ofFloat(offset, direction == 0 ? 0 : -direction * getHeight());
        animator.setDuration(direction == 0 ? 190 : 220);
        animator.setInterpolator(new DecelerateInterpolator());
        animator.addUpdateListener(value -> { offset = (Float) value.getAnimatedValue(); arrange(); });
        animator.addListener(new AnimatorListenerAdapter() {
            private boolean cancelled;
            @Override public void onAnimationCancel(Animator value) { cancelled = true; }
            @Override public void onAnimationEnd(Animator value) {
                animator = null;
                settling = false;
                if (!cancelled && direction != 0) listener.onPage(index + direction);
            }
        });
        animator.start();
    }

    void cancelMotion() {
        long now = android.os.SystemClock.uptimeMillis();
        MotionEvent cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0, 0, 0);
        taps.onTouchEvent(cancel); cancel.recycle();
        ignorePointers = false;
        if (animator != null) animator.cancel();
        animator = null;
        settling = false; dragging = false; offset = 0;
        recycleVelocity();
        arrange();
    }

    private void recycleVelocity() {
        if (velocity != null) velocity.recycle();
        velocity = null;
    }
    @Override protected void onDetachedFromWindow() {
        cancelMotion();
        super.onDetachedFromWindow();
    }
}
