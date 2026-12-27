package com.fongmi.android.tv.player.extractor;

import android.net.Uri;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.DecoderMode;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.exoplayer.dash.manifest.SingleSegmentDashManifest;
import androidx.media3.exoplayer.dash.manifest.SingleSegmentDashManifest.Representation;
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.bean.Sub;
import com.fongmi.android.tv.bean.Url;
import com.fongmi.android.tv.bean.Vod;
import com.fongmi.android.tv.exception.ExtractException;
import com.fongmi.android.tv.player.engine.PlayerEngine.Type;
import com.fongmi.android.tv.player.engine.PlayerEngineFactory;
import com.fongmi.android.tv.player.sabr.SabrLoader;
import com.fongmi.android.tv.setting.OutputSetting;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.utils.ResUtil;
import com.github.catvod.runtime.NewPipeRuntime;
import com.github.catvod.runtime.NewPipeRuntime.Audio;
import com.github.catvod.runtime.NewPipeRuntime.AudioRole;
import com.github.catvod.runtime.NewPipeRuntime.Media;
import com.github.catvod.runtime.NewPipeRuntime.Progressive;
import com.github.catvod.runtime.NewPipeRuntime.Sabr;
import com.github.catvod.runtime.NewPipeRuntime.Track;
import com.github.catvod.net.OkHttp;
import com.github.catvod.runtime.NewPipeRuntime.Video;
import com.github.catvod.utils.UriUtil;
import com.google.common.base.Suppliers;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;

public class YouTube implements Source.Extractor {

    private static final Comparator<Video> VIDEO_QUALITY = Comparator.comparingInt(Video::height)
            .thenComparing(video -> YouTubeFormats.hdrLabel(video) != null)
            .thenComparing(Video::framerate, Comparator.nullsFirst(Integer::compareTo))
            .reversed();

    // Whether any resolve in this process produced a SABR source.
    // PO-token minting (homepage + interpreter + WebView BotGuard)
    // otherwise serialises before the first SABR segment; once SABR
    // is known to occur, later fetches prefetch the token in
    // parallel with extraction. Direct-only/live viewing never
    // pays the speculative mint.
    private static volatile boolean sabrSeen;

    @Override
    public boolean match(Uri uri) {
        return isYouTube(uri);
    }

    static boolean isYouTube(Uri uri) {
        String host = UriUtil.host(uri);
        return host.equals("youtube.com") || host.endsWith(".youtube.com") || host.equals("youtu.be") || host.endsWith(".youtu.be");
    }

    @Override
    public String fetch(String url) throws Exception {
        Media info = NewPipeRuntime.get().extract(url);
        Playback playback = resolve(info, false);
        if (playback.sabr() != null || playback.url() == null || playback.url().isEmpty()) throw new ExtractException(ResUtil.getString(R.string.error_play_url));
        warmConnections(info, playback);
        return playback.url();
    }

    @Override
    public String fetch(Result result) throws Exception {
        if (sabrSeen) SabrLoader.prefetchPoToken(videoId(result.getUrl().v()));
        Media info = NewPipeRuntime.get().extract(result.getUrl().v());
        Playback playback = resolve(info, !result.getUrl().isMulti());
        if (playback.sabr() != null) sabrSeen = true;
        warmConnections(info, playback);
        if (playback.url() == null || playback.url().isEmpty()) throw new ExtractException(ResUtil.getString(R.string.error_play_url));
        List<Sub> subtitles = getSubtitles(info);
        Vod vod = convert(info).trans();
        if (playback.qualities() == null) result.setUrl(playback.url());
        result.useYouTubeSource(playback.sabr(), playback.qualities());
        // Label the resolved stream so playback never has to guess
        // (kept from the 5.9.3 custom build): the data: DASH document
        // generated for non-live/SABR streams is opaque, and live
        // manifest URLs are extension-less. Must run after
        // useYouTubeSource, which clears the format. Progressive
        // (direct MP4) URLs are left unlabelled as before.
        String format = playbackFormat(info, playback.url());
        if (format != null) result.setFormat(format);
        result.setYouTubeVideoId(info.id());
        result.setSubs(subtitles);
        result.setList(List.of(vod));
        return playback.url();
    }

