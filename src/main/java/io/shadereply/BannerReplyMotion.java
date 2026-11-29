package io.shadereply;

import android.animation.ArgbEvaluator;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.LayerDrawable;
import android.text.Layout;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.PathInterpolator;
import android.widget.TextView;

final class BannerReplyMotion {
    static final long OPEN_DURATION_MS = 475;
    static final long PULL_OPEN_DURATION_MS = 300;
    private static final PathInterpolator FIELD_EASING = new PathInterpolator(0.34f, 0f, 0.27f, 1f);
    private static final PathInterpolator SEND_EASING = new PathInterpolator(0.30f, 0.16f, 0.38f, 1.11f);
    private static final int DEFAULT_FIELD_COLOR = 0x29ffffff;
    private static final ArgbEvaluator COLORS = new ArgbEvaluator();

    private final View card;
    private final ButtonFrame origin;
    private final BannerCollapseContent.Layer field, text, send;
    private final ViewGroup sendParent;
    private final boolean clipChildren, clipPadding;
    private final int[] position = new int[2];
    private final Pill pill = new Pill();
    private final float density;
    private final EditorFrame closingFrame;
    private final float closingSendTravel;
    private boolean clippingChanged, pillAttached;

    record ButtonFrame(Rect bounds, int color, Label label, float labelOpacity) {
        static ButtonFrame capture(View button, Rect bounds) {
            if (button == null || bounds == null || bounds.isEmpty()) return null;
            Label label = null;
            int fallback = DEFAULT_FIELD_COLOR;
            if (button instanceof TextView text) {
                fallback = (text.getCurrentTextColor() & 0x00ffffff) | 0x2d000000;
                Layout layout = text.getLayout();
                if (layout != null && layout.getLineCount() > 0) {
                    label = new Label(layout, text.getCompoundPaddingLeft() - text.getScrollX(),
                            text.getBaseline() - layout.getLineBaseline(0) - text.getScrollY());
                }
            }
            return new ButtonFrame(new Rect(bounds), fillColor(button, fallback), label, 1f);
        }
    }

    private record Label(Layout layout, int x, int y) {}

    static Runnable holdOrigin(View card, ButtonFrame origin) {
        if (origin == null || !card.isAttachedToWindow()
                || !android.animation.ValueAnimator.areAnimatorsEnabled()) return null;
        Pill placeholder = new Pill();
        placeholder.render(origin.bounds(), origin.color(), origin.label(), origin.labelOpacity(), 1f);
        placeholder.setBounds(0, 0, card.getWidth(), card.getHeight());
        card.getOverlay().add(placeholder);
        Runnable release = () -> card.getOverlay().remove(placeholder);
        card.postDelayed(release, 650);
        return release;
    }

    static BannerReplyMotion create(View card, View editor, ButtonFrame origin, boolean closing) {
        if (editor == null || origin == null) return null;
        View field = child(editor, "remote_input_content");
        if (field == null) return null;
        return new BannerReplyMotion(card, origin, field,
                child(field, "remote_input_text"), child(editor, "remote_input_send"), closing);
    }

    private BannerReplyMotion(View card, ButtonFrame origin, View field, View text, View send, boolean closing) {
        this.card = card;
        this.origin = origin;
        this.field = new BannerCollapseContent.Layer(field);
        this.text = text == null ? null : new BannerCollapseContent.Layer(text);
        this.send = send == null ? null : new BannerCollapseContent.Layer(send);
        density = field.getResources().getDisplayMetrics().density;
        sendParent = send != null && send.getParent() instanceof ViewGroup group ? group : null;
        clipChildren = sendParent != null && sendParent.getClipChildren();
        clipPadding = sendParent != null && sendParent.getClipToPadding();
        closingFrame = closing ? EditorFrame.capture(card, field, send) : null;
        closingSendTravel = closingFrame != null && this.send != null ? sendTravel() : 0f;
    }

