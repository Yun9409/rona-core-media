package com.korastudio.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.util.VLCVideoLayout;

/**
 * Shared LibVLC Playback Session & Background Foreground Service (`mediaPlayback`)
 * for voice packs, audio albums, and background-enabled video playback with top notification controls.
 */
public class KoraMediaPlaybackService extends Service {
    public static final String ACTION_REFRESH_NOTIFICATION = "com.korastudio.app.MEDIA_REFRESH_NOTIF";
    public static final String ACTION_TOGGLE_PLAY = "com.korastudio.app.MEDIA_TOGGLE_PLAY";
    public static final String ACTION_PREV_OR_REW = "com.korastudio.app.MEDIA_PREV_OR_REW";
    public static final String ACTION_NEXT_OR_FWD = "com.korastudio.app.MEDIA_NEXT_OR_FWD";
    public static final String ACTION_STOP_CLOSE = "com.korastudio.app.MEDIA_STOP_CLOSE";

    private static final String CHANNEL_ID = "rona_media_playback";
    private static final int NOTIFICATION_ID = 10488;

    public static final class QueueTrack {
        public final String itemId;
        public final int trackIndex;
        public final String title;
        public final String packTitle;
        public final File file;
        public final boolean isAudio;
        public final long initialResumeMs;
        public final List<File> externalSubtitles;

        public QueueTrack(
            String itemId,
            int trackIndex,
            String title,
            String packTitle,
            File file,
            boolean isAudio,
            long initialResumeMs
        ) {
            this(itemId, trackIndex, title, packTitle, file, isAudio, initialResumeMs, Collections.<File>emptyList());
        }

        public QueueTrack(
            String itemId,
            int trackIndex,
            String title,
            String packTitle,
            File file,
            boolean isAudio,
            long initialResumeMs,
            List<File> externalSubtitles
        ) {
            this.itemId = itemId;
            this.trackIndex = trackIndex;
            this.title = title;
            this.packTitle = packTitle;
            this.file = file;
            this.isAudio = isAudio;
            this.initialResumeMs = initialResumeMs;
            this.externalSubtitles = externalSubtitles != null
                ? new ArrayList<>(externalSubtitles)
                : Collections.<File>emptyList();
        }
    }

    public interface SessionObserver {
        void onTrackChanged(QueueTrack track, int index, int total);
        void onPlaybackEvent(int eventType);
        void onCodecError(QueueTrack track);
        void onSubtitleStatus(String statusText, boolean busy, boolean error);
        void onSubtitleCueChanged();
        void onSessionStopped();
    }

    // ==================== Process-wide Shared LibVLC Session ====================

    private static final Object SESSION_LOCK = new Object();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<SessionObserver> OBSERVERS = new CopyOnWriteArrayList<>();

    private static LibVLC sLibVlc = null;
    private static MediaPlayer sMediaPlayer = null;
    private static KoraMediaSubtitleEngine sSubtitleEngine = null;
    private static volatile File sActiveStaticSrtFile = null;
    private static volatile List<KoraMediaSubtitleEngine.SrtCue> sActiveStaticSrtCues = new ArrayList<>();
    private static volatile boolean sStaticSrtDisplayEnabled = true;
    private static volatile boolean sDesiredKoSubtitle = false;
    private static final List<QueueTrack> sQueue = new ArrayList<>();
    private static int sCurrentIndex = 0;
    private static boolean sBackgroundPlayEnabled = false;
    private static volatile boolean sServiceRunning = false;
    private static volatile KoraMediaPlaybackService sActiveService = null;
    private static volatile boolean sNativeLibsVerified = false;
    private static float sUserPlaybackRate = 1.0f;
    private static long sPendingSeekAfterStartMs = -1L;
    private static Context sAppCtx = null;

    private static void ensureNativeVlcLibrariesLoaded() {
        if (sNativeLibsVerified) return;
        try {
            System.loadLibrary("c++_shared");
        } catch (Throwable ignored) {}
        // Pre-verify before LibVLC.loadLibraries() so a link failure throws to our catch block
        // instead of triggering LibVLC's internal System.exit(1).
        System.loadLibrary("vlc");
        System.loadLibrary("vlcjni");
        sNativeLibsVerified = true;
    }

    public static void addObserver(SessionObserver obs) {
        if (obs != null && !OBSERVERS.contains(obs)) {
            OBSERVERS.add(obs);
        }
    }

    public static void removeObserver(SessionObserver obs) {
        if (obs != null) {
            OBSERVERS.remove(obs);
        }
    }

