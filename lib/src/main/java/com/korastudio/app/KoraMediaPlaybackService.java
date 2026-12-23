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
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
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
    private static volatile boolean sActiveStaticSrtIsKorean = false;
    private static volatile boolean sStaticSrtDisplayEnabled = true;
    private static volatile boolean sStaticSrtTranslating = false;
    private static volatile int sStaticSrtTranslateDone = 0;
    private static volatile int sStaticSrtTranslateTotal = 0;
    private static final AtomicInteger sStaticSrtTranslateGen = new AtomicInteger(0);
    private static volatile AtomicBoolean sStaticSrtCancelFlag = null;
    private static volatile Thread sStaticSrtTranslateThread = null;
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

    public static boolean isActiveStaticSrtKorean() {
        return sActiveStaticSrtIsKorean;
    }

    public static boolean isStaticSrtTranslating() {
        return sStaticSrtTranslating;
    }

    public static int getStaticSrtTranslatePercent() {
        int total = sStaticSrtTranslateTotal;
        if (total <= 0) return 0;
        int done = Math.max(0, Math.min(total, sStaticSrtTranslateDone));
        return (int) ((done * 100L) / total);
    }

    public static boolean canTranslateActiveStaticSrt() {
        return hasActiveStaticSrt() && !sActiveStaticSrtIsKorean;
    }

    public static void cancelStaticSrtTranslation() {
        boolean wasRunning = sStaticSrtTranslating;
        cancelStaticSrtTranslationQuietly();
        if (wasRunning) {
            emitStaticSrtStatus("자막 번역을 중지했습니다", false, false);
        }
    }

    private static void cancelStaticSrtTranslationQuietly() {
        sStaticSrtTranslateGen.incrementAndGet();
        AtomicBoolean flag = sStaticSrtCancelFlag;
        if (flag != null) {
            flag.set(true);
        }
        Thread t = sStaticSrtTranslateThread;
        if (t != null) {
            t.interrupt();
        }
        sStaticSrtTranslating = false;
        sStaticSrtTranslateDone = 0;
        sStaticSrtTranslateTotal = 0;
        sStaticSrtTranslateThread = null;
    }

    public static boolean startStaticSrtKoreanTranslation(Context ctx) {
        if (sStaticSrtTranslating) return false;
        if (!hasActiveStaticSrt() || sActiveStaticSrtIsKorean) return false;

        final Context effCtx = ctx != null ? ctx : sAppCtx;
        final Context appCtx = effCtx != null && effCtx.getApplicationContext() != null
            ? effCtx.getApplicationContext()
            : effCtx;
        if (appCtx == null) {
            emitStaticSrtStatus("번역 실패: 앱 컨텍스트를 확인할 수 없습니다", false, true);
            return false;
        }

        final QueueTrack track = getCurrentTrack();
        final File sourceSrt = sActiveStaticSrtFile;
        final List<KoraMediaSubtitleEngine.SrtCue> sourceCues = new ArrayList<>(sActiveStaticSrtCues);
        if (sourceSrt == null || sourceCues.isEmpty()) {
            emitStaticSrtStatus("번역 실패: 불러온 SRT 자막이 없습니다", false, true);
            return false;
        }

        final File computedKoSrt = (track != null && track.file != null)
            ? KoraMediaVaultManager.getKoSrtFileForMedia(track.file)
            : null;
        final File targetKoSrt = computedKoSrt != null
            ? computedKoSrt
            : new File(
                sourceSrt.getParentFile(),
                KoraMediaVaultManager.normalizeSubtitleStem(sourceSrt.getName()) + ".ko.srt"
            );

        final int myGen = sStaticSrtTranslateGen.incrementAndGet();
        final AtomicBoolean cancelFlag = new AtomicBoolean(false);
        sStaticSrtCancelFlag = cancelFlag;
        sStaticSrtTranslating = true;
        sStaticSrtTranslateDone = 0;
        sStaticSrtTranslateTotal = sourceCues.size();

        emitStaticSrtStatus("SRT 한국어 번역 준비 중...", true, false);

        Thread worker = new Thread(
            () -> runStaticSrtTranslationWorker(appCtx, myGen, cancelFlag, sourceCues, targetKoSrt),
            "rona-srt-translate-" + myGen
        );
        worker.setDaemon(true);
        sStaticSrtTranslateThread = worker;
        worker.start();
        return true;
    }

    private static void runStaticSrtTranslationWorker(
        Context appCtx,
        int myGen,
        AtomicBoolean cancelFlag,
        List<KoraMediaSubtitleEngine.SrtCue> sourceCues,
        File targetKoSrt
    ) {
        boolean swapHeld = false;
        boolean autoRestore = false;
        try {
            KoraMediaVaultManager.ensureSubtitleBridgeRegistered();
            JSONObject settings = RonaSubtitleHostBridge.getMediaSettings(appCtx);
            if (settings == null || settings.length() == 0) {
                settings = KoraMediaVaultManager.getSettings(appCtx);
            }
            String engine = settings.optString("translationEngine", "translategemma");
            int nCtx = Math.max(512, Math.min(1024, settings.optInt("translationContextSize", 768)));
            autoRestore = settings.optBoolean("autoRestoreMainLlmOnExit", false);

            if ("translategemma".equals(engine) || "uncensored_gguf".equals(engine)) {
                File targetGguf = resolveStaticSrtTranslationGguf(appCtx, settings, engine);
                if (targetGguf == null || !targetGguf.isFile()) {
                    String modelLabel = "translategemma".equals(engine) ? "TranslateGemma 4B" : "로컬 번역 GGUF";
                    emitStaticSrtStatus("번역 실패: " + modelLabel + " 모델을 찾을 수 없습니다", false, true);
                    return;
                }
                emitStaticSrtStatus("번역 모델 준비 중 · " + targetGguf.getName(), true, false);
                String swapErr = RonaSubtitleHostBridge.prepareMediaSubtitleLlmSwap(appCtx, targetGguf, nCtx);
                if (swapErr != null && !swapErr.trim().isEmpty()) {
                    emitStaticSrtStatus("번역 실패: " + swapErr.trim(), false, true);
                    return;
                }
                swapHeld = true;
            } else if ("remote_api".equals(engine)) {
                String apiUrl = settings.optString("remoteApiBaseUrl", "").trim();
                if (apiUrl.isEmpty()) {
                    emitStaticSrtStatus("번역 실패: 원격 API 주소가 설정되지 않았습니다", false, true);
                    return;
                }
            } else if ("aicore".equals(engine)) {
                if (!RonaSubtitleHostBridge.isAiCoreAvailable()) {
                    emitStaticSrtStatus("번역 실패: 온디바이스 AICore를 사용할 수 없습니다", false, true);
                    return;
                }
            }

            final int total = sourceCues.size();
            List<KoraMediaSubtitleEngine.SrtCue> translatedCues = new ArrayList<>(total);
            List<String> recentContextLines = new ArrayList<>();
            int consecutiveErrors = 0;

            for (int i = 0; i < total; i++) {
                if (cancelFlag.get() || myGen != sStaticSrtTranslateGen.get() || Thread.currentThread().isInterrupted()) {
                    return;
                }
                KoraMediaSubtitleEngine.SrtCue cue = sourceCues.get(i);
                String originalText = cue.text != null ? cue.text.trim() : "";
                String translatedText = originalText;

                if (!originalText.isEmpty() && !isLineLikelyKorean(originalText)) {
                    try {
                        String res = translateStaticSrtCueText(engine, settings, originalText, recentContextLines);
                        if (res != null && !res.trim().isEmpty()) {
                            translatedText = res.trim();
                        }
                        consecutiveErrors = 0;
                    } catch (Throwable lineErr) {
                        if (cancelFlag.get() || myGen != sStaticSrtTranslateGen.get() || Thread.currentThread().isInterrupted()) {
                            return;
                        }
                        consecutiveErrors++;
                        if (i == 0 || consecutiveErrors >= 3) {
                            String reason = lineErr.getMessage();
                            if (reason == null || reason.trim().isEmpty()) {
                                reason = lineErr.getClass().getSimpleName();
                            }
                            emitStaticSrtStatus("번역 실패: " + reason.trim(), false, true);
                            return;
                        }
                    }
                }

                translatedCues.add(new KoraMediaSubtitleEngine.SrtCue(cue.startMs, cue.endMs, translatedText));
                if (!translatedText.isEmpty()) {
                    recentContextLines.add(translatedText);
                    while (recentContextLines.size() > 2) {
                        recentContextLines.remove(0);
                    }
                }

                sStaticSrtTranslateDone = i + 1;
                int pct = (int) (((i + 1) * 100L) / Math.max(1, total));
                emitStaticSrtStatus("SRT 한국어 번역 중 " + (i + 1) + "/" + total + " · " + pct + "%", true, false);
            }

            if (cancelFlag.get() || myGen != sStaticSrtTranslateGen.get() || Thread.currentThread().isInterrupted()) {
                return;
            }

            String serializedSrt = buildStandardSrtContent(translatedCues);
            KoraMediaVaultManager.writeUtf8FileAtomic(targetKoSrt, serializedSrt);
            if (!targetKoSrt.isFile() || targetKoSrt.length() <= 0L) {
                emitStaticSrtStatus("번역 실패: .ko.srt 파일을 저장하지 못했습니다", false, true);
                return;
            }

            sActiveStaticSrtFile = targetKoSrt;
            sActiveStaticSrtCues = translatedCues;
            sActiveStaticSrtIsKorean = true;
            sStaticSrtDisplayEnabled = true;

            emitStaticSrtStatus("한국어 자막 저장 완료 · " + targetKoSrt.getName(), false, false);
            emitStaticSrtCueChanged();
        } catch (Throwable err) {
            if (!cancelFlag.get() && myGen == sStaticSrtTranslateGen.get()) {
                String msg = err.getMessage();
                emitStaticSrtStatus(
                    "번역 실패: " + (msg != null && !msg.trim().isEmpty() ? msg.trim() : err.getClass().getSimpleName()),
                    false,
                    true
                );
            }
        } finally {
            if (swapHeld) {
                try {
                    RonaSubtitleHostBridge.releaseMediaSubtitleLlmSwap(autoRestore);
                } catch (Throwable ignored) {}
            }
            if (myGen == sStaticSrtTranslateGen.get()) {
                sStaticSrtTranslating = false;
                sStaticSrtTranslateThread = null;
                emitStaticSrtCueChanged();
            }
        }
    }

    private static void emitStaticSrtStatus(final String statusText, final boolean busy, final boolean error) {
        if (statusText == null || statusText.isEmpty()) return;
        MAIN_HANDLER.post(() -> {
            for (SessionObserver o : OBSERVERS) {
                o.onSubtitleStatus(statusText, busy, error);
            }
        });
    }

    private static void emitStaticSrtCueChanged() {
        MAIN_HANDLER.post(() -> {
            for (SessionObserver o : OBSERVERS) {
                o.onSubtitleCueChanged();
            }
        });
    }

    private static boolean isKoreanSrtFileName(String fileName) {
        return KoraMediaVaultManager.isKoreanSubtitleFileNamePublic(fileName);
    }

    private static boolean isLikelyKoreanSrt(File srtFile, List<KoraMediaSubtitleEngine.SrtCue> cues) {
        if (srtFile != null && isKoreanSrtFileName(srtFile.getName())) {
            return true;
        }
        if (cues == null || cues.isEmpty()) return true;
        int hangul = 0;
        int letters = 0;
        int sampled = 0;
        for (int i = 0; i < cues.size() && sampled < 80; i++) {
            String raw = cues.get(i).text;
            if (raw == null || raw.trim().isEmpty()) continue;
            String plain = raw.replaceAll("<[^>]+>", " ").replaceAll("\\{\\\\[^}]+\\}", " ").trim();
            if (plain.isEmpty()) continue;
            sampled++;
            for (int j = 0; j < plain.length(); j++) {
                char c = plain.charAt(j);
                if (Character.isLetter(c)) {
                    letters++;
                    if ((c >= 0xAC00 && c <= 0xD7A3) || (c >= 0x1100 && c <= 0x11FF) || (c >= 0x3130 && c <= 0x318F)) {
                        hangul++;
                    }
                }
            }
        }
        if (letters == 0) return true;
        return ((double) hangul / (double) letters) >= 0.25;
    }

    private static boolean isLineLikelyKorean(String text) {
        if (text == null || text.isEmpty()) return true;
        String plain = text.replaceAll("<[^>]+>", " ").replaceAll("\\{\\\\[^}]+\\}", " ").trim();
        int hangul = 0;
        int letters = 0;
        for (int i = 0; i < plain.length(); i++) {
            char c = plain.charAt(i);
            if (Character.isLetter(c)) {
                letters++;
                if ((c >= 0xAC00 && c <= 0xD7A3) || (c >= 0x1100 && c <= 0x11FF) || (c >= 0x3130 && c <= 0x318F)) {
                    hangul++;
                }
            }
        }
        if (letters == 0) return true;
        return ((double) hangul / (double) letters) >= 0.65;
    }

    private static File resolveStaticSrtTranslationGguf(Context ctx, JSONObject settings, String engine) {
        if ("uncensored_gguf".equals(engine)) {
            String explicit = settings.optString("uncensoredGgufModelPath", "").trim();
            if (!explicit.isEmpty()) {
                File f = new File(explicit);
                if (f.isFile()) return f;
            }
        } else {
            String explicitTg = settings.optString("translateGemmaModelPath", "").trim();
            if (!explicitTg.isEmpty()) {
                File f = new File(explicitTg);
                if (f.isFile()) return f;
            }
        }

        List<File> allGgufs = KoraMediaSubtitleEngine.collectVaultLlmGgufFiles(ctx);
        File best = null;
        int bestScore = -1;
        for (File f : allGgufs) {
            String lower = f.getName().toLowerCase(Locale.ROOT);
            if ("translategemma".equals(engine)) {
                if (!lower.contains("translategemma") && !(lower.contains("translate") && lower.contains("gemma"))) {
                    continue;
                }
            }
            int score = 10;
            if (lower.contains("translategemma")) score += 50;
            if (lower.contains("4b")) score += 30;
            if (lower.contains("q4_k_m")) score += 20;
            else if (lower.contains("q4_0")) score += 18;
            if (f.length() <= 3_800_000_000L) score += 10;
            if (score > bestScore) {
                bestScore = score;
                best = f;
            }
        }
        return best;
    }

    private static String translateStaticSrtCueText(
        String engine,
        JSONObject settings,
        String sourceText,
        List<String> prev1To2Lines
    ) throws Exception {
        StringBuilder userPrompt = new StringBuilder();
        if (prev1To2Lines != null && !prev1To2Lines.isEmpty()) {
            userPrompt.append("[직전 자막 문맥]\n");
            for (String p : prev1To2Lines) {
                userPrompt.append("- ").append(p).append('\n');
            }
            userPrompt.append('\n');
        }
        userPrompt.append("[현재 자막]\n");
        userPrompt.append(sourceText);

        String sysPrompt =
            "You are a concise subtitle translator. Translate ONLY the current subtitle text into natural Korean. Keep line breaks if helpful, and output ONLY the Korean translation with no explanations, quotes, or timestamps.";

        if ("aicore".equals(engine)) {
            String aiRes = RonaSubtitleHostBridge.translateViaAiCoreLightweight(sysPrompt + "\n\n" + userPrompt);
            if (aiRes == null || aiRes.trim().isEmpty()) {
                throw new IllegalStateException("AICore 번역 응답이 비어 있습니다");
            }
            return cleanStaticSrtTranslationOutput(aiRes);
        }

        if ("remote_api".equals(engine)) {
            String apiUrl = settings.optString("remoteApiBaseUrl", "").trim();
            String apiKey = settings.optString("remoteApiKey", "").trim();
            String apiModel = settings.optString("remoteApiModel", "").trim();
            if (apiUrl.isEmpty()) {
                throw new IllegalStateException("원격 API 주소가 설정되지 않았습니다");
            }
            String remoteRes = callOpenAiCompatibleSubtitleChat(
                normalizeSubtitleChatEndpoint(apiUrl),
                apiKey,
                apiModel.isEmpty() ? "gpt-4o-mini" : apiModel,
                sysPrompt,
                userPrompt.toString()
            );
            return cleanStaticSrtTranslationOutput(remoteRes);
        }

        String endpoint = RonaSubtitleHostBridge.getLocalLlamaCompletionsUrl();
        String token = RonaSubtitleHostBridge.getLocalLlamaBearerToken();
        if (endpoint == null || endpoint.trim().isEmpty()) {
            throw new IllegalStateException("로컬 번역 서버에 연결할 수 없습니다");
        }
        String localRes = callOpenAiCompatibleSubtitleChat(
            endpoint,
            token,
            "subtitle-local",
            sysPrompt,
            userPrompt.toString()
        );
        return cleanStaticSrtTranslationOutput(localRes);
    }

    private static String normalizeSubtitleChatEndpoint(String baseUrl) {
        String clean = baseUrl.trim().replaceAll("/+$", "");
        if (clean.endsWith("/chat/completions")) return clean;
        if (clean.endsWith("/v1")) return clean + "/chat/completions";
        return clean + "/v1/chat/completions";
    }

    private static String callOpenAiCompatibleSubtitleChat(
        String completionsUrl,
        String bearerKey,
        String model,
        String sysPrompt,
        String userContent
    ) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(completionsUrl).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(30_000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            if (bearerKey != null && !bearerKey.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + bearerKey);
            }

            JSONArray msgs = new JSONArray();
            msgs.put(new JSONObject().put("role", "system").put("content", sysPrompt));
            msgs.put(new JSONObject().put("role", "user").put("content", userContent));

            JSONObject body = new JSONObject();
            body.put("model", model);
            body.put("messages", msgs);
            body.put("temperature", 0.2);
            body.put("max_tokens", 200);
            body.put("stream", false);

            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
                os.flush();
            }

            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("번역 서버 오류 HTTP " + code);
            }
            StringBuilder respSb = new StringBuilder();
            InputStream is = conn.getInputStream();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    respSb.append(line);
                }
            }
            JSONObject json = new JSONObject(respSb.toString());
            JSONArray choices = json.optJSONArray("choices");
            if (choices != null && choices.length() > 0) {
                JSONObject first = choices.optJSONObject(0);
                JSONObject msg = first != null ? first.optJSONObject("message") : null;
                if (msg != null) {
                    return msg.optString("content", "").trim();
                }
            }
            return "";
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String cleanStaticSrtTranslationOutput(String raw) {
        if (raw == null) return "";
        String out = raw.replaceAll("(?s)<think>.*?</think>", "").trim();
        if ((out.startsWith("\"") && out.endsWith("\"")) || (out.startsWith("'") && out.endsWith("'"))) {
            out = out.substring(1, out.length() - 1).trim();
        }
        return out;
    }

    private static String formatStaticSrtTimestamp(long totalMs) {
        long safe = Math.max(0L, totalMs);
        long ms = safe % 1000L;
        long totalSec = safe / 1000L;
        long sec = totalSec % 60L;
        long totalMin = totalSec / 60L;
        long min = totalMin % 60L;
        long hr = totalMin / 60L;
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", hr, min, sec, ms);
    }

    private static String buildStandardSrtContent(List<KoraMediaSubtitleEngine.SrtCue> cues) {
        StringBuilder sb = new StringBuilder(Math.max(1, cues.size()) * 72);
        for (int i = 0; i < cues.size(); i++) {
            KoraMediaSubtitleEngine.SrtCue c = cues.get(i);
            sb.append(i + 1).append('\n');
            sb.append(formatStaticSrtTimestamp(c.startMs))
                .append(" --> ")
                .append(formatStaticSrtTimestamp(c.endMs))
                .append('\n');
            sb.append(c.text != null ? c.text.trim() : "").append("\n\n");
        }
        return sb.toString();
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
        File resolvedMedia = KoraMediaVaultManager.resolveExistingFileWithUnicodeFallback(track.file);
        File mediaRef = resolvedMedia != null ? resolvedMedia : track.file;
        File koSrt = KoraMediaVaultManager.getKoSrtFileForMedia(mediaRef);
        if (koSrt != null && koSrt.isFile() && koSrt.length() > 0L) {
            return koSrt;
        }
        File bestExternal = null;
        int bestScore = Integer.MIN_VALUE;
        if (track.externalSubtitles != null && !track.externalSubtitles.isEmpty()) {
            for (int i = 0; i < track.externalSubtitles.size(); i++) {
                File sub = KoraMediaVaultManager.resolveExistingFileWithUnicodeFallback(track.externalSubtitles.get(i));
                if (sub == null || !sub.isFile() || sub.length() <= 0L) continue;
                String lower = sub.getName().toLowerCase(Locale.ROOT);
                if (!KoraMediaVaultManager.isTranslatableSubtitleFile(lower)) continue;
                boolean isKo = isKoreanSrtFileName(lower);
                int score = isKo ? 100 : 0;
                if (lower.endsWith(".srt")) score += 30;
                else if (lower.endsWith(".lrc")) score += (track.isAudio ? 35 : 22);
                else if (lower.endsWith(".vtt")) score += 25;
                else if (lower.endsWith(".ass") || lower.endsWith(".ssa")) score += 20;
                else score += 15;
                if (score > bestScore) {
                    bestScore = score;
                    bestExternal = sub;
                }
            }
        }
        if (bestExternal != null && bestScore >= 100) {
            return bestExternal;
        }
        File parent = mediaRef.getParentFile();
        if (parent != null) {
            String base = KoraMediaVaultManager.stripExtension(mediaRef.getName());
            String[] probeExts = track.isAudio
                ? new String[] { ".lrc", ".srt", ".vtt", ".ass", ".ssa", ".sbv", ".ttml", ".dfxp" }
                : new String[] { ".srt", ".vtt", ".lrc", ".ass", ".ssa", ".sbv", ".ttml", ".dfxp" };
            for (String ext : probeExts) {
                File cand = KoraMediaVaultManager.resolveChildEntryWithUnicodeFallback(parent, base + ext, false);
                if (cand != null && cand.isFile() && cand.length() > 0L) {
                    return cand;
                }
            }
        }
        return bestExternal;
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
        if (target == null || target.file == null) return;
        File resolvedTrackFile = KoraMediaVaultManager.resolveExistingFileWithUnicodeFallback(target.file);
        if (resolvedTrackFile == null || !resolvedTrackFile.isFile()) return;

        long resumeMs = overrideStartPosMs >= 0L ? overrideStartPosMs : target.initialResumeMs;
        sPendingSeekAfterStartMs = resumeMs > 1000L ? resumeMs : -1L;

        try {
            cancelStaticSrtTranslationQuietly();
            File existingSrt = findExistingSrtForTrack(target);
            List<KoraMediaSubtitleEngine.SrtCue> parsedStaticCues = new ArrayList<>();
            if (existingSrt != null) {
                try {
                    List<KoraMediaSubtitleBatchTranslator.SubtitleCue> parsed =
                        KoraMediaSubtitleBatchTranslator.parseSubtitleFile(existingSrt);
                    for (int i = 0; i < parsed.size(); i++) {
                        KoraMediaSubtitleBatchTranslator.SubtitleCue c = parsed.get(i);
                        parsedStaticCues.add(new KoraMediaSubtitleEngine.SrtCue(c.startMs, c.endMs, c.text));
                    }
                } catch (Throwable ignored) {
                    parsedStaticCues = new ArrayList<>();
                }
            }
            final boolean useStaticSrt = existingSrt != null && !parsedStaticCues.isEmpty();
            final boolean staticSrtIsKorean = useStaticSrt && isLikelyKoreanSrt(existingSrt, parsedStaticCues);
            if (useStaticSrt) {
                sActiveStaticSrtFile = existingSrt;
                sActiveStaticSrtCues = parsedStaticCues;
                sActiveStaticSrtIsKorean = staticSrtIsKorean;
                sStaticSrtDisplayEnabled = true;
            } else {
                sActiveStaticSrtFile = null;
                sActiveStaticSrtCues = new ArrayList<>();
                sActiveStaticSrtIsKorean = false;
            }

            File canonicalMediaFile = resolvedTrackFile.getCanonicalFile();
            Media media;
            try {
                // Native libvlc_media_new_path safely converts '#' / '?' / '%' / '+' / brackets / UTF-8
                media = new Media(sLibVlc, canonicalMediaFile.getPath());
            } catch (Throwable pathErr) {
                media = new Media(sLibVlc, Uri.fromFile(canonicalMediaFile));
            }
            media.setHWDecoderEnabled(true, false);
            if (!target.isAudio && target.externalSubtitles != null && !target.externalSubtitles.isEmpty()) {
                for (int si = 0; si < target.externalSubtitles.size(); si++) {
                    File subFile = KoraMediaVaultManager.resolveExistingFileWithUnicodeFallback(target.externalSubtitles.get(si));
                    if (subFile != null && subFile.isFile() && subFile.length() > 0L) {
                        if (useStaticSrt && isSameCanonicalFile(subFile, existingSrt)) {
                            continue;
                        }
                        String subLower = subFile.getName().toLowerCase(Locale.ROOT);
                        if (subLower.endsWith(".lrc")) {
                            continue;
                        }
                        try {
                            media.addSlave(new Media.Slave(
                                Media.Slave.Type.Subtitle,
                                si == 0 ? 4 : 2,
                                Uri.fromFile(subFile.getCanonicalFile()).toString()
                            ));
                        } catch (Throwable ignored) {}
                    }
                }
            }
            sMediaPlayer.setMedia(media);
            media.release();

            if (sSubtitleEngine != null) {
                if (useStaticSrt) {
                    // Existing subtitle/lyrics found: display immediately without audio extraction or ASR.
                    sSubtitleEngine.setEnabled(false);
                    boolean isLrc = existingSrt.getName().toLowerCase(Locale.ROOT).endsWith(".lrc");
                    final String statusMsg = staticSrtIsKorean
                        ? ((isLrc ? "가사·대사 표시 · " : "자막 표시 · ") + existingSrt.getName())
                        : (isLrc ? "외국어 가사·대사 · 한국어 번역 가능" : "외국어 자막 · 한국어 번역 가능");
                    MAIN_HANDLER.post(() -> {
                        for (SessionObserver o : OBSERVERS) {
                            o.onSubtitleStatus(statusMsg, false, false);
                            o.onSubtitleCueChanged();
                        }
                    });
                } else {
                    sSubtitleEngine.setEnabled(sDesiredKoSubtitle);
                    sSubtitleEngine.bindMediaFile(canonicalMediaFile, 0L);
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
                o.put("staticSrtActive", hasActiveStaticSrt());
                o.put("staticSrtIsKorean", sActiveStaticSrtIsKorean);
                o.put("staticSrtTranslating", sStaticSrtTranslating);
                o.put("staticSrtTranslatePercent", getStaticSrtTranslatePercent());
            }
        } catch (Exception ignored) {}
        return o;
    }

    public static void stopSessionCompletely(Context ctx) {
        Context effCtx = ctx != null ? ctx : sAppCtx;
        synchronized (SESSION_LOCK) {
            cancelStaticSrtTranslationQuietly();
            saveCurrentProgressBestEffort();
            sQueue.clear();
            sCurrentIndex = 0;
            sBackgroundPlayEnabled = false;
            sActiveStaticSrtFile = null;
            sActiveStaticSrtCues = new ArrayList<>();
            sActiveStaticSrtIsKorean = false;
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
