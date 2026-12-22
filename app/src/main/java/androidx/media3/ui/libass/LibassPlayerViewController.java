package androidx.media3.ui.libass;

import android.graphics.Typeface;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.Nullable;
import androidx.media3.common.Player;
import androidx.media3.common.text.CueGroup;
import androidx.media3.common.text.SubtitleFontFile;
import androidx.media3.common.util.Consumer;
import androidx.media3.exoplayer.libass.LibassPlaybackSession;
import androidx.media3.exoplayer.libass.LibassSubtitleController;
import androidx.media3.exoplayer.text.SecondaryTextOutput;
import androidx.media3.ui.CaptionStyleCompat;
import androidx.media3.ui.PlayerView;
import androidx.media3.ui.SubtitleView;

/**
 * Compatibility shim: binds libass subtitle output to a
 * {@link PlayerView}, degraded for the hybrid build where
 * {@link LibassPlaybackSession#isAvailable()} is always false (no
 * native libass).
 *
 * <p>Downgrade contract: ASS subtitles keep flowing through the
 * public text renderer as plain cues on the PlayerView's own
 * {@link SubtitleView}; this controller must not hide or replace
 * that view. What it still does for real:
 * <ul>
 *   <li>Secondary subtitle: creates an overlay {@link SubtitleView}
 *       on the bound PlayerView, feeds it cue groups from
 *       {@link LibassSubtitleController#getSecondaryTextOutput()},
 *       and lets the app style it via
 *       {@link #setSecondarySubtitleViewConfigurator}.</li>
 *   <li>Style override: applies the forced
 *       {@link CaptionStyleCompat} (with the external font's
 *       typeface when loadable) to the primary subtitle view and
 *       disables embedded ASS styles while forced, mirroring the
 *       app's own applyStyle behaviour.</li>
 *   <li>Output visibility: primary/secondary subtitle views are
 *       shown/hidden as requested.</li>
 * </ul>
 * Lost versus the private variant: styled/positioned/karaoke ASS
 * bitmap rendering and per-face font selection inside a TTC
 * ({@link Typeface#createFromFile} picks the first face;
 * {@code faceIndex} is ignored).
 *
 * <p>待 Actions 驗證: {@code setSecondarySubtitleViewConfigurator}
 * parameter type is assumed media3 {@link Consumer} (the method
 * reference also fits {@code java.util.function.Consumer});
 * {@code PlayerView.getSubtitleView()} and
 * {@code SubtitleView.setCues(List<Cue>)} is the public media3 API
 * (CueGroup is unwrapped to cueGroup.cues; presentation time is
 * dropped, which only affects cue timing metadata, not display).
 */
public final class LibassPlayerViewController implements AutoCloseable {

    private final Player player;
    private final LibassPlaybackSession session;
    private final LibassSubtitleController subtitleController;
    private final Consumer<CueGroup> secondaryCueListener = this::onSecondaryCues;

    @Nullable
    private PlayerView playerView;
    @Nullable
    private SubtitleView secondarySubtitleView;
    @Nullable
    private CaptionStyleCompat styleOverride;
    @Nullable
    private String fontFamilyName;
    @Nullable
    private SubtitleFontFile subtitleFontFile;
    @Nullable
    private Consumer<SubtitleView> secondarySubtitleViewConfigurator;
    private boolean primaryVisible = true;
    private boolean secondaryVisible = true;
    private boolean closed;

    public LibassPlayerViewController(Player player, LibassPlaybackSession session,
                                      LibassSubtitleController subtitleController) {
        this.player = player;
        this.session = session;
        this.subtitleController = subtitleController;
    }

    /** Always false in the hybrid build: no native libass is bundled. */
    public boolean isAvailable() {
        return session.isAvailable();
    }

    /**
     * Attaches the secondary subtitle overlay to {@code playerView}
     * (or detaches when null / rebinding to another view) and
     * reapplies style and visibility.
     */
    public void bind(@Nullable PlayerView playerView) {
        if (closed) return;
        if (this.playerView == playerView && secondarySubtitleView != null) {
            applyAll();
            return;
        }
        detachSecondaryView();
        this.playerView = playerView;
        if (playerView == null) return;
        SubtitleView secondary = new SubtitleView(playerView.getContext());
        secondary.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        playerView.addView(secondary);
        secondarySubtitleView = secondary;
        SecondaryTextOutput output = subtitleController.getSecondaryTextOutput();
        output.addListener(secondaryCueListener);
        onSecondaryCues(output.getCurrentCues());
        applyAll();
    }