    public static synchronized MediaPlayer ensureEngineInitialized(Context ctx) {
        synchronized (SESSION_LOCK) {
            sAppCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
            KoraMediaVaultManager.ensureSubtitleBridgeRegistered();
            ensureNativeVlcLibrariesLoaded();
            if (sLibVlc == null || sLibVlc.isReleased()) {
                // MUST be a mutable ArrayList: org.videolan.libvlc.LibVLC.<init>(Context, List)
                // mutates the passed list via options.add("--aout=...") and "--android-display-chroma".
                List<String> vlcArgs = new ArrayList<>(Arrays.asList(
                    "--file-caching=1500",
                    "--network-caching=1500",
                    "--no-drop-late-frames",
                    "--no-skip-frames",
                    "--subsdec-encoding=UTF-8"
                ));
                sLibVlc = new LibVLC(sAppCtx, vlcArgs);
            }
            if (sMediaPlayer == null || sMediaPlayer.isReleased()) {
                sMediaPlayer = new MediaPlayer(sLibVlc);
                sMediaPlayer.setEventListener(event -> {
                    if (event == null) return;
                    switch (event.type) {
                        case MediaPlayer.Event.Playing: {
                            long pending = sPendingSeekAfterStartMs;
                            if (pending > 500L && sMediaPlayer != null && !sMediaPlayer.isReleased()) {
                                sPendingSeekAfterStartMs = -1L;
                                sMediaPlayer.setTime(pending, false);
                            }
                            if (sSubtitleEngine != null && sMediaPlayer != null && !sMediaPlayer.isReleased()) {
                                sSubtitleEngine.updateDurationMs(sMediaPlayer.getLength());
                            }
                            refreshServiceNotificationIfActive();
                            break;
                        }
                        case MediaPlayer.Event.Paused:
                        case MediaPlayer.Event.Stopped:
                            saveCurrentProgressBestEffort();
                            refreshServiceNotificationIfActive();
                            break;
                        case MediaPlayer.Event.TimeChanged: {
                            long pos = event.getTimeChanged();
                            if (sSubtitleEngine != null) {
                                sSubtitleEngine.updatePlaybackPosition(pos);
                            }
                            break;
                        }
                        case MediaPlayer.Event.EndReached:
                            MAIN_HANDLER.post(KoraMediaPlaybackService::handleTrackEnded);
                            break;
                        case MediaPlayer.Event.EncounteredError: {
                            QueueTrack cur = getCurrentTrack();
                            for (SessionObserver o : OBSERVERS) {
                                o.onCodecError(cur);
                            }
                            break;
                        }
                        default:
                            break;
                    }
                    for (SessionObserver o : OBSERVERS) {
                        o.onPlaybackEvent(event.type);
                    }
                });
            }
            if (sSubtitleEngine == null) {
                sSubtitleEngine = new KoraMediaSubtitleEngine(sAppCtx, new KoraMediaSubtitleEngine.Listener() {
                    @Override
                    public void onStatusChanged(String statusText, boolean busy, boolean error) {
                        MAIN_HANDLER.post(() -> {
                            for (SessionObserver o : OBSERVERS) {
                                o.onSubtitleStatus(statusText, busy, error);
                            }
                        });
                    }

                    @Override
                    public void onCueUpdated() {
                        MAIN_HANDLER.post(() -> {
                            for (SessionObserver o : OBSERVERS) {
                                o.onSubtitleCueChanged();
                            }
                        });
                    }
                });
            }
            return sMediaPlayer;
        }
    }

    public static KoraMediaSubtitleEngine getSubtitleEngine() {
        return sSubtitleEngine;
    }

    public static boolean hasActiveStaticSrt() {
        return sActiveStaticSrtFile != null && !sActiveStaticSrtCues.isEmpty();
    }

    public static String getActiveStaticSrtName() {
        File f = sActiveStaticSrtFile;
        return f != null ? f.getName() : "";
    }

    public static boolean isEffectiveSubtitleEnabled() {
        if (hasActiveStaticSrt()) {
            return sStaticSrtDisplayEnabled;
        }
        return sSubtitleEngine != null && sSubtitleEngine.isEnabled();
    }

    public static boolean toggleSubtitles() {
        if (hasActiveStaticSrt()) {
            sStaticSrtDisplayEnabled = !sStaticSrtDisplayEnabled;
            if (sSubtitleEngine != null) {
                sSubtitleEngine.setEnabled(false);
            }
            return sStaticSrtDisplayEnabled;
        }
        sDesiredKoSubtitle = !sDesiredKoSubtitle;
        if (sSubtitleEngine != null) {
            sSubtitleEngine.setEnabled(sDesiredKoSubtitle);
        }
        return sDesiredKoSubtitle;
    }

