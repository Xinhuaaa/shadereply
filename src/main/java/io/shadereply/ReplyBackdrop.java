package io.shadereply;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Region;
import android.os.SystemClock;
import android.util.Log;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowManager.LayoutParams;
import android.view.animation.PathInterpolator;

import java.util.HashMap;
import java.util.function.BooleanSupplier;

final class ReplyBackdrop implements View.OnAttachStateChangeListener, ViewTreeObserver.OnPreDrawListener {
    private static final int BLUR_FLAG = LayoutParams.FLAG_BLUR_BEHIND;
    private static final HashMap<View, ReplyBackdrop> ACTIVE_WINDOWS = new HashMap<>();
    private static final PathInterpolator EASE_OUT = new PathInterpolator(0.20f, 0.68f, 0.24f, 1f);
    private static final long SWIPE_SETTLE_DELAY_MS = 120;

    private final View window;
    private final WindowManager manager;
    private final int radius;
    private final int originalRadius;
    private final boolean originalFlag;
    private View watchedView;
    private BooleanSupplier editorOpen;
    private View replyCard;
    private Runnable dismissReply;
    private OutsideTouchWindow outsideTouchWindow;
    private boolean floatingReply;
    private boolean touchWindowUnavailable;
    private ValueAnimator animation;
    private ValueAnimator swipeRestore;
    private BooleanSupplier swipeAtRest;
    private long earliestSwipeRestore;
    private float animationTarget;
    private float progress;
    private float swipeVisibility = 1f;
    private int appliedRadius;
    private boolean closed;

    static ReplyBackdrop forView(View view) {
        View root = view.getRootView();
        ReplyBackdrop active = ACTIVE_WINDOWS.get(root);
        if (active != null) return active;
        if (!root.isAttachedToWindow() || !(root.getLayoutParams() instanceof LayoutParams attrs)) return null;
        WindowManager manager = root.getContext().getSystemService(WindowManager.class);
        if (manager == null || !manager.isCrossWindowBlurEnabled()) return null;
        if ((attrs.flags & BLUR_FLAG) != 0 && attrs.getBlurBehindRadius() > 0) return null;
        ReplyBackdrop backdrop = new ReplyBackdrop(root, manager, attrs);
        ACTIVE_WINDOWS.put(root, backdrop);
        root.addOnAttachStateChangeListener(backdrop);
        return backdrop;
    }

    static ReplyBackdrop activeForView(View view) {
        return ACTIVE_WINDOWS.get(view.getRootView());
    }

    private ReplyBackdrop(View window, WindowManager manager, LayoutParams attrs) {
        this.window = window;
        this.manager = manager;
        originalRadius = appliedRadius = attrs.getBlurBehindRadius();
        originalFlag = (attrs.flags & BLUR_FLAG) != 0;
        radius = Math.min(48, Math.round(12 * window.getResources().getDisplayMetrics().density));
    }

    float startDrag(View row) {
        float visibleProgress = progress * swipeVisibility;
        stopWatchingView();
        stopAnimation();
        stopSwipeRestore();
        swipeVisibility = 1f;
        setProgress(visibleProgress);
        watchedView = row;
        if (row != window) row.addOnAttachStateChangeListener(this);
        return progress;
    }

    void drag(float fraction) {
        setProgress(Math.max(0f, Math.min(1f, fraction)));
    }

    float progress() {
        return progress;
    }

    View editorView() {
        return editorOpen == null ? null : watchedView;
    }

    void setSwipeVisibility(float visibility) {
        stopSwipeRestore();
        swipeVisibility = visibility;
        setProgress(progress);
    }

    void restoreAfterSwipe(BooleanSupplier atRest) {
        if (closed || editorOpen == null || swipeVisibility == 1f) return;
        stopSwipeRestore();
        // Native dismissal starts after touch dispatch. Restore only after the editor's card returns.
        earliestSwipeRestore = SystemClock.uptimeMillis() + SWIPE_SETTLE_DELAY_MS;
        swipeAtRest = atRest;
        window.postInvalidateDelayed(SWIPE_SETTLE_DELAY_MS);
    }