    /**
     * Forced subtitle style for the primary view, or null to let
     * embedded styles through. {@code fontFamilyName} /
     * {@code subtitleFontFile} identify the external font to use
     * with the forced style.
     */
    public void setStyleOverride(@Nullable CaptionStyleCompat style,
                                 @Nullable String fontFamilyName,
                                 @Nullable SubtitleFontFile subtitleFontFile) {
        this.styleOverride = style;
        this.fontFamilyName = fontFamilyName;
        this.subtitleFontFile = subtitleFontFile;
        applyStyleOverride();
    }

    /** App hook to style/position the secondary subtitle view. */
    public void setSecondarySubtitleViewConfigurator(
            @Nullable Consumer<SubtitleView> configurator) {
        this.secondarySubtitleViewConfigurator = configurator;
        applySecondaryConfigurator();
    }

    public void setSubtitleOutputVisibility(boolean primaryVisible, boolean secondaryVisible) {
        this.primaryVisible = primaryVisible;
        this.secondaryVisible = secondaryVisible;
        applyVisibility();
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        detachSecondaryView();
        playerView = null;
    }

    private void detachSecondaryView() {
        subtitleController.getSecondaryTextOutput().removeListener(secondaryCueListener);
        if (secondarySubtitleView != null) {
            ViewGroup parent = (ViewGroup) secondarySubtitleView.getParent();
            if (parent != null) parent.removeView(secondarySubtitleView);
            secondarySubtitleView.setCues(java.util.List.of());
            secondarySubtitleView = null;
        }
    }

    private void onSecondaryCues(CueGroup cueGroup) {
        SubtitleView secondary = secondarySubtitleView;
        if (secondary == null) return;
        secondary.setCues(cueGroup == null ? java.util.List.of() : cueGroup.cues);
    }

    private void applyAll() {
        applyStyleOverride();
        applySecondaryConfigurator();
        applyVisibility();
    }

    private void applyStyleOverride() {
        PlayerView view = playerView;
        if (view == null) return;
        SubtitleView primary = view.getSubtitleView();
        if (primary == null) return;
        if (styleOverride == null) {
            // Not forced: embedded ASS styles may apply again. The
            // app reapplies its own base style separately, so the
            // current style is left untouched here.
            primary.setApplyEmbeddedStyles(true);
            return;
        }
        primary.setStyle(withTypeface(styleOverride, resolveTypeface()));
        primary.setApplyEmbeddedStyles(false);
    }

    @Nullable
    private Typeface resolveTypeface() {
        if (subtitleFontFile != null && subtitleFontFile.file != null
                && subtitleFontFile.file.isFile()) {
            try {
                // faceIndex inside a TTC is not honoured by
                // createFromFile; first face wins (degraded).
                return Typeface.createFromFile(subtitleFontFile.file);
            } catch (RuntimeException ignored) {
                // Fall through to the family name below.
            }
        }
        if (fontFamilyName != null && !fontFamilyName.isEmpty()) {
            return Typeface.create(fontFamilyName, Typeface.NORMAL);
        }
        return null;
    }

    private static CaptionStyleCompat withTypeface(CaptionStyleCompat style,
                                                   @Nullable Typeface typeface) {
        if (typeface == null || style.typeface == typeface) return style;
        // Public CaptionStyleCompat has only the 6-arg constructor and
        // no edgeWidth/shadowOffset fields: when the typeface is swapped
        // here, any private-variant edge width / shadow offset is lost
        // and the platform defaults apply (degraded, style colours and
        // edge type are preserved).
        return new CaptionStyleCompat(style.foregroundColor, style.backgroundColor,
                style.windowColor, style.edgeType, style.edgeColor, typeface);
    }

    private void applySecondaryConfigurator() {
        if (secondarySubtitleView != null && secondarySubtitleViewConfigurator != null) {
            secondarySubtitleViewConfigurator.accept(secondarySubtitleView);
        }
    }

    private void applyVisibility() {
        PlayerView view = playerView;
        if (view != null && view.getSubtitleView() != null) {
            view.getSubtitleView().setVisibility(primaryVisible ? View.VISIBLE : View.GONE);
        }
        if (secondarySubtitleView != null) {
            secondarySubtitleView.setVisibility(secondaryVisible ? View.VISIBLE : View.GONE);
        }
    }
}
