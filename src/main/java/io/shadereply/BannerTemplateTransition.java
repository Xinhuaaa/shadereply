package io.shadereply;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.app.Notification;
import android.app.Person;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Outline;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Parcelable;
import android.text.Layout;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.TextDirectionHeuristics;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.style.CharacterStyle;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewParent;
import android.view.animation.PathInterpolator;
import android.widget.ImageView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.WeakHashMap;

final class BannerTemplateTransition extends Drawable implements View.OnAttachStateChangeListener {
    private static final int APP_NAME = NotificationResources.id("app_name_text");
    private static final int MESSAGE_TEXT = NotificationResources.id("text");
    private static final int CONVERSATION_TEXT = NotificationResources.id("conversation_text");
    private static final int HEADER_TEXT_SECONDARY = NotificationResources.id("header_text_secondary");
    private static final int MESSAGING_CONTENT = NotificationResources.id("notification_messaging");
    private static final int MESSAGE_LINE = NotificationResources.id("message_text");
    private static final int MESSAGE_NAME = NotificationResources.id("message_name");
    private static final int MESSAGE_ICON = NotificationResources.id("message_icon");
    private static final int GROUP_MESSAGE_CONTAINER = NotificationResources.id("group_message_container");
    private static final int CONVERSATION_ICON = NotificationResources.id("conversation_icon");
    private static final int LEFT_ICON = NotificationResources.id("left_icon");
    private static final int MAX_SNAPSHOT_PIXELS = 420_000;
    private static final ArgbEvaluator COLORS = new ArgbEvaluator();
    private static final WeakHashMap<View, BannerTemplateTransition> active = new WeakHashMap<>();

    private final View card;
    private final View host;
    private final float density;
    private final Track title, message, groupSender;
    private final Snapshot compactApp, expandedApp, reply;
    private final SenderAvatar messageAvatar;
    private final List<AvatarOutline> avatarOutlines = new ArrayList<>();
    private final List<BannerCollapseContent.Layer> fadingHistory = new ArrayList<>();
    private final Alpha liveActions;
    private final ActionStrip actionStrip;
    private final Rect movingReply;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Rect destination = new Rect();
    private final int[] position = new int[2];
    private ValueAnimator animator;
    private float progress;
    private int height;
    private boolean attached;

    static BannerTemplateTransition create(View card, View compact, View expanded, View replyButton,
            Rect replyBounds, Notification notification, int compactHeight, int expandedHeight,
            View actions, ActionStrip actionStrip, boolean replyMoves) {
        if (!ValueAnimator.areAnimatorsEnabled() || compact == null || expanded == null
                || compactHeight <= 0 || expandedHeight < compactHeight || card.getWidth() <= 0) return null;
        BannerTemplateTransition previous = active.get(card);
        if (previous != null) previous.finish();
        BannerTemplateTransition transition = new BannerTemplateTransition(card, compact, expanded,
                replyButton, replyBounds, notification, compactHeight, expandedHeight, actions, actionStrip, replyMoves);
        return transition.title == null && transition.message == null && transition.reply == null
                && transition.groupSender == null && transition.messageAvatar == null && transition.fadingHistory.isEmpty()
                && actionStrip == null && !replyMoves ? null : transition;
    }

    private BannerTemplateTransition(View card, View compact, View expanded, View replyButton,
            Rect replyBounds, Notification notification, int compactHeight, int expandedHeight,
            View actions, ActionStrip actionStrip, boolean replyMoves) {
        this.card = card;
        host = card.getRootView();
        density = card.getResources().getDisplayMetrics().density;

        Bundle extras = notification.extras;
        Parcelable[] messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES, Parcelable.class);
        Bundle latest = messages != null && messages.length > 0 && messages[messages.length - 1] instanceof Bundle entry
                ? entry : null;
        CharSequence body = latest == null ? null : latest.getCharSequence("text");
        Person sender = latest == null ? null : latest.getParcelable("sender_person", Person.class);