    void render(float progress, int height) {
        resetTransforms();
        float fieldProgress = FIELD_EASING.getInterpolation(phase(progress, 0f, 0.65f));
        float handoff = smooth(phase(progress, 0.63f, 0.80f));
        float departure = phase(progress, 0.55f, 1f);
        float spring = SEND_EASING.getInterpolation(departure);
        float sendOpacity = smooth(phase(departure, 0.02f, 0.49f));
        float sendScale = 0.54f + 0.46f * spring;
        if (closingFrame != null) {
            Rect bounds = closingFrame.fieldBounds();
            field.apply(0f, 0f);
            if (closingFrame.send() != null) send.apply(0f, 0f);
            drawPill(bounds, height, progress, fieldProgress, handoff);
            pill.drawEditor(closingFrame, height, handoff, sendOpacity, closingSendTravel * (1f - spring), sendScale);
            return;
        }
        if (field.view.getWidth() > 0 && field.view.getHeight() > 0) {
            drawPill(relativeBounds(card, field.view), height, progress, fieldProgress, handoff);
            field.apply(handoff, 0f);
        }
        if (text != null) text.apply(smooth(phase(progress, 0.62f, 0.83f)), 0f);
        if (send != null) {
            allowSendTravel();
            // Keep the icon centered as it scales, including on templates with a custom pivot.
            View icon = send.view;
            float pivotX = icon.getPivotX() - icon.getWidth() * 0.5f;
            float pivotY = icon.getPivotY() - icon.getHeight() * 0.5f;
            send.apply(sendOpacity, sendTravel() * (1f - spring) + pivotX * (sendScale - 1f),
                    pivotY * (sendScale - 1f), sendScale, sendScale);
        }
    }

    void resetTransforms() {
        field.reset();
        if (text != null) text.reset();
        if (send != null) send.reset();
    }

    void finish() {
        resetTransforms();
        if (pillAttached) {
            card.getOverlay().remove(pill);
            pillAttached = false;
        }
        if (clippingChanged) {
            sendParent.setClipChildren(clipChildren);
            sendParent.setClipToPadding(clipPadding);
            clippingChanged = false;
        }
    }

    private float sendTravel() {
        field.view.getLocationInWindow(position);
        int fieldLeft = position[0], fieldRight = fieldLeft + field.view.getWidth();
        send.view.getLocationInWindow(position);
        float halfButton = send.view.getWidth() * 0.5f;
        float sendCenter = position[0] + halfButton;
        float inset = halfButton + 15f * density;
        float from = sendCenter >= (fieldLeft + fieldRight) * 0.5f
                ? Math.max(fieldLeft + halfButton, fieldRight - inset)
                : Math.min(fieldRight - halfButton, fieldLeft + inset);
        return from - sendCenter;
    }

    private void drawPill(Rect fieldBounds, int height, float progress, float fieldProgress, float handoff) {
        Rect from = origin.bounds();
        pill.rect.set(
                lerp(from.left, fieldBounds.left, fieldProgress),
                lerp(from.top, fieldBounds.top, fieldProgress),
                lerp(from.right, fieldBounds.right, fieldProgress),
                lerp(from.bottom, fieldBounds.bottom, fieldProgress));
        if (closingFrame != null) pill.rect.offset(0f, Math.min(0f, height - pill.rect.bottom));
        int tint = fillColor(field.view, DEFAULT_FIELD_COLOR);
        int color = (int) COLORS.evaluate(fieldProgress, origin.color(), tint);
        float labelOpacity = origin.labelOpacity() * (1f - smooth(phase(progress, 0f, 0.42f)));
        pill.render(color, origin.label(), labelOpacity, 1f - handoff);
        if (!pillAttached) {
            pill.setBounds(0, 0, card.getWidth(), card.getHeight());
            card.getOverlay().add(pill);
            pillAttached = true;
        }
        if (pillAttached) pill.invalidateSelf();
    }

    private static Rect relativeBounds(View card, View view) {
        int[] position = new int[2];
        card.getLocationInWindow(position);
        int x = position[0], y = position[1];
        view.getLocationInWindow(position);
        int left = position[0] - x, top = position[1] - y;
        return new Rect(left, top, left + view.getWidth(), top + view.getHeight());
    }