    private void animateSwipeRestore() {
        if (!ValueAnimator.areAnimatorsEnabled()) {
            setSwipeVisibility(1f);
            return;
        }
        swipeRestore = ValueAnimator.ofFloat(swipeVisibility, 1f);
        swipeRestore.setDuration(160);
        swipeRestore.setInterpolator(EASE_OUT);
        swipeRestore.addUpdateListener(frame -> {
            if (editorOpen == null || !editorOpen.getAsBoolean()) {
                collapse();
                return;
            }
            swipeVisibility = (float) frame.getAnimatedValue();
            setProgress(progress);
        });
        swipeRestore.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator ended) { swipeRestore = null; }
        });
        swipeRestore.start();
    }

    void expand() {
        animateTo(1f, 150);
    }

    void keepForEditor(View view, BooleanSupplier isOpen, View card, Runnable dismiss, boolean floating) {
        if (closed) return;
        stopWatchingView();
        watchedView = view;
        editorOpen = isOpen;
        replyCard = card;
        dismissReply = dismiss;
        floatingReply = floating;
        if (view != window) view.addOnAttachStateChangeListener(this);
        window.getViewTreeObserver().addOnPreDrawListener(this);
        expand();
    }

    View replyCard() {
        return dismissReply != null && appliedRadius > 0 ? replyCard : null;
    }

    boolean isFloating() {
        return floatingReply;
    }

    void dismissReply() {
        Runnable dismiss = dismissReply;
        if (dismiss != null && editorOpen != null && editorOpen.getAsBoolean()) dismiss.run();
    }

    void collapse() {
        stopSwipeRestore();
        stopWatchingView();
        animateTo(0f, 200);
    }

    @Override public boolean onPreDraw() {
        if (editorOpen != null) {
            if (!editorOpen.getAsBoolean()) collapse();
            else {
                if (swipeAtRest != null && SystemClock.uptimeMillis() >= earliestSwipeRestore
                        && swipeAtRest.getAsBoolean()) {
                    swipeAtRest = null;
                    animateSwipeRestore();
                }
                setProgress(progress);
                updateOutsideTouchWindow();
            }
        }
        return true;
    }

    private void updateOutsideTouchWindow() {
        if (!floatingReply || replyCard() == null || swipeVisibility < 1f) {
            removeOutsideTouchWindow();
            return;
        }
        if (outsideTouchWindow != null) {
            outsideTouchWindow.updateRegion();
            return;
        }
        if (touchWindowUnavailable) return;
        try {
            outsideTouchWindow = new OutsideTouchWindow();
        } catch (RuntimeException error) {
            touchWindowUnavailable = true;
            Log.w("WeChatShadeReply", "Could not attach the reply backdrop touch window", error);
        }
    }

    private void removeOutsideTouchWindow() {
        if (outsideTouchWindow == null) return;
        outsideTouchWindow.remove();
        outsideTouchWindow = null;
    }

    private void animateTo(float target, int duration) {
        if (closed || animation != null && animationTarget == target) return;
        stopAnimation();
        if (progress == target || !ValueAnimator.areAnimatorsEnabled()) {
            setProgress(target);
            if (target == 0f) close();
            return;
        }
        animationTarget = target;
        animation = ValueAnimator.ofFloat(progress, target);
        animation.setDuration(duration);
        animation.setInterpolator(EASE_OUT);
        animation.addUpdateListener(frame -> setProgress((float) frame.getAnimatedValue()));
        animation.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator ended) {
                animation = null;
                if (target == 0f) close();
            }
        });
        animation.start();
    }

    private void setProgress(float value) {
        if (closed) return;
        progress = value;
        if (!(window.getLayoutParams() instanceof LayoutParams attrs)) return;
        int nextRadius = Math.round(radius * value * swipeVisibility);
        boolean blur = nextRadius > 0 || originalFlag;
        if (nextRadius == 0) nextRadius = originalRadius;
        boolean hasBlur = (attrs.flags & BLUR_FLAG) != 0;
        int currentRadius = attrs.getBlurBehindRadius();
        if (hasBlur && currentRadius > 0 && currentRadius != appliedRadius) return;
        if (currentRadius == nextRadius && blur == hasBlur) return;
        int previousFlags = attrs.flags;
        attrs.flags = blur ? attrs.flags | BLUR_FLAG : attrs.flags & ~BLUR_FLAG;
        attrs.setBlurBehindRadius(nextRadius);
        try {
            if (window.isAttachedToWindow()) manager.updateViewLayout(window, attrs);
            appliedRadius = nextRadius;
        } catch (RuntimeException error) {
            attrs.flags = previousFlags;
            attrs.setBlurBehindRadius(currentRadius);
            Log.w("WeChatShadeReply", "Could not update the reply window blur", error);
        }
    }

    private void stopAnimation() {
        if (animation == null) return;
        animation.removeAllListeners();
        animation.removeAllUpdateListeners();
        animation.cancel();
        animation = null;
    }

    private void stopSwipeRestore() {
        swipeAtRest = null;
        if (swipeRestore == null) return;
        swipeRestore.removeAllListeners();
        swipeRestore.removeAllUpdateListeners();
        swipeRestore.cancel();
        swipeRestore = null;
    }

    private void stopWatchingView() {
        if (watchedView == null) return;
        if (watchedView != window) watchedView.removeOnAttachStateChangeListener(this);
        if (editorOpen != null) {
            ViewTreeObserver observer = window.getViewTreeObserver();
            if (observer.isAlive()) observer.removeOnPreDrawListener(this);
        }
        watchedView = null;
        editorOpen = null;
        replyCard = null;
        dismissReply = null;
        floatingReply = false;
        removeOutsideTouchWindow();
    }

    private final class OutsideTouchWindow {
        private final View surface;
        private final WindowManager overlayManager;
        private final Region touchable = new Region(), applied = new Region();
        private final Rect cardBounds = new Rect();
        private final int[] location = new int[2];

        OutsideTouchWindow() {
            int type = LayoutParams.TYPE_APPLICATION_OVERLAY;
            var context = window.getContext().createWindowContext(window.getDisplay(), type, null);
            overlayManager = context.getSystemService(WindowManager.class);
            surface = new View(context);
            surface.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            GestureDetector detector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
                @Override public boolean onDown(MotionEvent event) { return true; }
                @Override public boolean onSingleTapUp(MotionEvent event) {
                    if (!touchable.contains((int) event.getX(), (int) event.getY())) return false;
                    surface.post(ReplyBackdrop.this::dismissReply);
                    return true;
                }
            });
            surface.setOnTouchListener((view, event) -> {
                detector.onTouchEvent(event);
                return true;
            });
            surface.getViewTreeObserver().addOnPreDrawListener(() -> {
                updateRegion();
                return true;
            });
            LayoutParams params = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, type,
                    LayoutParams.FLAG_NOT_FOCUSABLE | LayoutParams.FLAG_ALT_FOCUSABLE_IM
                            | LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.TOP | Gravity.LEFT;
            params.setFitInsetsTypes(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            params.setTitle("ShadeReply backdrop");
            overlayManager.addView(surface, params);
        }

        void updateRegion() {
            var rootSurface = surface.getRootSurfaceControl();
            if (rootSurface == null || surface.getWidth() == 0 || replyCard == null) return;
            touchable.set(0, 0, surface.getWidth(), surface.getHeight());
            replyCard.getLocationOnScreen(location);
            cardBounds.set(location[0], location[1], location[0] + replyCard.getWidth(),
                    location[1] + replyCard.getHeight());
            surface.getLocationOnScreen(location);
            cardBounds.offset(-location[0], -location[1]);
            touchable.op(cardBounds, Region.Op.DIFFERENCE);
            if (!touchable.equals(applied)) {
                rootSurface.setTouchableRegion(touchable);
                applied.set(touchable);
            }
        }

        void remove() {
            try {
                overlayManager.removeViewImmediate(surface);
            } catch (IllegalArgumentException detached) {
                // The window can already be gone when SystemUI removes the display.
            }
        }
    }

    private void close() {
        if (closed) return;
        stopAnimation();
        stopSwipeRestore();
        stopWatchingView();
        setProgress(0f);
        closed = true;
        window.removeOnAttachStateChangeListener(this);
        ACTIVE_WINDOWS.remove(window);
    }

    @Override public void onViewAttachedToWindow(View view) {}

    @Override public void onViewDetachedFromWindow(View view) {
        if (view == window) close();
        else collapse();
    }
}