    @Nullable
    private static String playbackFormat(Media info, String url) {
        if (url.startsWith("data:")) return MimeTypes.APPLICATION_MPD;
        if (info.live() == null) return null;
        // Path only, never the query: a signed query mentioning
        // ".m3u8" must not relabel a DASH manifest HLS (or vice
        // versa). Cover the googlevideo hls_variant/hls_playlist
        // path spellings as well as /api/manifest/hls and
        // /api/manifest/dash.
        String path = Uri.parse(url).getPath();
        String lower = path == null ? "" : path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".m3u8") || lower.contains(".m3u8/")
                || lower.contains("/manifest/hls") || lower.contains("/hls_variant/")
                || lower.contains("/hls_playlist/")) {
            return MimeTypes.APPLICATION_M3U8;
        }
        if (lower.endsWith(".mpd") || lower.contains(".mpd/")
                || lower.contains("/manifest/dash")) {
            return MimeTypes.APPLICATION_MPD;
        }
        // Unknown live spelling: leave unlabelled instead of
        // guessing DASH -- a wrong MPD label sends playlist text
        // to the XML parser (Manifest Malformed) with no recovery,
        // while the content-type resolver identifies an unlabelled
        // manifest from its head bytes.
        return null;
    }

    /**
     * Warms the player client's pooled connection to the media
     * origin(s) this resolve will play from, while the result
     * travels back through the controller and the player is set up.
     * Extraction talks to youtubei hosts, so without this the first
     * init/index range request also pays DNS + TCP + TLS to a fresh
     * googlevideo host serially. Only the origin root is HEADed
     * (OkHttp.warmPlayerConnection); signed track URLs themselves
     * are never requested here.
     */
    private static void warmConnections(Media info, Playback playback) {
        Set<String> warmed = new HashSet<>();
        if (info.live() != null) warm(warmed, info.live());
        if (info.progressive() != null) warm(warmed, info.progressive().url());
        // Highest video representation is the one forced-highest
        // track selection starts from; first audio is its pair.
        info.videos().stream().max(Comparator.comparingInt(video -> video.height() == null ? 0 : video.height()))
                .ifPresent(video -> warm(warmed, video.track().url()));
        if (!info.audios().isEmpty()) warm(warmed, info.audios().get(0).track().url());
        if (playback.sabr() == null && warmed.isEmpty()) warm(warmed, playback.url());
    }

    private static void warm(Set<String> warmed, @Nullable String url) {
        if (url == null || url.isEmpty() || warmed.size() >= 2) return;
        Uri uri = Uri.parse(url);
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (host == null || !("http".equals(scheme) || "https".equals(scheme))) return;
        int port = uri.getPort() > 0 ? uri.getPort() : "https".equals(scheme) ? 443 : 80;
        if (warmed.add(scheme + "://" + host + ":" + port)) OkHttp.warmPlayerConnection(scheme, host, port);
    }

    @Nullable
    private static String videoId(String url) {
        Uri uri = Uri.parse(url);
        String id = uri.getQueryParameter("v");
        if (id == null) {
            List<String> segments = uri.getPathSegments();
            if (segments.size() == 1 && UriUtil.host(uri).endsWith("youtu.be")) id = segments.get(0);
            else if (segments.size() >= 2 && Set.of("shorts", "live", "embed", "v").contains(segments.get(0))) id = segments.get(1);
        }
        return id != null && id.matches("[A-Za-z0-9_-]{6,20}") ? id : null;
    }

    private Playback resolve(Media info, boolean offerQualities) throws Exception {
        if (info.live() != null) {
            if (info.live().isEmpty()) throw new ExtractException(ResUtil.getString(R.string.error_play_url));
            return new Playback(info.live(), null);
        }
        List<Audio> audio = info.audios();
        List<Video> video = info.videos();
        if (!audio.isEmpty() && !video.isEmpty()) return dashPlayback(info, offerQualities);
        Progressive progressive = info.progressive();
        if (progressive != null) return progressivePlayback(info, progressive, offerQualities);
        SabrSource sabr = getSabr(info, getVideoSupport(info), 0);
        if (sabr != null) return new Playback(getSabrMpd(sabr), sabr);
        if (audio.isEmpty() && video.isEmpty()) throw new ExtractException(ResUtil.getString(R.string.error_play_url));
        return new Playback(getMpd(info, video, audio), null);
    }

    private Playback progressivePlayback(Media info, Progressive progressive, boolean offerQualities) throws Exception {
        String url = progressive.url();
        int height = progressive.height();
        SabrSource sabr = offerQualities && height > 0 ? getSabr(info, getVideoSupport(info), height) : null;
        return sabr == null ? new Playback(url, null) : withSabrQuality(url, formatResolution(progressive.width(), height), sabr);
    }

    private Playback dashPlayback(Media info, boolean offerQualities) throws Exception {
        String url = getMpd(info, info.videos(), info.audios());
        VideoSupport support = offerQualities ? getVideoSupport(info) : null;
        if (support == null) return new Playback(url, null);
        try {
            Video direct = null;
            for (Video video : info.videos()) {
                Integer height = video.height();
                if (height == null || height <= (direct == null ? 0 : direct.height())) continue;
                if (support.test(video)) direct = video;
            }
            int height = direct == null ? 0 : direct.height();
            SabrSource sabr = getSabr(info, support, height);
            if (sabr == null) return new Playback(url, null);
            String label = direct == null ? "DASH" : formatResolution(direct.width(), height) + " DASH";
            return withSabrQuality(url, label, sabr);
        } catch (MediaCodecUtil.DecoderQueryException e) {
            Log.w("TV-Playback", "Unable to compare YouTube SABR with direct DASH", e);
            return new Playback(url, null);
        }
    }

    private String formatResolution(@Nullable Integer width, int height) {
        return width != null && width > 0 ? width + " × " + height : height + "p";
    }

    private Playback withSabrQuality(String url, String label, SabrSource sabr) throws IOException {
        Url qualities = Url.create().add(label, url).add(sabr.video().height() + "p SABR", getSabrMpd(sabr));
        qualities.set(Result.YOUTUBE_SABR_QUALITY);
        return new Playback(qualities.v(), sabr, qualities);
    }

    private String getSabrMpd(SabrSource sabr) throws IOException {
        List<Representation> videos = new ArrayList<>();
        List<Representation> audios = new ArrayList<>();
        for (int i = 0; i < sabr.videos().size(); i++) videos.add(buildVideo(sabr.videos().get(i), sabr.videoUrl(i), i != 0));
        for (int i = 0; i < sabr.audios().size(); i++) audios.add(buildAudio(sabr.audios().get(i), sabr.audioUrl(i)));
        return SingleSegmentDashManifest.writeDataUri(sabr.durationSeconds(), videos, audios).toString();
    }

    private Vod convert(Media info) {
        Vod vod = new Vod();
        vod.setName(info.title());
        vod.setDirector(info.author());
        if (info.description() != null) vod.setContent(info.description());
        if (info.thumbnail() != null) vod.setPic(info.thumbnail());
        return vod;
    }

    @Nullable
    private SabrSource getSabr(Media info, @Nullable VideoSupport support, int directHeight) throws MediaCodecUtil.DecoderQueryException {
        if (support == null) return null;
        SabrSource selected = null;
        for (Sabr sabr : info.streams()) {
            List<Audio> audios = selectAudios(sabr);
            if (audios.isEmpty()) continue;
            List<Video> videos = selectVideos(sabr, support, directHeight);
            if (!videos.isEmpty() && (selected == null || VIDEO_QUALITY.compare(videos.get(0), selected.video()) < 0)) selected = new SabrSource(info.id(), info.duration(), audios, videos, sabr.factory());
        }
        return selected;
    }

    @Nullable
    private VideoSupport getVideoSupport(Media info) {
        if (info.streams().isEmpty()) return null;
        Type type = PlayerEngineFactory.preferredType();
        int engine = type == Type.MPV ? PlayerSetting.ENGINE_MPV : PlayerSetting.ENGINE_EXO;
        DecoderMode mode = PlayerSetting.getDecoderMode(engine, C.TRACK_TYPE_VIDEO);
        var formats = Suppliers.memoize(YouTubeFormats::new);
        return video -> formats.get().supports(video, type, mode);
    }

    private List<Audio> selectAudios(Sabr sabr) {
        boolean preferAac = OutputSetting.isPreferAAC();
        Comparator<Audio> quality = Comparator.comparing(Audio::original).thenComparing(format -> preferAac && isAac(format)).thenComparingInt(format -> format.track().bitrate());
        Map<AudioTrack, Audio> tracks = new LinkedHashMap<>();
        List<Audio> candidates = sabr.audios().stream().filter(this::isSabrAudio).sorted(quality.reversed()).toList();
        for (Audio audio : candidates) tracks.putIfAbsent(new AudioTrack(audio.locale(), audio.role(), audio.channelCount()), audio);
        return List.copyOf(tracks.values());
    }

    private List<Video> selectVideos(Sabr sabr, VideoSupport support, int directHeight) throws MediaCodecUtil.DecoderQueryException {
        List<Video> candidates = sabr.videos().stream().filter(this::isSabrVideo).filter(video -> video.height() > directHeight).sorted(VIDEO_QUALITY).toList();
        List<Video> supported = new ArrayList<>();
        for (Video video : candidates) if (support.test(video)) supported.add(video);
        return supported;
    }

    private boolean isAac(Audio format) {
        return MimeTypes.AUDIO_MP4.equals(format.track().mimeType()) && format.track().codec().startsWith("mp4a.");
    }

    private boolean isSabrAudio(Audio format) {
        if (format.track().codec() == null || format.track().bitrate() == null) return false;
        return isAac(format) || MimeTypes.AUDIO_WEBM.equals(format.track().mimeType()) && "opus".equals(format.track().codec());
    }

    private boolean isSabrVideo(Video format) {
        if (format.track().codec() == null || format.width() == null || format.height() == null || format.track().bitrate() == null) return false;
        String mime = format.track().mimeType();
        if (MimeTypes.VIDEO_MP4.equals(mime)) return format.track().codec().startsWith("avc1.") || format.track().codec().startsWith("av01.");
        return MimeTypes.VIDEO_WEBM.equals(mime) && MimeTypes.VIDEO_VP9.equals(MimeTypes.getMediaMimeType(format.track().codec()));
    }

    private String getMpd(Media info, List<Video> videoFormats, List<Audio> audioFormats) throws IOException {
        Set<Video> preferred = videoFormats.size() > 1 ? new YouTubeFormats().preferred(videoFormats) : Set.of();
        List<Representation> video = videoFormats.stream().map(format -> buildVideo(format, format.track().url(), !preferred.isEmpty() && !preferred.contains(format))).toList();
        List<Representation> audio = audioFormats.stream().map(format -> buildAudio(format, format.track().url())).toList();
        return SingleSegmentDashManifest.writeDataUri(info.duration(), video, audio).toString();
    }

    private Representation buildVideo(Video video, String url, boolean alternate) {
        return buildRepresentation(video.track(), buildVideoFormat(video), url, alternate);
    }

    static Format buildVideoFormat(Video video) {
        Format.Builder format = buildTrackFormat(video.track()).setLabel(YouTubeFormats.hdrLabel(video)).setColorInfo(YouTubeFormats.colorInfo(video));
        if (video.height() != null) format.setHeight(video.height());
        if (video.width() != null) format.setWidth(video.width());
        if (video.framerate() != null) format.setFrameRate(video.framerate());
        return format.build();
    }

    private Representation buildAudio(Audio audio, String url) {
        return buildRepresentation(audio.track(), buildAudioFormat(audio), url, false);
    }

    static Format buildAudioFormat(Audio audio) {
        Track track = audio.track();
        Format.Builder format = buildTrackFormat(track);
        String language = audio.locale() == null ? null : audio.locale().toLanguageTag();
        format.setLanguage(language);
        if (track.id() > 0 && audio.role() != null) {
            String id = track.id() + ":" + (language == null ? C.LANGUAGE_UNDETERMINED : language) + ":" + audio.role().name();
            format.setId(audio.channelCount() == null ? id : id + ":" + audio.channelCount());
        }
        if (audio.sampleRate() != null) format.setSampleRate(audio.sampleRate());
        if (audio.channelCount() != null && audio.channelCount() > 0) format.setChannelCount(audio.channelCount());
        format.setRoleFlags(audioRoleFlags(audio.role()));
        return format.build();
    }

    private static int audioRoleFlags(@Nullable AudioRole role) {
        if (role == null) return 0;
        return switch (role) {
            case ORIGINAL -> C.ROLE_FLAG_MAIN;
            case DUBBED -> C.ROLE_FLAG_DUB;
            case DESCRIPTIVE -> C.ROLE_FLAG_DESCRIBES_VIDEO;
            case SECONDARY -> C.ROLE_FLAG_ALTERNATE;
        };
    }

    private static Format.Builder buildTrackFormat(Track track) {
        Format.Builder format = new Format.Builder().setContainerMimeType(track.mimeType()).setCodecs(track.codec());
        if (track.id() > 0) format.setId(track.id());
        if (track.bitrate() != null) format.setAverageBitrate(track.bitrate());
        return format;
    }

    private Representation buildRepresentation(Track track, Format format, String url, boolean alternate) {
        return new Representation(format, url, track.initStart(), track.initEnd(), track.indexStart(), track.indexEnd(), alternate);
    }

    private List<Sub> getSubtitles(Media info) {
        List<Sub> subtitles = new ArrayList<>();
        for (var item : info.subtitles()) if (MimeTypes.APPLICATION_TTML.equals(item.mimeType()) || MimeTypes.TEXT_VTT.equals(item.mimeType())) subtitles.add(Sub.from(item.label(), item.url(), item.language(), item.mimeType()));
        return subtitles;
    }

    private record Playback(String url, @Nullable SabrSource sabr, @Nullable Url qualities) {
        private Playback(String url, @Nullable SabrSource sabr) {
            this(url, sabr, null);
        }
    }

    private interface VideoSupport {
        boolean test(Video video) throws MediaCodecUtil.DecoderQueryException;
    }

    private record AudioTrack(@Nullable Locale locale, @Nullable AudioRole role, @Nullable Integer channelCount) {}

    public record Parser(String url) implements Callable<List<Episode>> {

        public static boolean match(String url) {
            Uri uri = UriUtil.uri(url);
            String scheme = UriUtil.scheme(uri);
            return ("http".equals(scheme) || "https".equals(scheme)) && isYouTube(uri) && !TextUtils.isEmpty(uri.getQueryParameter("list"));
        }

        public static Parser get(String url) {
            return new Parser(url);
        }

        @Override
        public List<Episode> call() throws Exception {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException();
            List<Episode> episodes = new ArrayList<>();
            for (var item : NewPipeRuntime.get().playlist(url)) episodes.add(Episode.create(item.name(), item.url()));
            if (episodes.isEmpty()) throw new ExtractException(ResUtil.getString(R.string.error_play_url));
            return episodes;
        }
    }
}