    public static String findActiveSubtitleTextAt(long positionMs) {
        if (hasActiveStaticSrt()) {
            if (!sStaticSrtDisplayEnabled) return "";
            List<KoraMediaSubtitleEngine.SrtCue> cues = sActiveStaticSrtCues;
            for (int i = 0; i < cues.size(); i++) {
                KoraMediaSubtitleEngine.SrtCue cue = cues.get(i);
                if (positionMs >= cue.startMs && positionMs <= cue.endMs + 180L) {
                    return cue.text;
                }
            }
            return "";
        }
        if (sSubtitleEngine != null && sSubtitleEngine.isEnabled()) {
            return sSubtitleEngine.findSubtitleTextAt(positionMs);
        }
        return "";
    }

    private static File findExistingSrtForTrack(QueueTrack track) {
        if (track == null || track.file == null) return null;
        File koSrt = KoraMediaVaultManager.getKoSrtFileForMedia(track.file);
        if (koSrt != null && koSrt.isFile() && koSrt.length() > 0L) {
            return koSrt;
        }
        File parent = track.file.getParentFile();
        if (parent != null) {
            String base = KoraMediaVaultManager.stripExtension(track.file.getName());
            File sameBaseSrt = new File(parent, base + ".srt");
            if (sameBaseSrt.isFile() && sameBaseSrt.length() > 0L) {
                return sameBaseSrt;
            }
        }
        if (track.externalSubtitles != null && !track.externalSubtitles.isEmpty()) {
            File firstSrt = null;
            for (int i = 0; i < track.externalSubtitles.size(); i++) {
                File sub = track.externalSubtitles.get(i);
                if (sub == null || !sub.isFile() || sub.length() <= 0L) continue;
                String lower = sub.getName().toLowerCase(java.util.Locale.ROOT);
                if (!lower.endsWith(".srt")) continue;
                if (lower.endsWith(".ko.srt") || lower.endsWith(".kor.srt") || lower.endsWith(".kr.srt")) {
                    return sub;
                }
                if (firstSrt == null) {
                    firstSrt = sub;
                }
            }
            if (firstSrt != null) return firstSrt;
        }
        return null;
    }

    private static boolean isSameCanonicalFile(File a, File b) {
        if (a == null || b == null) return false;
        try {
            return a.getCanonicalPath().equals(b.getCanonicalPath());
        } catch (Throwable ignored) {
            return a.getAbsolutePath().equals(b.getAbsolutePath());
        }
    }

    public static MediaPlayer getMediaPlayer() {
        return sMediaPlayer;
    }

    public static boolean isBackgroundPlayEnabled() {
        return sBackgroundPlayEnabled;
    }

    public static void setBackgroundPlayEnabled(Context ctx, boolean enabled) {
        sBackgroundPlayEnabled = enabled;
        if (enabled) {
            startOrRefreshForegroundService(ctx);
        } else if (sServiceRunning && OBSERVERS.isEmpty()) {
            stopSessionCompletely(ctx);
        } else if (sServiceRunning && ctx != null) {
            ctx.stopService(new Intent(ctx, KoraMediaPlaybackService.class));
        }
    }

    public static float getUserPlaybackRate() {
        return sUserPlaybackRate;
    }

    public static void setUserPlaybackRate(float rate) {
        sUserPlaybackRate = Math.max(0.25f, Math.min(4.0f, rate));
        if (sMediaPlayer != null && !sMediaPlayer.isReleased()) {
            sMediaPlayer.setRate(sUserPlaybackRate);
        }
    }

    public static List<QueueTrack> getQueueSnapshot() {
        synchronized (SESSION_LOCK) {
            return new ArrayList<>(sQueue);
        }
    }

    public static int getCurrentIndex() {
        synchronized (SESSION_LOCK) {
            return sCurrentIndex;
        }
    }

    public static QueueTrack getCurrentTrack() {
        synchronized (SESSION_LOCK) {
            if (sCurrentIndex >= 0 && sCurrentIndex < sQueue.size()) {
                return sQueue.get(sCurrentIndex);
            }
            return null;
        }
    }

    public static void startQueue(
        Context ctx,
        List<QueueTrack> tracks,
        int startIndex,
        long overrideStartPosMs,
        boolean backgroundPlay,
        boolean enableKoSubtitle
    ) {
        startQueue(ctx, tracks, startIndex, overrideStartPosMs, backgroundPlay, enableKoSubtitle, null);
    }

