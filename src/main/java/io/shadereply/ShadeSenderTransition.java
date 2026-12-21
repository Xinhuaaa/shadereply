package io.shadereply;

import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.TextView;

import java.util.WeakHashMap;

/** A single sender label above the two templates, driven by SystemUI's own transform fraction. */
final class ShadeSenderTransition extends Drawable implements ViewTreeObserver.OnPreDrawListener,
        View.OnAttachStateChangeListener {
    private static final int MESSAGES = NotificationResources.id("notification_messaging");
    private static final int NAME = NotificationResources.id("message_name");
    private static final int[] HEADINGS = {
            android.R.id.title, NotificationResources.id("conversation_text"),
            NotificationResources.id("header_text_secondary")
    };
    private static final WeakHashMap<View, ShadeSenderTransition> active = new WeakHashMap<>();

    private final ViewGroup host;
    private final View compact, expanded;
    private final TextView from, to;
    private final String compactText, expandedText;
    private final BannerTemplateTransition.Track track;
    private ValueAnimator clock;
    private float start, progress;

    static void update(ViewGroup host, View compact, View expanded, boolean group, boolean expanding,
            float fraction, ValueAnimator animator) {
        ShadeSenderTransition current = active.get(host);
        if (current != null && (current.compact != compact || current.expanded != expanded || !current.valid())) {
            current.finish();
            current = null;
        }
        if (current == null) {
            if (!host.isAttachedToWindow() || compact.getParent() != host || expanded.getParent() != host) return;
            TextView from = latestSender(compact);
            TextView to = latestSender(expanded);
            // One-to-one chats often put the sender in the title instead of the first messaging group.
            if (!group && from == null) {
                from = heading(compact, null);
                if (from == null) return;
                TextView title = heading(expanded, from.getText());
                if (title != null) to = title;
            }
            BannerTemplateTransition.Track track = BannerTemplateTransition.senderTrack(host, from, to);
            if (track == null) return;
            current = new ShadeSenderTransition(host, compact, expanded, from, to, track, expanding);
            active.put(host, current);
            host.addOnAttachStateChangeListener(current);
            host.getViewTreeObserver().addOnPreDrawListener(current);
            host.getOverlay().add(current);
        }
        current.render(expanding, fraction, animator);
    }

    private static TextView latestSender(View template) {
        if (!(template.findViewById(MESSAGES) instanceof ViewGroup groups)) return null;
        for (int i = groups.getChildCount() - 1; i >= 0; --i) {
            View row = groups.getChildAt(i);
            if (row.getVisibility() == View.GONE) continue;
            // Never search back through history for another occurrence of this name.
            return label(row, NAME);
        }
        return null;
    }

    private static TextView heading(View template, CharSequence expected) {
        for (int id : HEADINGS) {
            TextView title = label(template, id);
            if (title != null && (expected == null || TextUtils.equals(expected, title.getText()))) return title;
        }
        return null;
    }

    private static TextView label(View root, int id) {
        return id != 0 && root.findViewById(id) instanceof TextView text && text.getVisibility() != View.GONE
                && text.getWidth() > 0 && !TextUtils.isEmpty(text.getText()) ? text : null;
    }

    private ShadeSenderTransition(ViewGroup host, View compact, View expanded, TextView from, TextView to,
            BannerTemplateTransition.Track track, boolean expanding) {
        this.host = host;
        this.compact = compact;
        this.expanded = expanded;
        this.from = from;
        this.to = to;
        compactText = from.getText().toString();
        expandedText = to.getText().toString();
        this.track = track;
        progress = expanding ? 0f : 1f;
        setBounds(0, 0, host.getWidth(), host.getHeight());
    }

    private void render(boolean expanding, float fraction, ValueAnimator animator) {
        if (animator != clock) {
            // Reversing a tap creates another animator starting at zero. Keep the current position.
            start = progress;
            clock = animator;
        }
        float p = Math.max(0f, Math.min(1f, fraction));
        if (clock == null) {
            progress = expanding ? p : 1f - p;
        } else {
            float eased = p * p * (3f - 2f * p);
            progress = start + ((expanding ? 1f : 0f) - start) * eased;
        }
        track.hide();
        invalidateSelf();
    }

    private boolean valid() {
        return compact.getParent() == host && expanded.getParent() == host
                && from.isAttachedToWindow() && to.isAttachedToWindow()
                && from.getVisibility() != View.GONE && to.getVisibility() != View.GONE
                && TextUtils.equals(compactText, from.getText()) && TextUtils.equals(expandedText, to.getText());
    }

    @Override public boolean onPreDraw() {
        // Both roots are visible only during a transform, including a paused drag.
        if (!valid() || !compact.isShown() || !expanded.isShown()) finish();
        return true;
    }

    private void finish() {
        active.remove(host);
        host.removeOnAttachStateChangeListener(this);
        ViewTreeObserver observer = host.getViewTreeObserver();
        if (observer.isAlive()) observer.removeOnPreDrawListener(this);
        host.getOverlay().remove(this);
        track.restore();
    }

    @Override public void draw(Canvas canvas) { track.draw(canvas, progress); }
    @Override public void onViewAttachedToWindow(View view) {}
    @Override public void onViewDetachedFromWindow(View view) { finish(); }
    @Override public void setAlpha(int alpha) {}
    @Override public void setColorFilter(ColorFilter colorFilter) {}
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