        CharSequence conversation = first(extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE),
                extras.getCharSequence(Notification.EXTRA_TITLE), sender == null ? null : sender.getName());
        TextView compactTitle = headingView(compact, conversation);
        TextView expandedTitle = headingView(expanded, first(text(compactTitle), conversation));
        CharSequence heading = first(text(compactTitle), text(expandedTitle), conversation);
        title = track(heading, compactTitle, expandedTitle, compactHeight, expandedHeight, true);

        View compactMessages = compact.findViewById(MESSAGING_CONTENT);
        TextView summary = findText(compactMessages, null, true);
        if (summary == null) summary = textView(compact, MESSAGE_TEXT);
        if (summary == null && !TextUtils.isEmpty(body)) summary = findText(compact, body, false);
        if (summary == null) summary = textView(compact, CONVERSATION_TEXT);
        if (summary == compactTitle) summary = null;
        View expandedMessages = expanded.findViewById(MESSAGING_CONTENT);
        // Use the last rendered row even when SystemUI has formatted or shortened its text.
        TextView latestRow = findText(expandedMessages, null, true);
        TextView latestLine = latestRow;
        if (latestLine == null) {
            TextView paragraph = textView(expanded, MESSAGE_TEXT);
            if (TextUtils.equals(text(paragraph), body) || TextUtils.equals(text(paragraph), text(summary)))
                latestLine = paragraph;
        }
        CharSequence latestText = first(body, text(latestLine), text(summary), extras.getCharSequence(Notification.EXTRA_TEXT));
        String name = sender == null ? "" : senderName(sender.getName());
        TextView expandedSender = extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION) && !name.isEmpty()
                ? findGroupSender(expandedMessages, latestLine, name) : null;
        Anchor expandedNameAnchor = anchor(expandedSender, expandedHeight);
        if (expandedNameAnchor != null && expandedSender != expandedTitle && !TextUtils.isEmpty(latestText)) {
            TextView compactSender = findGroupSender(compactMessages, summary, name);
            if (compactSender == null) compactSender = findGroupSenderByText(compact, name);
            Anchor senderCompact = anchor(compactSender, compactHeight);
            Anchor messageCompact = anchor(summary, compactHeight);
            CharSequence summaryText = text(summary);
            int prefixEnd = senderPrefixEnd(summaryText, name);
            char colon = prefixEnd > 0 ? summaryText.charAt(prefixStart(summaryText) + name.length())
                    : senderColon(text(compactSender), name);
            if (colon == 0) colon = ':';

            // ColorOS can use either a single formatted summary or two adjacent labels.
            if (senderCompact == null || title != null && senderCompact.baseline <= title.compact.baseline) {
                senderCompact = messageCompact;
                if (senderCompact == null || title != null && senderCompact.baseline <= title.compact.baseline) {
                    float baseline = title == null ? 44f : (title.compact.baseline + title.compact.size * 1.35f) / density;
                    senderCompact = fallback(title == null ? expandedNameAnchor : title.compact,
                            compactHeight, baseline, 14f, false);
                }
            }
            if (messageCompact == null || messageCompact.left <= senderCompact.left
                    || prefixEnd > 0 || Math.abs(messageCompact.baseline - senderCompact.baseline) > senderCompact.size) {
                messageCompact = messageAnchor(senderCompact, expandedSender, name, colon, summary, prefixEnd);
                senderCompact = new Anchor(senderCompact.left, senderCompact.baseline,
                        messageCompact.left - senderCompact.left, senderCompact.size, senderCompact.color);
            }
            groupSender = new Track(name, name, senderCompact, expandedNameAnchor,
                    compactSender, expandedSender, colon, (char) 0);
            Anchor expandedBody = anchor(latestLine, expandedHeight);
            if (expandedBody == null) expandedBody = fallback(messageCompact, expandedHeight, 74f, 14f, false);
            CharSequence compactText = prefixEnd > 0 ? summaryText.subSequence(prefixEnd, summaryText.length()) : latestText;
            message = new Track(latestText, compactText, messageCompact, expandedBody, summary, latestLine,
                    (char) 0, (char) 0);
        } else {
            groupSender = null;
            message = track(latestText, summary, latestLine, compactHeight, expandedHeight, false);
        }

        collectAvatars(compact);
        if (compact != expanded) collectAvatars(expanded);
        messageAvatar = captureMessageAvatar(expandedMessages, latestRow);
        if (messages != null && messages.length > 1) collectOlderHistory(expandedMessages, latestRow);

        TextView compactName = textView(compact, APP_NAME), expandedName = textView(expanded, APP_NAME);
        compactApp = compactName == compactTitle ? null : snapshot(compactName);
        expandedApp = expandedName == expandedTitle ? null : snapshot(expandedName);
        this.actionStrip = actionStrip;
        movingReply = replyMoves ? replyBounds : null;
        liveActions = actionStrip != null ? new Alpha(actions) : replyMoves ? new Alpha(replyButton) : null;
        reply = actionStrip == null && !replyMoves ? Snapshot.capture(replyButton, replyBounds) : null;
    }

    void render(float progress, int height) {
        this.progress = Math.max(0f, Math.min(1f, progress));
        this.height = height;
        if (!attached) {
            if (!card.isAttachedToWindow() || !host.isAttachedToWindow()) return;
            attached = true;
            active.put(card, this);
            setBounds(0, 0, host.getWidth(), host.getHeight());
            card.addOnAttachStateChangeListener(this);
            host.getOverlay().add(this);
        }
        if (title != null) title.hide();
        if (groupSender != null) groupSender.hide();
        if (message != null) message.hide();
        renderHistory(this.progress);
        for (AvatarOutline outline : avatarOutlines) outline.apply();
        if (messageAvatar != null) messageAvatar.render(this.progress);
        hide(compactApp);
        hide(expandedApp);
        hide(reply);
        if (liveActions != null) liveActions.hide();
        invalidateSelf();
    }

    void finishOpening(int expandedHeight) {
        if (!card.isAttachedToWindow()) {
            finish();
            return;
        }
        animator = ValueAnimator.ofFloat(progress, 1f);
        animator.setDuration(210);
        animator.setInterpolator(new PathInterpolator(0.22f, 0.58f, 0.28f, 1f));
        int startHeight = height;
        animator.addUpdateListener(frame -> {
            int boundary = Math.round(lerp(startHeight, expandedHeight, frame.getAnimatedFraction()));
            render((float) frame.getAnimatedValue(), boundary);
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) { finish(); }
        });
        animator.start();
    }

    void finish() {
        if (animator != null) {
            animator.removeAllListeners();
            animator.removeAllUpdateListeners();
            animator.cancel();
            animator = null;
        }
        if (!attached) return;
        attached = false;
        if (active.get(card) == this) active.remove(card);
        host.getOverlay().remove(this);
        card.removeOnAttachStateChangeListener(this);
        if (title != null) title.restore();
        if (groupSender != null) groupSender.restore();
        if (message != null) message.restore();
        restore(compactApp);
        restore(expandedApp);
        restore(reply);
        if (messageAvatar != null) messageAvatar.restore();
        for (AvatarOutline outline : avatarOutlines) outline.restore();
        for (BannerCollapseContent.Layer item : fadingHistory) item.reset();
        if (liveActions != null) liveActions.restore();
    }

    @Override public void draw(Canvas canvas) {
        if (!card.isShown() || card.getRootView() != host) return;
        host.getLocationInWindow(position);
        int hostX = position[0], hostY = position[1];
        card.getLocationInWindow(position);
        int saved = canvas.save();
        canvas.translate(position[0] - hostX, position[1] - hostY);
        canvas.clipRect(0, 0, card.getWidth(), height);

        float leave = smooth(progress / 0.55f);
        float arrive = smooth((progress - 0.54f) / 0.46f);
        if (compactApp != null) drawSnapshot(canvas, compactApp,
                compactApp.bounds.top - 10f * density * leave, 1f - leave);
        if (expandedApp != null) drawSnapshot(canvas, expandedApp,
                expandedApp.bounds.top + 10f * density * (1f - arrive), arrive);
        if (title != null) title.draw(canvas, progress);
        if (groupSender != null) groupSender.draw(canvas, progress);
        if (message != null) {
            // Keep the text beside the name until the baselines have separated.
            float horizontal = progress;
            if (groupSender != null) {
                float gap = message.expanded.baseline - groupSender.expanded.baseline;
                float clearance = Math.max(message.expanded.size, groupSender.expanded.size);
                float start = Math.min(0.75f, clearance / Math.max(1f, gap));
                horizontal = smooth((progress - start) / (1f - start));
            }
            // Keep the latest line independent of template cross-fades and the sender's colon.
            message.draw(canvas, progress, horizontal, message.expanded.color);
        }
        if (messageAvatar != null) messageAvatar.draw(canvas, progress);
        if (actionStrip != null) {
            float opacity = movingReply == null ? 1f - smooth((progress - 0.08f) / 0.37f)
                    : 1f - smooth((progress - 0.12f) / 0.58f);
            int controls = canvas.save();
            if (movingReply != null) canvas.clipOutRect(movingReply);
            drawActions(canvas, opacity);
            canvas.restoreToCount(controls);
        }
        if (reply != null) {
            float visible = 1f - smooth((progress - 0.07f) / 0.27f);
            drawSnapshot(canvas, reply, reply.bounds.top + 4f * density * (1f - visible), visible);
        }
        canvas.restoreToCount(saved);
    }

    private SenderAvatar captureMessageAvatar(View messages, TextView latest) {
        if (messages == null || latest == null) return null;
        for (View row = latest; row != messages && row.getParent() instanceof View parent; row = parent) {
            if (!(row.findViewById(MESSAGE_ICON) instanceof ImageView avatar)
                    || avatar.getVisibility() == View.GONE || avatar.getDrawable() == null) continue;
            Rect frame = bounds(avatar);
            if (frame == null || frame.isEmpty()) return null;
            Track reference = groupSender != null ? groupSender : message;
            float travel = reference == null ? 0f : reference.expanded.baseline - reference.compact.baseline;
            return new SenderAvatar(avatar, frame, Math.max(12f * density, travel));
        }
        return null;
    }

    private void collectAvatars(View view) {
        int id = view.getId();
        if (view instanceof ImageView image && id != 0
                && (id == MESSAGE_ICON || id == CONVERSATION_ICON || id == LEFT_ICON)) {
            avatarOutlines.add(new AvatarOutline(image, image.getOutlineProvider(), image.getClipToOutline()));
        } else if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) collectAvatars(group.getChildAt(i));
        }
    }

    private record AvatarOutline(ImageView view, ViewOutlineProvider original, boolean clipped) {
        private static final ViewOutlineProvider CIRCLE = new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                int size = Math.min(view.getWidth(), view.getHeight());
                int x = (view.getWidth() - size) / 2;
                int y = (view.getHeight() - size) / 2;
                outline.setOval(x, y, x + size, y + size);
            }
        };

        void apply() {
            if (view.getOutlineProvider() != CIRCLE) view.setOutlineProvider(CIRCLE);
            if (!view.getClipToOutline()) view.setClipToOutline(true);
        }

        void restore() {
            if (view.getOutlineProvider() != CIRCLE) return;
            view.setOutlineProvider(original);
            view.setClipToOutline(clipped);
        }
    }

    private static final class SenderAvatar {
        private final Rect frame;
        private final float travel;
        private final Paint circle = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final BannerCollapseContent.Layer source;

        SenderAvatar(ImageView view, Rect frame, float travel) {
            this.frame = frame;
            this.travel = travel;
            source = new BannerCollapseContent.Layer(view);
            Bitmap bitmap = captureBitmap(view, frame);
            if (bitmap != null) {
                circle.setShader(new BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
            }
        }

        void render(float progress) {
            source.reset();
            // Hardware-only drawables can reject software capture. Move the clipped view in that case.
            if (circle.getShader() == null) source.apply(progress, -travel * (1f - progress));
            else source.apply(0f, 0f);
        }

        void draw(Canvas canvas, float progress) {
            if (circle.getShader() == null || progress <= 0f) return;
            circle.setAlpha(Math.round(255f * progress));
            int saved = canvas.save();
            canvas.translate(frame.left, frame.top - travel * (1f - progress));
            canvas.drawCircle(frame.width() * 0.5f, frame.height() * 0.5f,
                    Math.min(frame.width(), frame.height()) * 0.5f, circle);
            canvas.restoreToCount(saved);
        }

        void restore() { source.reset(); }
    }

    private void collectOlderHistory(View messages, TextView latest) {
        if (messages == null || latest == null) return;
        for (View node = latest; node != messages && node.getParent() instanceof ViewGroup parent; node = parent) {
            if (parent != messages && parent.getId() != GROUP_MESSAGE_CONTAINER) continue;
            int index = parent.indexOfChild(node);
            for (int i = 0; i < index; i++) {
                View child = parent.getChildAt(i);
                if (child.getVisibility() != View.GONE) fadingHistory.add(new BannerCollapseContent.Layer(child));
            }
        }
    }

    private void renderHistory(float progress) {
        float fade = smooth((1f - progress) / 0.4f);
        for (BannerCollapseContent.Layer item : fadingHistory) {
            item.reset();
            item.apply(1f - fade, -8f * density * fade);
        }
    }

    private Track track(CharSequence value, TextView compact, TextView expanded, int compactHeight,
            int expandedHeight, boolean heading) {
        if (TextUtils.isEmpty(value)) return null;
        Anchor from = anchor(compact, compactHeight), to = anchor(expanded, expandedHeight);
        float compactSize = heading ? 15f : 14f;
        float compactBaseline = heading ? 25f : 44f;
        if (from == null) from = fallback(to, compactHeight, compactBaseline, compactSize, heading);
        if (to == null) {
            float end = Math.min(expandedHeight - 5f * density, from.baseline + (heading ? 19f : 31f) * density);
            to = fallback(from, expandedHeight, end / density, compactSize - 1f, heading);
        }
        CharSequence collapsed = text(compact);
        if (heading) {
            String name = senderName(value);
            if (name.isEmpty()) return null;
            char compactColon = senderColon(collapsed, name);
            char expandedColon = senderColon(text(expanded), name);
            return new Track(name, name, from, to, compact, expanded, compactColon, expandedColon);
        }
        if (TextUtils.isEmpty(collapsed) || !collapsed.toString().contains(value.toString())) collapsed = value;
        return new Track(value, collapsed, from, to, compact, expanded, (char) 0, (char) 0);
    }

    private Anchor anchor(TextView view, int height) {
        return anchor(card, view, height);
    }

    private static Anchor anchor(View card, TextView view, int height) {
        Rect rect = bounds(card, view);
        if (rect == null || view.getWidth() == 0 || view.getHeight() == 0 || view.getBaseline() < 0) return null;
        float baseline = rect.top + view.getBaseline();
        int left = rect.left + view.getCompoundPaddingLeft();
        int width = Math.min(card.getWidth() - left,
                view.getWidth() - view.getCompoundPaddingLeft() - view.getCompoundPaddingRight());
        if (left < 0 || width <= 0 || baseline <= 0f || baseline >= height) return null;
        return new Anchor(left, baseline, width, view.getTextSize(), view.getCurrentTextColor());
    }

    private static int prefixStart(CharSequence summary) {
        int index = 0;
        while (index < summary.length() && Character.getType(summary.charAt(index)) == Character.FORMAT) index++;
        return index;
    }

    private static int senderPrefixEnd(CharSequence summary, String name) {
        if (summary == null || name.isEmpty()) return -1;
        int start = prefixStart(summary);
        int end = start + name.length();
        if (summary.length() <= end || !TextUtils.regionMatches(summary, start, name, 0, name.length())) return -1;
        char separator = summary.charAt(end);
        if (separator != ':' && separator != '：') return -1;
        while (++end < summary.length() && (Character.isSpaceChar(summary.charAt(end))
                || Character.isWhitespace(summary.charAt(end)) || Character.getType(summary.charAt(end)) == Character.FORMAT)) {}
        return end < summary.length() ? end : -1;
    }

    private static TextView findGroupSender(View messages, TextView latestLine, String name) {
        if (messages == null) return null;
        if (latestLine != null) {
            for (View node = latestLine; node != null && node != messages;
                    node = node.getParent() instanceof View parent ? parent : null) {
                TextView label = textView(node, MESSAGE_NAME);
                if (label != null && name.equals(senderName(text(label)))) return label;
            }
        }
        TextView label = findGroupSenderByText(messages, name);
        return label != null && label.getId() == MESSAGE_NAME ? label : null;
    }

    private static TextView findGroupSenderByText(View node, String name) {
        if (node.getVisibility() == View.GONE) return null;
        if (node instanceof TextView label && label.getId() == MESSAGE_NAME
                && name.equals(senderName(text(label)))) return label;
        if (node instanceof ViewGroup group) {
            for (int i = group.getChildCount() - 1; i >= 0; i--) {
                TextView result = findGroupSenderByText(group.getChildAt(i), name);
                if (result != null) return result;
            }
        }
        return null;
    }

    private Anchor fallback(Anchor other, int height, float baseline, float size, boolean heading) {
        float x = other == null ? Math.min(card.getWidth() * 0.28f, 56f * density) : other.left;
        TypedValue color = new TypedValue();
        card.getContext().getTheme().resolveAttribute(android.R.attr.textColorPrimary, color, true);
        int tint = other != null ? other.color : color.resourceId != 0
                ? card.getContext().getColor(color.resourceId) : color.data;
        if (Color.alpha(tint) == 0) tint = Color.WHITE;
        float baselinePx = Math.min(height - 3f * density, baseline * density);
        return new Anchor(x, Math.max(1f, baselinePx), Math.max(1f, card.getWidth() - x - 14f * density),
                TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, size, card.getResources().getDisplayMetrics()), tint);
    }

    private Anchor messageAnchor(Anchor sender, TextView label, String name, char colon, TextView summary, int prefixEnd) {
        TextPaint paint = new TextPaint(label.getPaint());
        paint.setTextSize(sender.size);
        float offset = paint.measureText(name + colon + " ");
        Layout layout = summary == null ? null : summary.getLayout();
        if (prefixEnd > 0 && layout != null && layout.getLineCount() > 0 && prefixEnd < layout.getLineEnd(0)) {
            float measured = layout.getPrimaryHorizontal(prefixEnd) - layout.getPrimaryHorizontal(0);
            if (measured > 0f) offset = measured;
        }
        float width = Math.max(sender.width, card.getWidth() - sender.left - 16f * density);
        if (prefixEnd > 0) width = sender.width;
        offset = Math.min(offset, width * 0.65f);
        return new Anchor(sender.left + offset, sender.baseline, width - offset, sender.size, sender.color);
    }

    private Rect bounds(View view) {
        return bounds(card, view);
    }

    private static Rect bounds(View card, View view) {
        if (view == null) return null;
        int left = 0, top = 0;
        for (View node = view; node != card; ) {
            left += node.getLeft();
            top += node.getTop();
            ViewParent parent = node.getParent();
            if (!(parent instanceof View parentView)) return null;
            left -= parentView.getScrollX();
            top -= parentView.getScrollY();
            node = parentView;
        }
        return new Rect(left, top, left + view.getWidth(), top + view.getHeight());
    }

    private Snapshot snapshot(View view) {
        return Snapshot.capture(view, bounds(view));
    }

    private void drawActions(Canvas canvas, float opacity) {
        if (opacity <= 0f) return;
        Rect bounds = actionStrip.bounds();
        int y = movingReply == null ? Math.round(bounds.top + 4f * density * (1f - opacity)) : bounds.top;
        int alpha = Math.round(opacity * 255f);
        Bitmap bitmap = actionStrip.bitmap();
        if (bitmap != null) {
            destination.set(bounds.left, y, bounds.right, y + bounds.height());
            paint.setAlpha(alpha);
            canvas.drawBitmap(bitmap, null, destination, paint);
        } else if (liveActions.view != null && liveActions.view.isAttachedToWindow()) {
            // Draw the strip outside its hidden template even when a software snapshot was unavailable.
            int saved = canvas.saveLayerAlpha(bounds.left, y, bounds.right, y + bounds.height(), alpha);
            try {
                canvas.translate(bounds.left, y);
                liveActions.view.draw(canvas);
            } finally {
                canvas.restoreToCount(saved);
            }
        }
    }

    private void drawSnapshot(Canvas canvas, Snapshot value, float y, float opacity) {
        int top = Math.round(y);
        destination.set(value.bounds.left, top, value.bounds.right, top + value.bounds.height());
        paint.setAlpha(Math.round(opacity * 255f));
        canvas.drawBitmap(value.bitmap, null, destination, paint);
    }

    private static TextView headingView(View template, CharSequence expected) {
        TextView title = textView(template, android.R.id.title);
        TextView secondary = textView(template, HEADER_TEXT_SECONDARY);
        TextView conversation = textView(template, CONVERSATION_TEXT);
        String name = senderName(expected);
        if (name.isEmpty()) return title;
        for (TextView label : new TextView[] {title, secondary, conversation}) {
            if (name.equals(senderName(text(label)))) return label;
        }
        TextView match = findHeading(template, name);
        return match == null ? title : match;
    }

    private static TextView findHeading(View view, String name) {
        if (view.getVisibility() == View.GONE) return null;
        int id = view.getId();
        if (view instanceof TextView label && id != APP_NAME && id != MESSAGE_LINE && id != MESSAGE_TEXT
                && name.equals(senderName(text(label)))) return label;
        if (view instanceof ViewGroup group) {
            for (int i = group.getChildCount() - 1; i >= 0; i--) {
                TextView match = findHeading(group.getChildAt(i), name);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static String senderName(CharSequence text) {
        if (text == null) return "";
        String name = text.toString().strip();
        if (name.endsWith(":") || name.endsWith("：")) name = name.substring(0, name.length() - 1).stripTrailing();
        return name;
    }

    private static char senderColon(CharSequence text, String name) {
        if (text == null || !name.equals(senderName(text))) return 0;
        String raw = text.toString().stripTrailing();
        char last = raw.charAt(raw.length() - 1);
        return last == ':' || last == '：' ? last : 0;
    }

    private static TextView textView(View template, int id) {
        return template.findViewById(id) instanceof TextView view && !TextUtils.isEmpty(text(view)) ? view : null;
    }

    private static CharSequence text(TextView view) {
        return view == null || view.getVisibility() == View.GONE ? null : view.getText();
    }

    private static TextView findText(View view, CharSequence value, boolean messageOnly) {
        if (view == null || view.getVisibility() == View.GONE) return null;
        if (view instanceof TextView label && (!messageOnly || view.getId() == MESSAGE_LINE)
                && !TextUtils.isEmpty(text(label)) && (value == null || TextUtils.equals(text(label), value))) return label;
        if (view instanceof ViewGroup group) {
            for (int i = group.getChildCount() - 1; i >= 0; i--) {
                TextView match = findText(group.getChildAt(i), value, messageOnly);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static CharSequence first(CharSequence... values) {
        for (CharSequence value : values) if (!TextUtils.isEmpty(value)) return value;
        return null;
    }

    private static void hide(Snapshot snapshot) {
        if (snapshot != null) snapshot.alpha.hide();
    }

    private static void restore(Snapshot snapshot) {
        if (snapshot != null) snapshot.alpha.restore();
    }

    private static float lerp(float start, float end, float fraction) {
        return start + (end - start) * fraction;
    }

    private static float smooth(float amount) {
        float p = Math.max(0f, Math.min(1f, amount));
        return p * p * (3f - 2f * p);
    }

    private record Anchor(float left, float baseline, float width, float size, int color) {}

    // The shade uses the same text rendering, but its clock and coordinates belong to SystemUI.
    static Track senderTrack(View card, TextView compact, TextView expanded) {
        if (compact == null || expanded == null || compact == expanded) return null;
        CharSequence from = text(compact), to = text(expanded);
        if (TextUtils.isEmpty(from) || TextUtils.isEmpty(to)) return null;
        String name = to.toString().strip();
        if (name.isEmpty()) return null;
        char colon = 0;
        if (!name.equals(from.toString().strip())) {
            colon = senderColon(from, name);
            if (colon == 0) return null;
        }
        Anchor start = anchor(card, compact, card.getHeight());
        Anchor end = anchor(card, expanded, card.getHeight());
        if (start == null || end == null) return null;
        return new Track(name, name, start, end, compact, expanded, colon, (char) 0);
    }

    static final class Track {
        private final CharSequence value, compactValue;
        private final Anchor compact, expanded;
        private final Alpha compactAlpha, expandedAlpha;
        private final TextPaint paint;
        private final int expandedLines;
        private final float baseSize;
        private final ColonFade colon;
        private StaticLayout layout;
        private int layoutWidth, layoutLines;
        private CharSequence layoutValue;

        Track(CharSequence value, CharSequence compactValue, Anchor compact, Anchor expanded,
                TextView compactView, TextView expandedView, char compactColon, char expandedColon) {
            char separator = compactColon != 0 ? compactColon : expandedColon;
            if (separator == 0) {
                colon = null;
                this.value = TextUtils.stringOrSpannedString(value);
                this.compactValue = TextUtils.stringOrSpannedString(compactValue);
            } else {
                colon = new ColonFade(compactColon != 0, expandedColon != 0);
                this.value = senderText(value, separator, expandedColon, colon);
                this.compactValue = senderText(value, separator, compactColon, colon);
            }
            this.compact = compact;
            this.expanded = expanded;
            compactAlpha = new Alpha(compactView);
            expandedAlpha = new Alpha(expandedView == compactView ? null : expandedView);
            TextView style = expandedView == null ? compactView : expandedView;
            paint = style == null ? new TextPaint(Paint.ANTI_ALIAS_FLAG) : new TextPaint(style.getPaint());
            if (style == null) paint.setTypeface(Typeface.DEFAULT);
            baseSize = Math.max(1f, expanded.size);
            paint.setTextSize(baseSize);
            Layout realLayout = expandedView == null ? null : expandedView.getLayout();
            expandedLines = realLayout == null ? 1 : Math.max(1, realLayout.getLineCount());
        }

        void draw(Canvas canvas, float progress) {
            draw(canvas, progress, progress, (int) COLORS.evaluate(progress, compact.color, expanded.color));
        }

        void draw(Canvas canvas, float progress, float horizontal, int color) {
            float x = lerp(compact.left, expanded.left, horizontal);
            float baseline = lerp(compact.baseline, expanded.baseline, progress);
            float scale = Math.max(0.01f, lerp(compact.size, expanded.size, progress) / baseSize);
            int width = Math.max(1, Math.round(lerp(compact.width, expanded.width, horizontal) / scale));
            int lines = progress == 0f ? 1 : expandedLines;
            if (colon != null) {
                colon.opacity = lerp(colon.compact, colon.expanded, smooth(progress / 0.32f));
            }
            CharSequence displayed = progress == 0f ? compactValue : value;
            if (layout == null || width != layoutWidth || lines != layoutLines || displayed != layoutValue) {
                layout = StaticLayout.Builder.obtain(displayed, 0, displayed.length(), paint, width)
                        .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
                        .setIncludePad(false)
                        .setMaxLines(lines)
                        .setEllipsize(TextUtils.TruncateAt.END)
                        .build();
                layoutWidth = width;
                layoutLines = lines;
                layoutValue = displayed;
            }
            paint.setColor(color);
            int saved = canvas.save();
            canvas.translate(x, baseline);
            canvas.scale(scale, scale);
            canvas.translate(0, -layout.getLineBaseline(0));
            int firstBottom = layout.getLineBottom(0);
            canvas.clipRect(0, 0, width, lerp(firstBottom, layout.getHeight(), progress));
            layout.draw(canvas);
            canvas.restoreToCount(saved);
        }

        void hide() {
            compactAlpha.hide();
            expandedAlpha.hide();
        }

        void restore() {
            compactAlpha.restore();
            expandedAlpha.restore();
        }
    }

    private static CharSequence senderText(CharSequence value, char separator, char visible, ColonFade colon) {
        if (visible == 0) return TextUtils.stringOrSpannedString(value);
        SpannableString text = new SpannableString(value.toString() + separator);
        text.setSpan(colon, value.length(), text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return text;
    }

    private static final class ColonFade extends CharacterStyle {
        final float compact, expanded;
        float opacity;

        ColonFade(boolean compact, boolean expanded) {
            this.compact = compact ? 1f : 0f;
            this.expanded = expanded ? 1f : 0f;
        }

        @Override public void updateDrawState(TextPaint paint) {
            paint.setAlpha(Math.round(paint.getAlpha() * opacity));
        }
    }

    private static final class Alpha {
        private final View view;
        private boolean hidden;
        private float previous;

        Alpha(View view) {
            this.view = view;
        }

        void hide() {
            if (view == null) return;
            float alpha = view.getTransitionAlpha();
            if (!hidden || alpha != 0f) previous = alpha;
            view.setTransitionAlpha(0f);
            hidden = true;
        }

        void restore() {
            if (view != null && hidden && view.getTransitionAlpha() == 0f) view.setTransitionAlpha(previous);
            hidden = false;
        }
    }

    record ActionStrip(Bitmap bitmap, Rect bounds) {
        static ActionStrip capture(View view, Rect bounds) {
            Bitmap bitmap = captureBitmap(view, bounds);
            return bitmap == null ? null : new ActionStrip(bitmap, bounds);
        }
    }

    private record Snapshot(Alpha alpha, Bitmap bitmap, Rect bounds) {
        static Snapshot capture(View view, Rect bounds) {
            Bitmap bitmap = captureBitmap(view, bounds);
            return bitmap == null ? null : new Snapshot(new Alpha(view), bitmap, new Rect(bounds));
        }
    }

    static Bitmap captureBitmap(View view, Rect bounds) {
        if (view == null || bounds == null || bounds.isEmpty() || view.getVisibility() == View.GONE
                || (long) bounds.width() * bounds.height() > MAX_SNAPSHOT_PIXELS) return null;
        try {
            Bitmap bitmap = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888);
            view.draw(new Canvas(bitmap));
            return bitmap;
        } catch (RuntimeException unsupported) {
            return null;
        }
    }

    @Override public void onViewAttachedToWindow(View view) {}
    @Override public void onViewDetachedFromWindow(View view) { finish(); }
    @Override public void setAlpha(int alpha) {}
    @Override public void setColorFilter(ColorFilter colorFilter) {}
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