    private record EditorFrame(Rect fieldBounds, Bitmap field, Rect sendBounds, Bitmap send) {
        static EditorFrame capture(View card, View field, View send) {
            Rect fieldBounds = relativeBounds(card, field);
            Bitmap fieldImage = BannerTemplateTransition.captureBitmap(field, fieldBounds);
            if (fieldImage == null) return null;
            Rect sendBounds = send == null ? null : relativeBounds(card, send);
            Bitmap sendImage = BannerTemplateTransition.captureBitmap(send, sendBounds);
            return new EditorFrame(fieldBounds, fieldImage, sendBounds, sendImage);
        }
    }

    private static int fillColor(View view, int fallback) {
        var tint = view.getBackgroundTintList();
        if (tint != null) return tint.getColorForState(view.getDrawableState(), tint.getDefaultColor());
        Integer color = drawableColor(view.getBackground(), view.getDrawableState());
        return color == null ? fallback : color;
    }

    private static Integer drawableColor(Drawable background, int[] state) {
        if (background instanceof GradientDrawable gradient && gradient.getColor() != null)
            return gradient.getColor().getColorForState(state, gradient.getColor().getDefaultColor());
        if (background instanceof ColorDrawable color) return color.getColor();
        if (background instanceof InsetDrawable inset) return drawableColor(inset.getDrawable(), state);
        if (background instanceof LayerDrawable layers) {
            for (int i = layers.getNumberOfLayers() - 1; i >= 0; i--) {
                if (layers.getId(i) == android.R.id.mask) continue;
                Integer color = drawableColor(layers.getDrawable(i), state);
                if (color != null) return color;
            }
        }
        return null;
    }

    static PullOrigin pullOrigin(View card, ButtonFrame button, View editor, View expandedActions) {
        if (button == null || editor == null) return null;
        View field = child(editor, "remote_input_content");
        return field == null ? null : new PullOrigin(card, button, field, expandedActions);
    }

    static final class PullOrigin extends Pill implements View.OnAttachStateChangeListener {
        private final View card, field;
        private final Rect current;
        private final int[] position = new int[2];
        private final BannerCollapseContent.Layer expandedActions;
        private final ButtonFrame button;
        private final Runnable timeout = this::finish;
        private boolean attached;

        PullOrigin(View card, ButtonFrame button, View field, View expandedActions) {
            this.card = card;
            this.field = field;
            this.expandedActions = expandedActions == null ? null : new BannerCollapseContent.Layer(expandedActions);
            this.button = button;
            current = new Rect(button.bounds());
        }

        void follow(float progress, int height, int heightChange, float openingProgress) {
            if (!card.isAttachedToWindow()) return;
            current.set(button.bounds());
            current.offset(0, heightChange);
            if (openingProgress > 0f) alignWithEditor(height, openingProgress);
            if (expandedActions != null) {
                expandedActions.reset();
                expandedActions.apply(0f, 0f);
            }
            int tint = fillColor(field, DEFAULT_FIELD_COLOR);
            float blend = smooth(phase(progress, 0f, 0.90f));
            int color = (int) COLORS.evaluate(blend, button.color(), tint);
            float labelOpacity = 1f - smooth(phase(progress, 0.04f, 0.76f));
            render(current, color, button.label(), labelOpacity, 1f);
            setBounds(0, 0, card.getWidth(), Math.max(card.getHeight(), current.bottom));
            if (!attached) {
                card.getOverlay().add(this);
                card.addOnAttachStateChangeListener(this);
                attached = true;
            }
            invalidateSelf();
        }

        private void alignWithEditor(int height, float openingProgress) {
            Rect origin = button.bounds();
            int inset = Math.round(16f * card.getResources().getDisplayMetrics().density);
            int left = inset, right = card.getWidth() - inset;
            float fraction = 0.22f * openingProgress;
            if (field.getWidth() > origin.width()) {
                card.getLocationInWindow(position);
                int cardX = position[0], cardY = position[1];
                field.getLocationInWindow(position);
                int fieldLeft = position[0] - cardX;
                int fieldBottom = position[1] - cardY + field.getHeight();
                if (fieldLeft >= 0 && fieldLeft + field.getWidth() <= card.getWidth()) {
                    left = fieldLeft;
                    right = fieldLeft + field.getWidth();
                }
                // Preserve the editor's bottom inset at handoff instead of using the compact button's inset.
                if (field.getHeight() > 0 && fieldBottom >= Math.max(current.height(), height / 2)
                        && fieldBottom <= height) {
                    current.offset(0, Math.round((fieldBottom - current.bottom) * smooth(openingProgress)));
                }
            }
            current.left = Math.round(lerp(origin.left, left, fraction));
            current.right = Math.round(lerp(origin.right, right, fraction));
        }

