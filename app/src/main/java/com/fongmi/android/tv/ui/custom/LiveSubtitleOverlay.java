package com.fongmi.android.tv.ui.custom;

import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.annotation.Nullable;
import androidx.media3.common.text.Cue;
import androidx.media3.ui.PlayerView;
import androidx.media3.ui.SubtitleView;

import com.fongmi.android.tv.setting.SubtitleSetting;

import java.lang.ref.WeakReference;
import java.util.List;

// Degraded: upstream 5.9.8 delegates to the private
// androidx.media3.ui.SubtitleViewOverlay (and SubtitleView.
// setBottomPosition), neither of which exists in public media3 or
// the shim layer. The manual WeakReference host/captions management
// below is the app-layer equivalent: bind/unbind/show/applyStyle
// keep the upstream semantics, with the captions attached as a plain
// child view and bottom position approximated by padding fraction.
public final class LiveSubtitleOverlay {

    private static final String TAG = "liveSubtitleTranslation";

    private WeakReference<PlayerView> host = new WeakReference<>(null);
    private WeakReference<SubtitleView> captions = new WeakReference<>(null);
    private String text = "";
    private boolean secondary;

    public void bind(@Nullable PlayerView view) {
        PlayerView previous = host.get();
        if (previous == view) return;
        SubtitleView current = captions.get();
        // Degraded: public PlayerView has no add/removeSubtitleView; the
        // overlay is a plain child view, so detach it from its parent.
        if (current != null && current.getParent() instanceof ViewGroup parent) parent.removeView(current);
        captions.clear();
        host = new WeakReference<>(view);
        render();
    }

    public void unbind(PlayerView view) {
        if (host.get() == view) bind(null);
    }

    public void show(String text) {
        show(text, false);
    }

    public void show(String text, boolean secondary) {
        if (this.text.equals(text) && this.secondary == secondary) return;
        this.text = text;
        this.secondary = secondary;
        render();
    }

    public boolean hasText() {
        return !text.isEmpty();
    }

    public void applyStyle() {
        SubtitleView view = captions.get();
        SubtitleSetting.applyStyle(view);
        if (view != null) applyBottomPosition(view, SubtitleSetting.getBottomPosition(secondary));
    }

    private void render() {
        PlayerView view = host.get();
        if (view == null) return;
        SubtitleView current = captions.get();
        if (current == null) {
            if (text.isEmpty()) return;
            current = createCaptions(view);
            captions = new WeakReference<>(current);
        }
        applyBottomPosition(current, SubtitleSetting.getBottomPosition(secondary));
        current.setCues(text.isEmpty() ? List.of() : List.of(new Cue.Builder().setText(text).build()));
    }

    // Degraded: public SubtitleView has no setBottomPosition; approximate
    // the bottom-position fraction with setBottomPaddingFraction (plus the
    // 0.04 base padding SubtitleSetting.applyStyle uses). Positions below
    // the default (negative fraction) or above the top clamp to the edges.
    public static void applyBottomPosition(SubtitleView view, float bottomPosition) {
        // Minimum 0.12 lifts live captions above news tickers/lower-thirds.
        view.setBottomPaddingFraction(Math.max(0.12f, Math.min(1.0f, 0.04f + bottomPosition)));
    }

    private static SubtitleView createCaptions(PlayerView view) {
        SubtitleView captions = new SubtitleView(view.getContext());
        captions.setTag(TAG);
        SubtitleSetting.applyStyle(captions);
        // Degraded: public PlayerView has no addSubtitleView; attach to the
        // overlay frame (falling back to the PlayerView itself) full-size.
        // The live captions therefore sit above video like the built-in
        // subtitle view, but are not managed by PlayerView's own layout.
        FrameLayout overlay = view.getOverlayFrameLayout();
        ViewGroup host = overlay != null ? overlay : view;
        host.addView(captions, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return captions;
    }
}