    public static void startQueue(
        Context ctx,
        List<QueueTrack> tracks,
        int startIndex,
        long overrideStartPosMs,
        boolean backgroundPlay,
        boolean enableKoSubtitle,
        VLCVideoLayout initialVideoLayout
    ) {
        if (tracks == null || tracks.isEmpty()) return;
        ensureEngineInitialized(ctx);
        synchronized (SESSION_LOCK) {
            saveCurrentProgressBestEffort();
            sQueue.clear();
            sQueue.addAll(tracks);
            sCurrentIndex = (startIndex >= 0 && startIndex < sQueue.size()) ? startIndex : 0;
            sBackgroundPlayEnabled = backgroundPlay;
        }
        if (initialVideoLayout != null) {
            attachVideoSurface(initialVideoLayout);
        }
        sDesiredKoSubtitle = enableKoSubtitle;
        sStaticSrtDisplayEnabled = true;
        playTrackAtIndex(ctx, sCurrentIndex, overrideStartPosMs);
        if (sBackgroundPlayEnabled) {
            startOrRefreshForegroundService(ctx);
        }
    }

    public static void playTrackAtIndex(Context ctx, int index, long overrideStartPosMs) {
        ensureEngineInitialized(ctx);
        QueueTrack target;
        int total;
        synchronized (SESSION_LOCK) {
            if (index < 0 || index >= sQueue.size()) return;
            saveCurrentProgressBestEffort();
            sCurrentIndex = index;
            target = sQueue.get(index);
            total = sQueue.size();
        }
        if (target == null || target.file == null || !target.file.isFile()) return;

        long resumeMs = overrideStartPosMs >= 0L ? overrideStartPosMs : target.initialResumeMs;
        sPendingSeekAfterStartMs = resumeMs > 1000L ? resumeMs : -1L;

        try {
            File existingSrt = findExistingSrtForTrack(target);
            List<KoraMediaSubtitleEngine.SrtCue> parsedStaticCues = new ArrayList<>();
            if (existingSrt != null) {
                try {
                    String rawSrt = KoraMediaVaultManager.readUtf8File(existingSrt);
                    parsedStaticCues = KoraMediaSubtitleEngine.parseSrtText(rawSrt);
                } catch (Throwable ignored) {
                    parsedStaticCues = new ArrayList<>();
                }
            }
            final boolean useStaticSrt = existingSrt != null && !parsedStaticCues.isEmpty();
            if (useStaticSrt) {
                sActiveStaticSrtFile = existingSrt;
                sActiveStaticSrtCues = parsedStaticCues;
                sStaticSrtDisplayEnabled = true;
            } else {
                sActiveStaticSrtFile = null;
                sActiveStaticSrtCues = new ArrayList<>();
            }

            // Use filesystem path constructor (libvlc_media_new_path) so '#' / '?' / '%' / brackets
            // and recovered CP949/Shift-JIS UTF-8 characters are converted safely in native vlc_path2uri.
            Media media = new Media(sLibVlc, target.file.getAbsolutePath());
            media.setHWDecoderEnabled(true, false);
            if (target.externalSubtitles != null && !target.externalSubtitles.isEmpty()) {
                for (int si = 0; si < target.externalSubtitles.size(); si++) {
                    File subFile = target.externalSubtitles.get(si);
                    if (subFile != null && subFile.isFile() && subFile.length() > 0L) {
                        if (useStaticSrt && isSameCanonicalFile(subFile, existingSrt)) {
                            continue;
                        }
                        try {
                            media.addSlave(new Media.Slave(
                                Media.Slave.Type.Subtitle,
                                si == 0 ? 4 : 2,
                                Uri.fromFile(subFile).toString()
                            ));
                        } catch (Throwable ignored) {}
                    }
                }
            }
            sMediaPlayer.setMedia(media);
            media.release();

            if (sSubtitleEngine != null) {
                if (useStaticSrt) {
                    // Existing .srt found: display immediately without audio extraction, ASR, or auto-translation.
                    sSubtitleEngine.setEnabled(false);
                    final String statusMsg = "기존 SRT 자막 사용: " + existingSrt.getName();
                    MAIN_HANDLER.post(() -> {
                        for (SessionObserver o : OBSERVERS) {
                            o.onSubtitleStatus(statusMsg, false, false);
                            o.onSubtitleCueChanged();
                        }
                    });
                } else {
                    sSubtitleEngine.setEnabled(sDesiredKoSubtitle);
                    sSubtitleEngine.bindMediaFile(target.file, 0L);
                    if (resumeMs > 0L) {
                        sSubtitleEngine.notifySeek(resumeMs);
                    }
                }
            }

            sMediaPlayer.play();
            sMediaPlayer.setRate(sUserPlaybackRate);
        } catch (Throwable playErr) {
            for (SessionObserver o : OBSERVERS) {
                o.onCodecError(target);
            }
            return;
        }

        for (SessionObserver o : OBSERVERS) {
            o.onTrackChanged(target, index, total);
        }
        refreshServiceNotificationIfActive();
    }