        ButtonFrame currentFrame() {
            return attached ? new ButtonFrame(new Rect(current), color, button.label(), labelOpacity) : null;
        }

        void waitForEditor() {
            if (attached) card.postDelayed(timeout, 950);
        }

        void finish() {
            if (!attached) return;
            attached = false;
            card.removeCallbacks(timeout);
            card.removeOnAttachStateChangeListener(this);
            card.getOverlay().remove(this);
            if (expandedActions != null) expandedActions.reset();
        }

        @Override public void onViewAttachedToWindow(View view) {}
        @Override public void onViewDetachedFromWindow(View view) { finish(); }
    }

    private static float lerp(float from, float to, float progress) {
        return from + (to - from) * progress;
    }

    private void allowSendTravel() {
        if (sendParent == null || clippingChanged) return;
        sendParent.setClipChildren(false);
        sendParent.setClipToPadding(false);
        clippingChanged = true;
    }

    private static View child(View root, String name) {
        int id = root.getResources().getIdentifier(name, "id", "com.android.systemui");
        return id == 0 ? null : root.findViewById(id);
    }

    private static float phase(float progress, float start, float end) {
        return Math.max(0f, Math.min(1f, (progress - start) / (end - start)));
    }

    private static float smooth(float progress) {
        return progress * progress * (3f - 2f * progress);
    }

    private static class Pill extends Drawable {
        final RectF rect = new RectF();
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final RectF imageBounds = new RectF();
        private Label label;
        int color;
        float labelOpacity;
        private float opacity, fieldAlpha, sendAlpha, sendOffset, sendScale, editorOffset;
        private EditorFrame editor;

        void render(Rect bounds, int color, Label label, float labelOpacity, float opacity) {
            rect.set(bounds);
            render(color, label, labelOpacity, opacity);
        }

        void render(int color, Label label, float labelOpacity, float opacity) {
            this.color = color;
            this.label = label;
            this.labelOpacity = labelOpacity;
            this.opacity = opacity;
        }

        void drawEditor(EditorFrame editor, int height, float fieldAlpha, float sendAlpha, float sendOffset,
                float sendScale) {
            this.editor = editor;
            this.fieldAlpha = fieldAlpha;
            this.sendAlpha = sendAlpha;
            this.sendOffset = sendOffset;
            this.sendScale = sendScale;
            editorOffset = Math.min(0, height - editor.fieldBounds().bottom);
        }

        @Override public void draw(Canvas canvas) {
            float radius = rect.height() * 0.5f;
            paint.setColor(color);
            paint.setAlpha(Math.round(Color.alpha(color) * opacity));
            canvas.drawRoundRect(rect, radius, radius, paint);
            if (label != null && labelOpacity > 0f) {
                int saved = canvas.saveLayerAlpha(rect.left, rect.top, rect.right, rect.bottom,
                        Math.round(labelOpacity * 255f));
                canvas.translate(rect.left + label.x(), rect.top + label.y());
                label.layout().draw(canvas);
                canvas.restoreToCount(saved);
            }
            if (editor == null) return;
            drawImage(canvas, editor.field(), editor.fieldBounds(), fieldAlpha, 0f, 1f);
            if (editor.send() != null)
                drawImage(canvas, editor.send(), editor.sendBounds(), sendAlpha, sendOffset, sendScale);
        }

        private void drawImage(Canvas canvas, Bitmap bitmap, Rect bounds, float alpha, float x, float scale) {
            if (alpha <= 0f) return;
            float centerX = bounds.exactCenterX() + x;
            float centerY = bounds.exactCenterY() + editorOffset;
            float halfWidth = bounds.width() * scale * 0.5f, halfHeight = bounds.height() * scale * 0.5f;
            imageBounds.set(centerX - halfWidth, centerY - halfHeight, centerX + halfWidth, centerY + halfHeight);
            paint.setAlpha(Math.round(alpha * 255f));
            canvas.drawBitmap(bitmap, null, imageBounds, paint);
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }

        @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); }

        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