    public static boolean areVideoViewsAttached() {
        synchronized (SESSION_LOCK) {
            if (sMediaPlayer == null || sMediaPlayer.isReleased()) return false;
            try {
                return sMediaPlayer.getVLCVout().areViewsAttached();
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    public static void attachVideoSurface(VLCVideoLayout videoLayout) {
        synchronized (SESSION_LOCK) {
            if (sMediaPlayer == null || sMediaPlayer.isReleased() || videoLayout == null) return;
            try {
                sMediaPlayer.detachViews();
            } catch (Throwable ignored) {}
            sMediaPlayer.attachViews(videoLayout, null, true, false);
            sMediaPlayer.setVideoTrackEnabled(true);
        }
    }

    public static void detachVideoSurfaceForBackground(boolean keepPlayingInBackground) {
        synchronized (SESSION_LOCK) {
            if (sMediaPlayer == null || sMediaPlayer.isReleased()) return;
            saveCurrentProgressBestEffort();
            if (keepPlayingInBackground) {
                try {
                    sMediaPlayer.setVideoTrackEnabled(false);
                } catch (Throwable ignored) {}
            } else {
                if (sMediaPlayer.isPlaying()) {
                    sMediaPlayer.pause();
                }
            }
            try {
                sMediaPlayer.detachViews();
            } catch (Throwable ignored) {}
        }
        refreshServiceNotificationIfActive();
    }

    public static void seekTo(long targetMs, boolean fast) {
        if (sMediaPlayer == null || sMediaPlayer.isReleased()) return;
        long len = sMediaPlayer.getLength();
        long clamped = Math.max(0L, len > 0L ? Math.min(len - 200L, targetMs) : targetMs);
        sMediaPlayer.setTime(clamped, fast);
        if (!fast && sSubtitleEngine != null) {
            sSubtitleEngine.notifySeek(clamped);
        }
        refreshServiceNotificationIfActive();
    }

    public static void seekDelta(long deltaMs) {
        if (sMediaPlayer == null || sMediaPlayer.isReleased()) return;
        long cur = Math.max(0L, sMediaPlayer.getTime());
        seekTo(cur + deltaMs, false);
    }

    public static void togglePlayPause() {
        if (sMediaPlayer == null || sMediaPlayer.isReleased()) return;
        if (sMediaPlayer.isPlaying()) {
            sMediaPlayer.pause();
        } else {
            sMediaPlayer.play();
            sMediaPlayer.setRate(sUserPlaybackRate);
        }
        refreshServiceNotificationIfActive();
    }

    public static void playNext(Context ctx) {
        int next;
        int size;
        synchronized (SESSION_LOCK) {
            size = sQueue.size();
            next = sCurrentIndex + 1;
        }
        if (size > 1 && next < size) {
            playTrackAtIndex(ctx != null ? ctx : sAppCtx, next, 0L);
        } else {
            seekDelta(10_000L);
        }
    }

    public static void playPreviousOrRewind(Context ctx) {
        if (sMediaPlayer != null && !sMediaPlayer.isReleased() && sMediaPlayer.getTime() > 4000L && sQueue.size() > 1) {
            seekTo(0L, false);
            return;
        }
        int prev;
        int size;
        synchronized (SESSION_LOCK) {
            size = sQueue.size();
            prev = sCurrentIndex - 1;
        }
        if (size > 1 && prev >= 0) {
            playTrackAtIndex(ctx != null ? ctx : sAppCtx, prev, 0L);
        } else {
            seekDelta(-10_000L);
        }
    }

    private static void handleTrackEnded() {
        QueueTrack cur = getCurrentTrack();
        if (cur != null && sAppCtx != null) {
            KoraMediaVaultManager.updateResumeProgress(sAppCtx, cur.itemId, cur.trackIndex, 0L);
        }
        int nextIdx;
        int total;
        synchronized (SESSION_LOCK) {
            total = sQueue.size();
            nextIdx = sCurrentIndex + 1;
        }
        if (nextIdx < total && sAppCtx != null) {
            playTrackAtIndex(sAppCtx, nextIdx, 0L);
        } else {
            refreshServiceNotificationIfActive();
        }
    }

    public static void saveCurrentProgressBestEffort() {
        if (sAppCtx == null || sMediaPlayer == null || sMediaPlayer.isReleased()) return;
        QueueTrack cur = getCurrentTrack();
        if (cur == null) return;
        try {
            long pos = sMediaPlayer.getTime();
            long len = sMediaPlayer.getLength();
            if (pos > 1500L && (len <= 0L || pos < len - 3000L)) {
                KoraMediaVaultManager.updateResumeProgress(sAppCtx, cur.itemId, cur.trackIndex, pos);
            }
        } catch (Throwable ignored) {}
    }

    public static JSONObject executeControlActionOnMainThread(Context ctx, String action, long deltaMs) {
        final Runnable task = () -> {
            switch (action != null ? action : "") {
                case "play": {
                    MediaPlayer mp = getMediaPlayer();
                    if (mp != null && !mp.isReleased() && !mp.isPlaying()) {
                        togglePlayPause();
                    }
                    break;
                }
                case "pause": {
                    MediaPlayer mp = getMediaPlayer();
                    if (mp != null && !mp.isReleased() && mp.isPlaying()) {
                        togglePlayPause();
                    }
                    break;
                }
                case "toggle":
                    togglePlayPause();
                    break;
                case "seek_delta":
                    seekDelta(deltaMs);
                    break;
                case "next":
                    playNext(ctx);
                    break;
                case "prev":
                    playPreviousOrRewind(ctx);
                    break;
                case "stop":
                    stopSessionCompletely(ctx);
                    break;
                default:
                    break;
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            CountDownLatch latch = new CountDownLatch(1);
            MAIN_HANDLER.post(() -> {
                try {
                    task.run();
                } finally {
                    latch.countDown();
                }
            });
            try {
                latch.await(2500L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        return buildPlaybackStateJson();
    }

    public static JSONObject buildPlaybackStateJson() {
        JSONObject o = new JSONObject();
        try {
            QueueTrack cur = getCurrentTrack();
            boolean hasPlayer = sMediaPlayer != null && !sMediaPlayer.isReleased() && cur != null;
            o.put("active", hasPlayer);
            o.put("backgroundServiceRunning", sServiceRunning);
            if (hasPlayer) {
                o.put("itemId", cur.itemId);
                o.put("trackIndex", cur.trackIndex);
                o.put("title", cur.title);
                o.put("playing", sMediaPlayer.isPlaying());
                o.put("positionMs", Math.max(0L, sMediaPlayer.getTime()));
                o.put("durationMs", Math.max(0L, sMediaPlayer.getLength()));
                o.put("rate", (double) sMediaPlayer.getRate());
                o.put("koSubtitleActive", isEffectiveSubtitleEnabled());
            }
        } catch (Exception ignored) {}
        return o;
    }

    public static void stopSessionCompletely(Context ctx) {
        Context effCtx = ctx != null ? ctx : sAppCtx;
        synchronized (SESSION_LOCK) {
            saveCurrentProgressBestEffort();
            sQueue.clear();
            sCurrentIndex = 0;
            sBackgroundPlayEnabled = false;
            sActiveStaticSrtFile = null;
            sActiveStaticSrtCues = new ArrayList<>();
            sStaticSrtDisplayEnabled = true;
            sDesiredKoSubtitle = false;
            if (sSubtitleEngine != null) {
                sSubtitleEngine.shutdownOnPlayerExit();
                sSubtitleEngine = null;
            }
            if (sMediaPlayer != null) {
                try {
                    sMediaPlayer.stop();
                } catch (Throwable ignored) {}
                try {
                    sMediaPlayer.detachViews();
                } catch (Throwable ignored) {}
                try {
                    sMediaPlayer.release();
                } catch (Throwable ignored) {}
                sMediaPlayer = null;
            }
            if (sLibVlc != null) {
                try {
                    sLibVlc.release();
                } catch (Throwable ignored) {}
                sLibVlc = null;
            }
        }
        if (effCtx != null) {
            try {
                effCtx.stopService(new Intent(effCtx, KoraMediaPlaybackService.class));
            } catch (Throwable ignored) {}
        }
        for (SessionObserver o : OBSERVERS) {
            o.onSessionStopped();
        }
    }

    private static void startOrRefreshForegroundService(Context ctx) {
        KoraMediaPlaybackService running = sActiveService;
        if (sServiceRunning && running != null) {
            MAIN_HANDLER.post(running::refreshActiveNotificationInternal);
            return;
        }
        Context eff = ctx != null ? ctx : sAppCtx;
        if (eff == null) return;
        try {
            Intent svc = new Intent(eff, KoraMediaPlaybackService.class);
            svc.setAction(ACTION_REFRESH_NOTIFICATION);
            eff.startForegroundService(svc);
        } catch (Throwable ignored) {}
    }

    private static void refreshServiceNotificationIfActive() {
        if (!sServiceRunning) return;
        KoraMediaPlaybackService running = sActiveService;
        if (running != null) {
            MAIN_HANDLER.post(running::refreshActiveNotificationInternal);
        }
    }

    // ==================== Foreground Service Implementation ====================

    private MediaSession mediaSession;

    @Override
    public void onCreate() {
        super.onCreate();
        sActiveService = this;
        sServiceRunning = true;
        try {
            ensureChannel();
        } catch (Throwable ignored) {}
        initMediaSession();
    }

    private void refreshActiveNotificationInternal() {
        if (!sServiceRunning) return;
        QueueTrack cur = getCurrentTrack();
        if (cur == null) return;
        try {
            updateMediaSessionState(cur);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.notify(NOTIFICATION_ID, buildMediaNotification(cur));
            }
        } catch (Throwable ignored) {}
    }

    private void promoteToForegroundSafely(Notification notif) {
        if (notif == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIFICATION_ID, notif);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        sActiveService = this;
        sServiceRunning = true;
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP_CLOSE.equals(action)) {
            // Always satisfy startForegroundService() contract first to prevent 5s FGS crash on Android 12+
            try {
                ensureChannel();
                Notification stopNotif = new Notification.Builder(this, CHANNEL_ID)
                    .setSmallIcon(resolveNotificationIconRes())
                    .setContentTitle("미디어 재생 종료")
                    .build();
                promoteToForegroundSafely(stopNotif);
            } catch (Throwable ignored) {}
            try {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } catch (Throwable ignored) {}
            sServiceRunning = false;
            stopSessionCompletely(this);
            stopSelf();
            return START_NOT_STICKY;
        } else if (ACTION_TOGGLE_PLAY.equals(action)) {
            togglePlayPause();
        } else if (ACTION_PREV_OR_REW.equals(action)) {
            playPreviousOrRewind(this);
        } else if (ACTION_NEXT_OR_FWD.equals(action)) {
            playNext(this);
        }

        QueueTrack cur = getCurrentTrack();
        if (cur == null) {
            try {
                ensureChannel();
                Notification idleNotif = new Notification.Builder(this, CHANNEL_ID)
                    .setSmallIcon(resolveNotificationIconRes())
                    .setContentTitle("미디어 대기 중")
                    .build();
                promoteToForegroundSafely(idleNotif);
            } catch (Throwable ignored) {}
            try {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } catch (Throwable ignored) {}
            sServiceRunning = false;
            stopSelf();
            return START_NOT_STICKY;
        }

        try {
            ensureChannel();
            updateMediaSessionState(cur);
            Notification notif = buildMediaNotification(cur);
            promoteToForegroundSafely(notif);
        } catch (Throwable e) {
            sServiceRunning = false;
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void initMediaSession() {
        try {
            mediaSession = new MediaSession(this, "RonaMediaSession");
            mediaSession.setCallback(new MediaSession.Callback() {
                @Override
                public void onPlay() {
                    if (sMediaPlayer != null && !sMediaPlayer.isPlaying()) togglePlayPause();
                }

                @Override
                public void onPause() {
                    if (sMediaPlayer != null && sMediaPlayer.isPlaying()) togglePlayPause();
                }

                @Override
                public void onSkipToNext() {
                    playNext(KoraMediaPlaybackService.this);
                }

                @Override
                public void onSkipToPrevious() {
                    playPreviousOrRewind(KoraMediaPlaybackService.this);
                }

                @Override
                public void onSeekTo(long pos) {
                    seekTo(pos, false);
                }

                @Override
                public void onStop() {
                    stopSessionCompletely(KoraMediaPlaybackService.this);
                }
            });
            mediaSession.setActive(true);
        } catch (Throwable ignored) {}
    }

    private void updateMediaSessionState(QueueTrack cur) {
        if (mediaSession == null) return;
        try {
            boolean playing = sMediaPlayer != null && !sMediaPlayer.isReleased() && sMediaPlayer.isPlaying();
            long pos = (sMediaPlayer != null && !sMediaPlayer.isReleased()) ? Math.max(0L, sMediaPlayer.getTime()) : 0L;
            long dur = (sMediaPlayer != null && !sMediaPlayer.isReleased()) ? Math.max(0L, sMediaPlayer.getLength()) : 0L;
            float rate = (sMediaPlayer != null && !sMediaPlayer.isReleased()) ? sMediaPlayer.getRate() : 1.0f;

            MediaMetadata.Builder mb = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, cur.title)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, cur.packTitle);
            if (dur > 0L) {
                mb.putLong(MediaMetadata.METADATA_KEY_DURATION, dur);
            }
            mediaSession.setMetadata(mb.build());

            PlaybackState state = new PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY
                        | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                        | PlaybackState.ACTION_SEEK_TO
                        | PlaybackState.ACTION_STOP
                )
                .setState(
                    playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                    pos,
                    playing ? rate : 0f
                )
                .build();
            mediaSession.setPlaybackState(state);
        } catch (Throwable ignored) {}
    }

    private Notification buildMediaNotification(QueueTrack cur) {
        boolean playing = sMediaPlayer != null && !sMediaPlayer.isReleased() && sMediaPlayer.isPlaying();
        boolean multiTrack = getQueueSnapshot().size() > 1;

        Intent openIntent = new Intent(this, KoraMediaPlayerActivity.class);
        openIntent.putExtra(KoraMediaPlayerActivity.EXTRA_RESUME_EXISTING_SESSION, true);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(
            this,
            201,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
        );

        PendingIntent prevPi = buildServiceActionPi(ACTION_PREV_OR_REW, 202);
        PendingIntent playPausePi = buildServiceActionPi(ACTION_TOGGLE_PLAY, 203);
        PendingIntent nextPi = buildServiceActionPi(ACTION_NEXT_OR_FWD, 204);
        PendingIntent stopPi = buildServiceActionPi(ACTION_STOP_CLOSE, 205);

        Notification.MediaStyle mediaStyle = new Notification.MediaStyle()
            .setShowActionsInCompactView(0, 1, 2);
        if (mediaSession != null) {
            mediaStyle.setMediaSession(mediaSession.getSessionToken());
        }

        return new Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(resolveNotificationIconRes())
            .setContentTitle(cur.title)
            .setContentText(cur.packTitle + (playing ? " · 재생 중" : " · 일시정지"))
            .setOngoing(playing)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(contentPi)
            .setDeleteIntent(stopPi)
            .setStyle(mediaStyle)
            .addAction(
                new Notification.Action.Builder(
                    android.R.drawable.ic_media_previous,
                    multiTrack ? "이전" : "-10초",
                    prevPi
                ).build()
            )
            .addAction(
                new Notification.Action.Builder(
                    playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                    playing ? "일시정지" : "재생",
                    playPausePi
                ).build()
            )
            .addAction(
                new Notification.Action.Builder(
                    android.R.drawable.ic_media_next,
                    multiTrack ? "다음" : "+10초",
                    nextPi
                ).build()
            )
            .addAction(
                new Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "종료",
                    stopPi
                ).build()
            )
            .build();
    }

    private PendingIntent buildServiceActionPi(String action, int reqCode) {
        Intent i = new Intent(this, KoraMediaPlaybackService.class);
        i.setAction(action);
        return PendingIntent.getService(
            this,
            reqCode,
            i,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
        );
    }

    private int resolveNotificationIconRes() {
        int id = getResources().getIdentifier("ic_kora_notif", "drawable", getPackageName());
        return id != 0 ? id : android.R.drawable.ic_media_play;
    }

    private void ensureChannel() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null || nm.getNotificationChannel(CHANNEL_ID) != null) return;
        NotificationChannel ch = new NotificationChannel(
            CHANNEL_ID,
            "RONA 미디어 백그라운드 재생",
            NotificationManager.IMPORTANCE_LOW
        );
        ch.setDescription("보이스팩 및 오디오/미디어 백그라운드 재생 컨트롤");
        ch.setShowBadge(false);
        ch.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        ch.setSound(null, null);
        ch.enableVibration(false);
        nm.createNotificationChannel(ch);
    }

    @Override
    public void onDestroy() {
        sServiceRunning = false;
        if (sActiveService == this) {
            sActiveService = null;
        }
        synchronized (SESSION_LOCK) {
            boolean playerActiveInUi =
                !OBSERVERS.isEmpty() && sMediaPlayer != null && !sMediaPlayer.isReleased();
            if (!playerActiveInUi && sSubtitleEngine != null) {
                try {
                    sSubtitleEngine.shutdownOnPlayerExit();
                } catch (Throwable ignored) {}
                sSubtitleEngine = null;
            }
        }
        if (mediaSession != null) {
            try {
                mediaSession.setActive(false);
                mediaSession.release();
            } catch (Throwable ignored) {}
            mediaSession = null;
        }
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Throwable ignored) {}
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
