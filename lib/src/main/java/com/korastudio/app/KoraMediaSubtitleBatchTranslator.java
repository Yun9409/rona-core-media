package com.korastudio.app;

import android.content.Context;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Folder-level batch Korean subtitle pre-translator for RONA Media Vault.
 *
 * - Scans a vault item (or specific subfolder prefix recursively) and auto-selects tracks
 *   that have non-Korean external (.srt, .vtt, .ass, .ssa) or embedded text subtitles.
 * - Prepares the subtitle translation backend ONCE per batch (local GGUF LLM swap via
 *   RonaSubtitleHostBridge, Remote OpenAI-compatible API, or Android AICore) and releases
 *   it ONCE when the batch completes or is cancelled.
 * - Translates cues in numbered multi-line chunks (20-25 cues) with safe binary-split
 *   fallback on parse mismatch, writing each finished track atomically to `<track>.ko.srt`.
 */
public final class KoraMediaSubtitleBatchTranslator {
    private static final String LINE_BREAK_MARKER = "\u23CE";

    private static final Pattern SRT_OR_VTT_TIME = Pattern.compile(
        "(?:(\\d{1,2}):)?(\\d{2}):(\\d{2})[,.](\\d{1,3})\\s*-->\\s*(?:(\\d{1,2}):)?(\\d{2}):(\\d{2})[,.](\\d{1,3})"
    );
    private static final Pattern ASS_TIME = Pattern.compile(
        "(\\d{1,2}):(\\d{2}):(\\d{2})[.:](\\d{1,3})"
    );
    private static final Pattern LRC_TIME_TAG = Pattern.compile(
        "\\[\\s*(?:(\\d{1,2}):)?(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?\\s*\\]"
    );
    private static final Pattern LRC_OFFSET_TAG = Pattern.compile(
        "(?i)^\\[\\s*offset\\s*:\\s*([+-]?\\d+)\\s*\\]$"
    );
    private static final Pattern LRC_META_TAG = Pattern.compile(
        "(?i)^\\[\\s*(?:ti|ar|al|au|by|re|ve|length|id|la)\\s*:.*\\]$"
    );
    private static final Pattern SBV_TIME_LINE = Pattern.compile(
        "^\\s*(\\d{1,2}):(\\d{2}):(\\d{2})[.,](\\d{1,3})\\s*,\\s*(\\d{1,2}):(\\d{2}):(\\d{2})[.,](\\d{1,3})\\s*$"
    );
    private static final Pattern TTML_P_TAG = Pattern.compile(
        "(?is)<(?:[a-z0-9_]+:)?p\\b([^>]*)>(.*?)</(?:[a-z0-9_]+:)?p>"
    );
    private static final Pattern XML_ATTR_PATTERN = Pattern.compile(
        "([a-zA-Z0-9_:-]+)\\s*=\\s*[\"']([^\"']*)[\"']"
    );
    private static final Pattern NUMBERED_LINE = Pattern.compile(
        "^\\s*(?:\\[(\\d{1,3})\\]|(\\d{1,3})[\\.)\\]:])\\s*(.*)$"
    );

    public static final class SubtitleCue {
        public final long startMs;
        public final long endMs;
        public final String text;

        public SubtitleCue(long startMs, long endMs, String text) {
            this.startMs = Math.max(0L, startMs);
            this.endMs = Math.max(this.startMs, endMs);
            this.text = text != null ? text : "";
        }
    }

    public interface ChunkTranslator {
        String translate(String sysPrompt, String userPrompt, int maxTokens) throws Exception;
    }

    private static final class BatchTargetTrack {
        final File mediaFile;
        final String relPath;
        final File targetKoSrt;
        final List<SubtitleCue> sourceCues;

        BatchTargetTrack(File mediaFile, String relPath, File targetKoSrt, List<SubtitleCue> sourceCues) {
            this.mediaFile = mediaFile;
            this.relPath = relPath;
            this.targetKoSrt = targetKoSrt;
            this.sourceCues = sourceCues;
        }
    }

    private static final Object BATCH_LOCK = new Object();
    private static final AtomicInteger sBatchGen = new AtomicInteger(0);
    private static volatile AtomicBoolean sCancelFlag = null;
    private static volatile Thread sWorkerThread = null;

    private static volatile boolean sActive = false;
    private static volatile boolean sCancelled = false;
    private static volatile boolean sDone = false;
    private static volatile String sError = "";
    private static volatile String sItemId = "";
    private static volatile String sFolderPrefix = "";
    private static volatile String sPhase = "";
    private static volatile String sEngine = "";
    private static volatile String sCurrentFileName = "";
    private static volatile String sCurrentRelPath = "";
    private static volatile int sTotalTracks = 0;
    private static volatile int sCompletedTracks = 0;
    private static volatile int sFailedTracks = 0;
    private static volatile int sSkippedAlreadyKorean = 0;
    private static volatile int sSkippedNoSubtitle = 0;
    private static volatile int sCurrentTrackDoneCues = 0;
    private static volatile int sCurrentTrackTotalCues = 0;

    private KoraMediaSubtitleBatchTranslator() {}

    public static JSONObject startBatchTranslate(
        Context ctx,
        String itemId,
        String folderPrefix,
        boolean forceRetranslate
    ) throws Exception {
        if (ctx == null) {
            throw new IllegalStateException("앱 컨텍스트를 확인할 수 없습니다.");
        }
        final Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        final String cleanItemId = itemId != null ? itemId.trim() : "";
        if (cleanItemId.isEmpty()) {
            throw new IllegalArgumentException("번역할 보관함 항목 ID가 비어 있습니다.");
        }
        final String normPrefix = normalizeFolderPrefix(folderPrefix);

        synchronized (BATCH_LOCK) {
            if (sActive) {
                JSONObject busy = buildStatusJsonLocked();
                busy.put("ok", false);
                busy.put("message", "이미 자막 사전 번역 작업이 진행 중입니다.");
                return busy;
            }
        }

        File itemDir = KoraMediaVaultManager.resolveVaultItemDir(appCtx, cleanItemId);
        if (itemDir == null || !itemDir.isDirectory()) {
            throw new IOException("미디어 보관함 폴더를 찾을 수 없습니다.");
        }

        File canonicalRoot = itemDir.getCanonicalFile();
        String rootPrefix = canonicalRoot.getPath() + File.separator;
        List<File> mediaFiles = KoraMediaVaultManager.collectMediaFilesSorted(canonicalRoot);
        List<File> subtitleFiles = KoraMediaVaultManager.collectSubtitleFilesSorted(canonicalRoot);
        KoraMediaVaultManager.SubtitleMatchPlan matchPlan =
            KoraMediaVaultManager.matchSubtitles(canonicalRoot, mediaFiles, subtitleFiles);

        List<BatchTargetTrack> targets = new ArrayList<>();
        int skippedKo = 0;
        int skippedNoSub = 0;

        for (File mf : mediaFiles) {
            File canonMedia = mf.getCanonicalFile();
            String abs = canonMedia.getPath();
            String rel = abs.startsWith(rootPrefix)
                ? abs.substring(rootPrefix.length()).replace('\\', '/')
                : mf.getName();

            if (!matchesFolderPrefix(rel, normPrefix)) {
                continue;
            }

            File koSrt = KoraMediaVaultManager.getKoSrtFileForMedia(canonMedia);
            List<File> matchedSubs = matchPlan.matchedByMediaCanonicalPath.get(abs);

            if (!forceRetranslate) {
                if (koSrt != null && koSrt.isFile() && koSrt.length() > 0L) {
                    skippedKo++;
                    continue;
                }
                if (hasKoreanNamedSubtitle(matchedSubs)) {
                    skippedKo++;
                    continue;
                }
            }

            File sourceSub = pickBestSourceSubtitleFile(matchedSubs, forceRetranslate);
            List<SubtitleCue> cues = null;
            if (sourceSub != null) {
                cues = parseSubtitleFile(sourceSub);
            } else {
                EmbeddedExtractionResult embedded = extractEmbeddedTextSubtitles(canonMedia, forceRetranslate);
                if (embedded.hasKoreanTrack && !forceRetranslate) {
                    skippedKo++;
                    continue;
                }
                cues = embedded.cues;
            }

            if (cues == null || cues.isEmpty()) {
                skippedNoSub++;
                continue;
            }
            if (!forceRetranslate && isLikelyKoreanCues(cues)) {
                skippedKo++;
                continue;
            }

            targets.add(new BatchTargetTrack(canonMedia, rel, koSrt, cues));
        }

        synchronized (BATCH_LOCK) {
            if (sActive) {
                JSONObject busy = buildStatusJsonLocked();
                busy.put("ok", false);
                busy.put("message", "이미 자막 사전 번역 작업이 진행 중입니다.");
                return busy;
            }

            sItemId = cleanItemId;
            sFolderPrefix = normPrefix;
            sSkippedAlreadyKorean = skippedKo;
            sSkippedNoSubtitle = skippedNoSub;
            sCompletedTracks = 0;
            sFailedTracks = 0;
            sTotalTracks = targets.size();
            sCurrentFileName = "";
            sCurrentRelPath = "";
            sCurrentTrackDoneCues = 0;
            sCurrentTrackTotalCues = 0;
            sError = "";
            sCancelled = false;

            if (targets.isEmpty()) {
                sActive = false;
                sDone = true;
                String msg;
                if (skippedKo > 0 && skippedNoSub == 0) {
                    msg = "모든 대상 트랙에 이미 한국어 자막이 있습니다 (" + skippedKo + "개 건너뜀).";
                } else if (skippedKo > 0) {
                    msg = "번역할 비한국어 자막이 없습니다 (한국어 자막 " + skippedKo + "개 건너뜀).";
                } else {
                    msg = "사전 번역할 비한국어 자막 파일을 찾지 못했습니다.";
                }
                sPhase = msg;
                JSONObject res = buildStatusJsonLocked();
                res.put("ok", true);
                res.put("started", false);
                res.put("message", msg);
                return res;
            }

            final int myGen = sBatchGen.incrementAndGet();
            final AtomicBoolean cancelFlag = new AtomicBoolean(false);
            sCancelFlag = cancelFlag;
            sActive = true;
            sDone = false;
            sPhase = "번역 엔진 준비 중...";

            Thread worker = new Thread(
                () -> runBatchWorker(appCtx, myGen, cancelFlag, targets),
                "rona-sub-batch-" + myGen
            );
            worker.setDaemon(true);
            sWorkerThread = worker;
            worker.start();

            JSONObject res = buildStatusJsonLocked();
            res.put("ok", true);
            res.put("started", true);
            res.put("message", "폴더 자막 사전 번역을 시작했습니다 (" + targets.size() + "개 트랙).");
            return res;
        }
    }

    public static JSONObject getBatchStatus() {
        synchronized (BATCH_LOCK) {
            return buildStatusJsonLocked();
        }
    }

    public static JSONObject cancelBatchTranslate() {
        synchronized (BATCH_LOCK) {
            sBatchGen.incrementAndGet();
            AtomicBoolean flag = sCancelFlag;
            if (flag != null) {
                flag.set(true);
            }
            Thread t = sWorkerThread;
            if (t != null && t.isAlive()) {
                t.interrupt();
            }
            if (sActive) {
                sCancelled = true;
                sPhase = "번역 중단 요청 중...";
            }
            JSONObject st = buildStatusJsonLocked();
            try {
                st.put("ok", true);
            } catch (Exception ignored) {}
            return st;
        }
    }

    private static JSONObject buildStatusJsonLocked() {
        JSONObject out = new JSONObject();
        try {
            out.put("active", sActive);
            out.put("cancelled", sCancelled);
            out.put("done", sDone);
            out.put("error", sError);
            out.put("itemId", sItemId);
            out.put("folderPrefix", sFolderPrefix);
            out.put("phase", sPhase);
            out.put("engine", sEngine);
            out.put("currentFileName", sCurrentFileName);
            out.put("currentRelPath", sCurrentRelPath);
            out.put("totalTracks", sTotalTracks);
            out.put("completedTracks", sCompletedTracks);
            out.put("failedTracks", sFailedTracks);
            out.put("skippedAlreadyKorean", sSkippedAlreadyKorean);
            out.put("skippedNoSubtitle", sSkippedNoSubtitle);
            out.put("currentTrackDoneCues", sCurrentTrackDoneCues);
            out.put("currentTrackTotalCues", sCurrentTrackTotalCues);
            int pct = 0;
            if (sTotalTracks > 0) {
                double trackFrac = sCurrentTrackTotalCues > 0
                    ? Math.min(1.0, (double) sCurrentTrackDoneCues / (double) sCurrentTrackTotalCues)
                    : 0.0;
                double overall = sActive
                    ? ((double) (sCompletedTracks + sFailedTracks) + trackFrac) / (double) sTotalTracks
                    : (sDone && !sCancelled && sError.isEmpty() ? 1.0 : ((double) sCompletedTracks / (double) sTotalTracks));
                pct = Math.max(0, Math.min(100, (int) Math.round(overall * 100.0)));
            } else if (sDone) {
                pct = 100;
            }
            out.put("percent", pct);
        } catch (Exception ignored) {}
        return out;
    }

    private static void runBatchWorker(
        Context appCtx,
        int myGen,
        AtomicBoolean cancelFlag,
        List<BatchTargetTrack> targets
    ) {
        boolean swapHeld = false;
        boolean autoRestore = false;
        try {
            KoraMediaVaultManager.ensureSubtitleBridgeRegistered();
            JSONObject settings = RonaSubtitleHostBridge.getMediaSettings(appCtx);
            if (settings == null || settings.length() == 0) {
                settings = KoraMediaVaultManager.getSettings(appCtx);
            }
            final String engine = settings.optString("translationEngine", "translategemma");
            final int baseCtx = Math.max(512, Math.min(2048, settings.optInt("translationContextSize", 768)));
            final int batchCtx = Math.max(baseCtx, 1536);
            autoRestore = settings.optBoolean("autoRestoreMainLlmOnExit", false);
            sEngine = engine;

            // Prepare translation engine ONCE for the entire folder batch
            if ("translategemma".equals(engine) || "uncensored_gguf".equals(engine)) {
                File targetGguf = resolveTranslationGguf(appCtx, settings, engine);
                if (targetGguf == null || !targetGguf.isFile()) {
                    String modelLabel = "translategemma".equals(engine) ? "TranslateGemma 4B" : "로컬 번역 GGUF";
                    failBatch(myGen, modelLabel + " 번역 모델을 찾을 수 없습니다. 자막 · 설정에서 모델을 지정해 주세요.");
                    return;
                }
                sPhase = "번역 모델 1회 로드 중 · " + targetGguf.getName();
                String swapErr = RonaSubtitleHostBridge.prepareMediaSubtitleLlmSwap(appCtx, targetGguf, batchCtx);
                if (swapErr != null && !swapErr.trim().isEmpty()) {
                    failBatch(myGen, swapErr.trim());
                    return;
                }
                swapHeld = true;
            } else if ("remote_api".equals(engine)) {
                String apiUrl = settings.optString("remoteApiBaseUrl", "").trim();
                if (apiUrl.isEmpty()) {
                    failBatch(myGen, "원격 번역 API 주소가 설정되지 않았습니다.");
                    return;
                }
            } else if ("aicore".equals(engine)) {
                if (!RonaSubtitleHostBridge.isAiCoreAvailable()) {
                    failBatch(myGen, "온디바이스 AICore를 사용할 수 없습니다.");
                    return;
                }
            }

            final JSONObject effectiveSettings = settings;
            final ChunkTranslator translator = (sysPrompt, userPrompt, maxTokens) ->
                invokeTranslationBackend(engine, effectiveSettings, sysPrompt, userPrompt, maxTokens);

            final int maxCuesPerChunk;
            final int maxCharsPerChunk;
            if ("remote_api".equals(engine)) {
                maxCuesPerChunk = 25;
                maxCharsPerChunk = 2200;
            } else if ("aicore".equals(engine)) {
                maxCuesPerChunk = 8;
                maxCharsPerChunk = 450;
            } else {
                maxCuesPerChunk = 20;
                maxCharsPerChunk = 900;
            }

            for (int tIdx = 0; tIdx < targets.size(); tIdx++) {
                if (isBatchStopped(cancelFlag, myGen)) {
                    break;
                }
                BatchTargetTrack target = targets.get(tIdx);
                sCurrentFileName = target.mediaFile.getName();
                sCurrentRelPath = target.relPath;
                sCurrentTrackTotalCues = target.sourceCues.size();
                sCurrentTrackDoneCues = 0;
                sPhase = (tIdx + 1) + " / " + targets.size() + " 번역 중 · " + target.mediaFile.getName();

                try {
                    List<SubtitleCue> translated = translateCuesInChunks(
                        target.sourceCues,
                        maxCuesPerChunk,
                        maxCharsPerChunk,
                        translator,
                        cancelFlag,
                        myGen,
                        doneCount -> sCurrentTrackDoneCues = doneCount
                    );
                    if (isBatchStopped(cancelFlag, myGen)) {
                        break;
                    }
                    String srtContent = buildStandardSrtContent(translated);
                    KoraMediaVaultManager.writeUtf8FileAtomic(target.targetKoSrt, srtContent);
                    if (target.targetKoSrt != null && target.targetKoSrt.isFile() && target.targetKoSrt.length() > 0L) {
                        sCompletedTracks++;
                    } else {
                        sFailedTracks++;
                    }
                } catch (Throwable trackErr) {
                    if (isBatchStopped(cancelFlag, myGen)) {
                        break;
                    }
                    sFailedTracks++;
                    // If the very first track failed with fatal backend error and zero completed, stop early
                    if (tIdx == 0 && sCompletedTracks == 0 && targets.size() == 1) {
                        String msg = trackErr.getMessage();
                        failBatch(myGen, msg != null && !msg.trim().isEmpty() ? msg.trim() : trackErr.getClass().getSimpleName());
                        return;
                    }
                }
            }

            synchronized (BATCH_LOCK) {
                if (cancelFlag.get()) {
                    sCancelled = true;
                    sDone = true;
                    sPhase = sCompletedTracks > 0
                        ? sCompletedTracks + "개 트랙 저장 후 번역 중단됨"
                        : "자막 사전 번역을 중단했습니다.";
                } else if (myGen == sBatchGen.get()) {
                    sDone = true;
                    if (sFailedTracks > 0 && sCompletedTracks == 0) {
                        sError = "대상 트랙 자막 번역에 실패했습니다.";
                        sPhase = sError;
                    } else if (sFailedTracks > 0) {
                        sPhase = sCompletedTracks + "개 완료 · " + sFailedTracks + "개 실패";
                    } else {
                        sPhase = sCompletedTracks + "개 트랙 한국어 자막 사전 번역 완료";
                    }
                }
            }
        } catch (Throwable err) {
            if (!cancelFlag.get()) {
                String msg = err.getMessage();
                failBatch(myGen, msg != null && !msg.trim().isEmpty() ? msg.trim() : err.getClass().getSimpleName());
            }
        } finally {
            if (swapHeld) {
                try {
                    RonaSubtitleHostBridge.releaseMediaSubtitleLlmSwap(autoRestore);
                } catch (Throwable ignored) {}
            }
            synchronized (BATCH_LOCK) {
                if (sWorkerThread == Thread.currentThread()) {
                    sWorkerThread = null;
                }
                sActive = false;
            }
        }
    }

    private static void failBatch(int myGen, String errorMessage) {
        synchronized (BATCH_LOCK) {
            if (myGen == sBatchGen.get() || sActive) {
                sError = errorMessage != null ? errorMessage : "자막 사전 번역 오류";
                sPhase = sError;
                sDone = true;
                sActive = false;
            }
        }
    }

    private static boolean isBatchStopped(AtomicBoolean cancelFlag, int myGen) {
        return (cancelFlag != null && cancelFlag.get())
            || (myGen > 0 && myGen != sBatchGen.get())
            || Thread.currentThread().isInterrupted();
    }

    public interface CueProgressCallback {
        void onCuesDone(int doneCount);
    }

    /**
     * Translates a list of subtitle cues into Korean using numbered multi-line chunks,
     * preserving original cue indices & timestamps and safely bisecting on parse mismatch.
     */
    public static List<SubtitleCue> translateCuesInChunks(
        List<SubtitleCue> sourceCues,
        int maxCuesPerChunk,
        int maxCharsPerChunk,
        ChunkTranslator translator,
        AtomicBoolean cancelFlag,
        int myGen,
        CueProgressCallback progressCallback
    ) throws Exception {
        final int total = sourceCues.size();
        List<SubtitleCue> result = new ArrayList<>(total);
        List<Integer> pendingIndices = new ArrayList<>();
        for (int i = 0; i < total; i++) {
            SubtitleCue c = sourceCues.get(i);
            String clean = c.text != null ? c.text.trim() : "";
            result.add(new SubtitleCue(c.startMs, c.endMs, clean));
            if (!clean.isEmpty() && !isLineLikelyKorean(clean)) {
                pendingIndices.add(i);
            }
        }

        int alreadyDone = total - pendingIndices.size();
        if (progressCallback != null) {
            progressCallback.onCuesDone(alreadyDone);
        }

        int cursor = 0;
        int doneCues = alreadyDone;
        int safeMaxCues = Math.max(1, maxCuesPerChunk);
        int safeMaxChars = Math.max(120, maxCharsPerChunk);

        while (cursor < pendingIndices.size()) {
            if (isBatchStopped(cancelFlag, myGen)) {
                return result;
            }
            List<Integer> chunkIdx = new ArrayList<>();
            int chars = 0;
            while (cursor < pendingIndices.size() && chunkIdx.size() < safeMaxCues) {
                int cueIdx = pendingIndices.get(cursor);
                int len = result.get(cueIdx).text.length();
                if (!chunkIdx.isEmpty() && chars + len > safeMaxChars) {
                    break;
                }
                chunkIdx.add(cueIdx);
                chars += len + 8;
                cursor++;
            }

            List<String> chunkTexts = new ArrayList<>(chunkIdx.size());
            for (int idx : chunkIdx) {
                chunkTexts.add(result.get(idx).text);
            }

            List<String> translatedTexts = translateChunkWithSplitFallback(
                chunkTexts,
                translator,
                cancelFlag,
                myGen
            );
            if (isBatchStopped(cancelFlag, myGen)) {
                return result;
            }

            for (int j = 0; j < chunkIdx.size(); j++) {
                int targetIdx = chunkIdx.get(j);
                SubtitleCue orig = result.get(targetIdx);
                String tr = (j < translatedTexts.size() && translatedTexts.get(j) != null && !translatedTexts.get(j).trim().isEmpty())
                    ? translatedTexts.get(j).trim()
                    : orig.text;
                result.set(targetIdx, new SubtitleCue(orig.startMs, orig.endMs, tr));
            }
            doneCues += chunkIdx.size();
            if (progressCallback != null) {
                progressCallback.onCuesDone(doneCues);
            }
        }

        return result;
    }

    private static List<String> translateChunkWithSplitFallback(
        List<String> lines,
        ChunkTranslator translator,
        AtomicBoolean cancelFlag,
        int myGen
    ) throws Exception {
        if (lines.isEmpty() || isBatchStopped(cancelFlag, myGen)) {
            return Collections.emptyList();
        }
        if (lines.size() == 1) {
            String singleSys =
                "You are a concise subtitle translator. Translate ONLY the subtitle text into natural Korean. Preserve line breaks if helpful, and output ONLY the Korean translation with no explanations, quotes, or timestamps.";
            String raw = translator.translate(singleSys, lines.get(0), 220);
            String cleaned = cleanTranslationOutput(raw);
            return Collections.singletonList(cleaned.isEmpty() ? lines.get(0) : cleaned);
        }

        StringBuilder userPrompt = new StringBuilder();
        int totalChars = 0;
        for (int i = 0; i < lines.size(); i++) {
            String encoded = lines.get(i).replace("\r\n", "\n").replace('\r', '\n').replace("\n", LINE_BREAK_MARKER);
            totalChars += encoded.length();
            userPrompt.append('[').append(i + 1).append("] ").append(encoded).append('\n');
        }
        String batchSys =
            "You are a subtitle translator. Translate EVERY numbered line [1]..[" + lines.size() + "] into natural Korean. "
            + "Keep the EXACT same numbering [1]..[" + lines.size() + "], one numbered item per line, preserve " + LINE_BREAK_MARKER + " markers as line breaks inside a cue, "
            + "and output ONLY the translated numbered lines with no explanations or extra text.";
        int maxTokens = Math.max(256, Math.min(1400, (int) Math.round(totalChars * 1.45) + lines.size() * 10));

        try {
            String raw = translator.translate(batchSys, userPrompt.toString().trim(), maxTokens);
            List<String> parsed = parseNumberedBatchOutput(raw, lines.size());
            if (parsed != null && parsed.size() == lines.size()) {
                return parsed;
            }
        } catch (Exception chunkErr) {
            if (isBatchStopped(cancelFlag, myGen)) {
                return Collections.emptyList();
            }
            // Fall through to binary split fallback
        }

        int mid = lines.size() / 2;
        List<String> left = translateChunkWithSplitFallback(lines.subList(0, mid), translator, cancelFlag, myGen);
        if (isBatchStopped(cancelFlag, myGen)) {
            return Collections.emptyList();
        }
        List<String> right = translateChunkWithSplitFallback(lines.subList(mid, lines.size()), translator, cancelFlag, myGen);
        List<String> merged = new ArrayList<>(lines.size());
        merged.addAll(left);
        merged.addAll(right);
        return merged;
    }

    /**
     * Parses `[1] text` / `1. text` / `1) text` numbered responses strictly verifying 1..expectedCount coverage.
     */
    public static List<String> parseNumberedBatchOutput(String raw, int expectedCount) {
        if (raw == null || expectedCount <= 0) return null;
        String cleaned = raw
            .replaceAll("(?s)<think>.*?</think>", "")
            .replace("```srt", "")
            .replace("```text", "")
            .replace("```", "")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .trim();
        if (cleaned.isEmpty()) return null;

        Map<Integer, StringBuilder> byIdx = new HashMap<>();
        int lastIdx = -1;
        String[] rawLines = cleaned.split("\n");
        for (String line : rawLines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            Matcher m = NUMBERED_LINE.matcher(trimmed);
            if (m.matches()) {
                String numStr = m.group(1) != null ? m.group(1) : m.group(2);
                int idx = -1;
                try {
                    idx = Integer.parseInt(numStr);
                } catch (NumberFormatException ignored) {}
                if (idx >= 1 && idx <= expectedCount) {
                    String content = m.group(3) != null ? m.group(3).trim() : "";
                    byIdx.put(idx, new StringBuilder(content));
                    lastIdx = idx;
                    continue;
                }
            }
            if (lastIdx >= 1 && byIdx.containsKey(lastIdx)) {
                StringBuilder prev = byIdx.get(lastIdx);
                if (prev.length() > 0) prev.append('\n');
                prev.append(trimmed);
            }
        }

        if (byIdx.size() != expectedCount) {
            return null;
        }
        List<String> out = new ArrayList<>(expectedCount);
        for (int i = 1; i <= expectedCount; i++) {
            StringBuilder sb = byIdx.get(i);
            if (sb == null) return null;
            String val = sb.toString().replace(LINE_BREAK_MARKER, "\n").trim();
            if (val.isEmpty()) return null;
            out.add(val);
        }
        return out;
    }

    // ==================== Multi-format Subtitle Parsing (.srt / .vtt / .ass / .ssa / .lrc / .sbv / .ttml / .dfxp) ====================

    public static List<SubtitleCue> parseSubtitleFile(File file) {
        if (file == null || !file.isFile() || file.length() <= 0L) {
            return Collections.emptyList();
        }
        try {
            String raw = KoraMediaVaultManager.readSubtitleTextWithCharsetFallback(file);
            return parseSubtitleText(raw, file.getName());
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    public static List<SubtitleCue> parseSubtitleText(String raw, String fileName) {
        if (raw == null || raw.trim().isEmpty()) return Collections.emptyList();
        String lower = fileName != null ? fileName.toLowerCase(Locale.ROOT) : "";
        if (lower.endsWith(".lrc")) {
            List<SubtitleCue> lrcCues = parseLrcText(raw);
            if (!lrcCues.isEmpty()) return lrcCues;
        }
        if (lower.endsWith(".sbv")) {
            List<SubtitleCue> sbvCues = parseSbvText(raw);
            if (!sbvCues.isEmpty()) return sbvCues;
        }
        if (lower.endsWith(".ttml") || lower.endsWith(".dfxp") || raw.contains("<tt") || raw.contains("http://www.w3.org/ns/ttml")) {
            List<SubtitleCue> ttmlCues = parseTtmlText(raw);
            if (!ttmlCues.isEmpty()) return ttmlCues;
        }
        if (lower.endsWith(".ass") || lower.endsWith(".ssa") || raw.contains("[Events]")) {
            List<SubtitleCue> assCues = parseAssText(raw);
            if (!assCues.isEmpty()) return assCues;
        }
        List<SubtitleCue> srtVtt = parseSrtOrVttText(raw);
        if (!srtVtt.isEmpty()) return srtVtt;
        List<SubtitleCue> fallbackLrc = parseLrcText(raw);
        if (!fallbackLrc.isEmpty()) return fallbackLrc;
        return parseSbvText(raw);
    }

    /**
     * Parses LRC synced lyrics/dialogue (`[mm:ss.xx]text`, multi-timestamp lines,
     * `[offset:+/-ms]`, enhanced inline word tags `<mm:ss.xx>`, and empty clear-time markers).
     */
    public static List<SubtitleCue> parseLrcText(String raw) {
        List<SubtitleCue> out = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) return out;
        String normalized = raw.replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = normalized.split("\n");

        long offsetMs = 0L;
        List<long[]> rawTimes = new ArrayList<>();
        List<String> rawTexts = new ArrayList<>();

        for (String rawLine : lines) {
            String trimmed = rawLine.trim();
            if (trimmed.isEmpty()) continue;
            Matcher offM = LRC_OFFSET_TAG.matcher(trimmed);
            if (offM.matches()) {
                try {
                    offsetMs = Long.parseLong(offM.group(1));
                } catch (NumberFormatException ignored) {}
                continue;
            }
            if (LRC_META_TAG.matcher(trimmed).matches()) {
                continue;
            }
            Matcher m = LRC_TIME_TAG.matcher(trimmed);
            List<Long> lineTimes = new ArrayList<>();
            int lastTagEnd = 0;
            while (m.find()) {
                long h = (m.group(1) != null && !m.group(1).isEmpty()) ? Long.parseLong(m.group(1)) : 0L;
                long min = Long.parseLong(m.group(2));
                long sec = Long.parseLong(m.group(3));
                long ms = parseFractionalMs(m.group(4));
                long totalMs = ((h * 3600L) + (min * 60L) + sec) * 1000L + ms;
                lineTimes.add(totalMs);
                lastTagEnd = m.end();
            }
            if (lineTimes.isEmpty()) continue;
            String lyric = trimmed.substring(lastTagEnd)
                .replaceAll("<\\d{1,2}:\\d{2}(?:[.:]\\d{1,3})?>", "")
                .trim();
            for (long ts : lineTimes) {
                rawTimes.add(new long[] { ts, rawTimes.size() });
                rawTexts.add(lyric);
            }
        }

        if (rawTimes.isEmpty()) return out;

        List<Integer> order = new ArrayList<>(rawTimes.size());
        for (int i = 0; i < rawTimes.size(); i++) order.add(i);
        Collections.sort(order, (a, b) -> {
            int cmp = Long.compare(rawTimes.get(a)[0], rawTimes.get(b)[0]);
            return cmp != 0 ? cmp : Long.compare(rawTimes.get(a)[1], rawTimes.get(b)[1]);
        });

        // Apply LRC offset (positive offset shifts lyrics earlier; clamp >= 0) and merge identical timestamps
        List<Long> mergedStarts = new ArrayList<>();
        List<String> mergedTexts = new ArrayList<>();
        for (int idx : order) {
            long startMs = Math.max(0L, rawTimes.get(idx)[0] - offsetMs);
            String txt = rawTexts.get(idx);
            if (!mergedStarts.isEmpty() && mergedStarts.get(mergedStarts.size() - 1) == startMs) {
                int last = mergedTexts.size() - 1;
                String prev = mergedTexts.get(last);
                if (!txt.isEmpty()) {
                    mergedTexts.set(last, prev.isEmpty() ? txt : (prev + "\n" + txt));
                }
            } else {
                mergedStarts.add(startMs);
                mergedTexts.add(txt);
            }
        }

        for (int i = 0; i < mergedStarts.size(); i++) {
            String text = mergedTexts.get(i);
            if (text == null || text.trim().isEmpty()) {
                // Empty LRC timestamp acts solely as the end-time boundary for the preceding line
                continue;
            }
            long startMs = mergedStarts.get(i);
            long endMs;
            if (i + 1 < mergedStarts.size()) {
                long nextStart = mergedStarts.get(i + 1);
                String nextText = mergedTexts.get(i + 1);
                if (nextStart > startMs) {
                    boolean nextIsClearMarker = (nextText == null || nextText.trim().isEmpty());
                    endMs = nextIsClearMarker
                        ? nextStart
                        : Math.min(nextStart, startMs + 12_000L);
                } else {
                    endMs = startMs + 5_000L;
                }
            } else {
                endMs = startMs + 5_000L;
            }
            endMs = Math.max(startMs + 300L, endMs);
            out.add(new SubtitleCue(startMs, endMs, text.trim()));
        }
        return out;
    }

    /**
     * Parses YouTube SubViewer (`.sbv`) subtitles: `H:MM:SS.mmm,H:MM:SS.mmm` blocks.
     */
    public static List<SubtitleCue> parseSbvText(String raw) {
        List<SubtitleCue> out = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) return out;
        String normalized = raw.replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n');
        String[] blocks = normalized.split("\n\\s*\n");
        for (String block : blocks) {
            String trimmed = block.trim();
            if (trimmed.isEmpty()) continue;
            String[] lines = trimmed.split("\n");
            if (lines.length < 2) continue;
            Matcher m = SBV_TIME_LINE.matcher(lines[0].trim());
            if (!m.matches()) continue;
            long startMs = parseSrtVttGroupMs(m.group(1), m.group(2), m.group(3), m.group(4));
            long endMs = parseSrtVttGroupMs(m.group(5), m.group(6), m.group(7), m.group(8));
            StringBuilder sb = new StringBuilder();
            for (int i = 1; i < lines.length; i++) {
                String t = lines[i].trim();
                if (t.isEmpty()) continue;
                if (sb.length() > 0) sb.append('\n');
                sb.append(t);
            }
            String text = sb.toString().trim();
            if (!text.isEmpty()) {
                out.add(new SubtitleCue(startMs, Math.max(startMs + 200L, endMs), text));
            }
        }
        return out;
    }

    /**
     * Parses W3C TTML / DFXP XML subtitles (`<p begin="..." end="..."|dur="...">...</p>`).
     */
    public static List<SubtitleCue> parseTtmlText(String raw) {
        List<SubtitleCue> out = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) return out;
        String normalized = raw.replace("\uFEFF", "");
        Matcher m = TTML_P_TAG.matcher(normalized);
        while (m.find()) {
            String attrs = m.group(1);
            String body = m.group(2);
            if (attrs == null || body == null) continue;
            String beginAttr = null;
            String endAttr = null;
            String durAttr = null;
            Matcher am = XML_ATTR_PATTERN.matcher(attrs);
            while (am.find()) {
                String k = am.group(1).toLowerCase(Locale.ROOT);
                String v = am.group(2).trim();
                if ("begin".equals(k)) beginAttr = v;
                else if ("end".equals(k)) endAttr = v;
                else if ("dur".equals(k)) durAttr = v;
            }
            long startMs = parseTtmlTimeMs(beginAttr);
            if (startMs < 0L) continue;
            long endMs = parseTtmlTimeMs(endAttr);
            if (endMs < 0L && durAttr != null) {
                long durMs = parseTtmlTimeMs(durAttr);
                if (durMs > 0L) endMs = startMs + durMs;
            }
            if (endMs < startMs) {
                endMs = startMs + 3_000L;
            }
            String clean = body
                .replaceAll("(?i)<(?:[a-z0-9_]+:)?br\\s*/?>", "\n")
                .replaceAll("<[^>]+>", "")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&#39;", "'")
                .replace("&#10;", "\n")
                .replace("&nbsp;", " ")
                .replaceAll("[ \\t]+\\n", "\n")
                .replaceAll("\\n[ \\t]+", "\n")
                .trim();
            if (!clean.isEmpty()) {
                out.add(new SubtitleCue(startMs, Math.max(startMs + 200L, endMs), clean));
            }
        }
        Collections.sort(out, (a, b) -> Long.compare(a.startMs, b.startMs));
        return out;
    }

    private static long parseTtmlTimeMs(String expr) {
        if (expr == null) return -1L;
        String s = expr.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return -1L;
        try {
            if (s.endsWith("ms")) {
                return Math.round(Double.parseDouble(s.substring(0, s.length() - 2).trim()));
            }
            if (s.endsWith("s")) {
                return Math.round(Double.parseDouble(s.substring(0, s.length() - 1).trim()) * 1000.0);
            }
            if (s.endsWith("m")) {
                return Math.round(Double.parseDouble(s.substring(0, s.length() - 1).trim()) * 60_000.0);
            }
            if (s.endsWith("h")) {
                return Math.round(Double.parseDouble(s.substring(0, s.length() - 1).trim()) * 3_600_000.0);
            }
            if (s.endsWith("t")) {
                // Default TTML tickRate = 10,000,000 ticks/sec
                long ticks = Long.parseLong(s.substring(0, s.length() - 1).trim());
                return ticks / 10_000L;
            }
            String[] parts = s.split(":");
            if (parts.length == 3) {
                long h = Long.parseLong(parts[0]);
                long min = Long.parseLong(parts[1]);
                double sec = Double.parseDouble(parts[2].replace(',', '.'));
                return (long) Math.round(((h * 3600L) + (min * 60L)) * 1000L + sec * 1000.0);
            }
            if (parts.length == 4) {
                // HH:MM:SS:FF (assume 30fps fallback)
                long h = Long.parseLong(parts[0]);
                long min = Long.parseLong(parts[1]);
                long sec = Long.parseLong(parts[2]);
                long frames = Long.parseLong(parts[3]);
                return ((h * 3600L) + (min * 60L) + sec) * 1000L + Math.round((frames * 1000.0) / 30.0);
            }
        } catch (Throwable ignored) {}
        return -1L;
    }

    private static long parseFractionalMs(String frac) {
        if (frac == null || frac.isEmpty()) return 0L;
        if (frac.length() == 1) return Long.parseLong(frac) * 100L;
        if (frac.length() == 2) return Long.parseLong(frac) * 10L;
        return Long.parseLong(frac.substring(0, 3));
    }

    public static List<SubtitleCue> parseSrtOrVttText(String raw) {
        List<SubtitleCue> out = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) return out;
        String normalized = raw.replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n');
        String[] blocks = normalized.split("\n\\s*\n");
        for (String block : blocks) {
            String trimmedBlock = block.trim();
            if (trimmedBlock.isEmpty()) continue;
            if (trimmedBlock.startsWith("WEBVTT") || trimmedBlock.startsWith("NOTE") || trimmedBlock.startsWith("STYLE")) {
                continue;
            }
            String[] lines = trimmedBlock.split("\n");
            int timeIdx = -1;
            Matcher matched = null;
            for (int i = 0; i < Math.min(3, lines.length); i++) {
                Matcher m = SRT_OR_VTT_TIME.matcher(lines[i].trim());
                if (m.find()) {
                    timeIdx = i;
                    matched = m;
                    break;
                }
            }
            if (timeIdx < 0 || matched == null || timeIdx + 1 >= lines.length) continue;
            long startMs = parseSrtVttGroupMs(matched.group(1), matched.group(2), matched.group(3), matched.group(4));
            long endMs = parseSrtVttGroupMs(matched.group(5), matched.group(6), matched.group(7), matched.group(8));
            StringBuilder text = new StringBuilder();
            for (int i = timeIdx + 1; i < lines.length; i++) {
                String t = lines[i].trim();
                if (t.isEmpty()) continue;
                if (text.length() > 0) text.append('\n');
                text.append(t);
            }
            String cleanText = text.toString().trim();
            if (!cleanText.isEmpty()) {
                out.add(new SubtitleCue(startMs, endMs, cleanText));
            }
        }
        return out;
    }

    private static long parseSrtVttGroupMs(String hStr, String mStr, String sStr, String msStr) {
        long h = (hStr != null && !hStr.isEmpty()) ? Long.parseLong(hStr) : 0L;
        long m = Long.parseLong(mStr);
        long s = Long.parseLong(sStr);
        String paddedMs = msStr;
        if (paddedMs.length() == 1) paddedMs = paddedMs + "00";
        else if (paddedMs.length() == 2) paddedMs = paddedMs + "0";
        long ms = Long.parseLong(paddedMs);
        return ((h * 3600L) + (m * 60L) + s) * 1000L + ms;
    }

    public static List<SubtitleCue> parseAssText(String raw) {
        List<SubtitleCue> out = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) return out;
        String normalized = raw.replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = normalized.split("\n");
        int startCol = 1;
        int endCol = 2;
        int textCol = 9;
        int totalCols = 10;
        boolean inEvents = false;

        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith(";")) continue;
            if (line.startsWith("[")) {
                inEvents = "[events]".equalsIgnoreCase(line);
                continue;
            }
            if (!inEvents) continue;
            if (line.regionMatches(true, 0, "Format:", 0, 7)) {
                String[] cols = line.substring(7).split(",");
                totalCols = cols.length;
                for (int i = 0; i < cols.length; i++) {
                    String col = cols[i].trim().toLowerCase(Locale.ROOT);
                    if ("start".equals(col)) startCol = i;
                    else if ("end".equals(col)) endCol = i;
                    else if ("text".equals(col)) textCol = i;
                }
                continue;
            }
            if (!line.regionMatches(true, 0, "Dialogue:", 0, 9)) continue;
            String body = line.substring(9).trim();
            String[] parts = body.split(",", Math.max(totalCols, textCol + 1));
            if (parts.length <= Math.max(textCol, Math.max(startCol, endCol))) continue;
            long startMs = parseAssTimestampMs(parts[startCol].trim());
            long endMs = parseAssTimestampMs(parts[endCol].trim());
            if (startMs < 0L || endMs < 0L) continue;
            String rawText = parts[textCol];
            if (rawText.contains("\\p1") || rawText.contains("\\p2") || rawText.contains("\\p4")) {
                continue;
            }
            String clean = rawText
                .replaceAll("\\{[^}]*\\}", "")
                .replace("\\N", "\n")
                .replace("\\n", "\n")
                .replace("\\h", " ")
                .trim();
            if (!clean.isEmpty()) {
                out.add(new SubtitleCue(startMs, endMs, clean));
            }
        }
        Collections.sort(out, (a, b) -> Long.compare(a.startMs, b.startMs));
        return out;
    }

    private static long parseAssTimestampMs(String ts) {
        Matcher m = ASS_TIME.matcher(ts);
        if (!m.matches()) return -1L;
        long h = Long.parseLong(m.group(1));
        long min = Long.parseLong(m.group(2));
        long sec = Long.parseLong(m.group(3));
        String frac = m.group(4);
        long ms;
        if (frac.length() == 1) ms = Long.parseLong(frac) * 100L;
        else if (frac.length() == 2) ms = Long.parseLong(frac) * 10L;
        else ms = Long.parseLong(frac.substring(0, 3));
        return ((h * 3600L) + (min * 60L) + sec) * 1000L + ms;
    }

    // ==================== Embedded Text Subtitle Extraction (Android MediaExtractor) ====================

    private static final class EmbeddedExtractionResult {
        final boolean hasKoreanTrack;
        final List<SubtitleCue> cues;

        EmbeddedExtractionResult(boolean hasKoreanTrack, List<SubtitleCue> cues) {
            this.hasKoreanTrack = hasKoreanTrack;
            this.cues = cues;
        }
    }

    private static EmbeddedExtractionResult extractEmbeddedTextSubtitles(File mediaFile, boolean forceRetranslate) {
        if (mediaFile == null || !mediaFile.isFile()) {
            return new EmbeddedExtractionResult(false, Collections.emptyList());
        }
        MediaExtractor extractor = null;
        try {
            extractor = new MediaExtractor();
            boolean opened = false;
            try (java.io.FileInputStream fis = new java.io.FileInputStream(mediaFile)) {
                extractor.setDataSource(fis.getFD());
                opened = true;
            } catch (Throwable ignored) {}
            if (!opened) {
                extractor.setDataSource(mediaFile.getAbsolutePath());
            }
            int trackCount = extractor.getTrackCount();
            int chosenTrack = -1;
            String chosenMime = "";
            boolean foundKorean = false;

            for (int i = 0; i < trackCount; i++) {
                MediaFormat fmt = extractor.getTrackFormat(i);
                String mime = fmt.containsKey(MediaFormat.KEY_MIME)
                    ? fmt.getString(MediaFormat.KEY_MIME)
                    : "";
                if (!isSupportedEmbeddedTextSubtitleMime(mime)) continue;
                String lang = fmt.containsKey(MediaFormat.KEY_LANGUAGE)
                    ? fmt.getString(MediaFormat.KEY_LANGUAGE)
                    : "";
                String langLower = lang != null ? lang.trim().toLowerCase(Locale.ROOT) : "";
                boolean isKoLang = "ko".equals(langLower) || "kor".equals(langLower) || "kr".equals(langLower) || "korean".equals(langLower);
                if (isKoLang) {
                    foundKorean = true;
                    continue;
                }
                if (chosenTrack < 0) {
                    chosenTrack = i;
                    chosenMime = mime != null ? mime.toLowerCase(Locale.ROOT) : "";
                }
            }

            if (foundKorean && !forceRetranslate) {
                return new EmbeddedExtractionResult(true, Collections.emptyList());
            }
            if (chosenTrack < 0) {
                return new EmbeddedExtractionResult(false, Collections.emptyList());
            }

            extractor.selectTrack(chosenTrack);
            List<SubtitleCue> cues = new ArrayList<>();
            ByteBuffer buf = ByteBuffer.allocate(65536);
            int maxSamples = 12000;
            int count = 0;
            while (count < maxSamples) {
                buf.clear();
                int size = extractor.readSampleData(buf, 0);
                if (size < 0) break;
                long sampleTimeUs = extractor.getSampleTime();
                long durationUs = 0L;
                try {
                    durationUs = extractor.getSampleSize() > 0 ? 0L : 0L;
                } catch (Throwable ignored) {}
                byte[] bytes = new byte[size];
                buf.position(0);
                buf.get(bytes, 0, size);
                String text = decodeEmbeddedSubtitleSample(bytes, chosenMime);
                if (!text.isEmpty() && sampleTimeUs >= 0L) {
                    long startMs = sampleTimeUs / 1000L;
                    long endMs = durationUs > 0L ? (startMs + durationUs / 1000L) : (startMs + 3000L);
                    cues.add(new SubtitleCue(startMs, endMs, text));
                }
                count++;
                if (!extractor.advance()) break;
            }
            // Clamp overlapping default end times to next cue's startMs
            for (int i = 0; i + 1 < cues.size(); i++) {
                SubtitleCue cur = cues.get(i);
                SubtitleCue next = cues.get(i + 1);
                if (cur.endMs > next.startMs && next.startMs > cur.startMs) {
                    cues.set(i, new SubtitleCue(cur.startMs, next.startMs - 40L, cur.text));
                }
            }
            return new EmbeddedExtractionResult(false, cues);
        } catch (Throwable ignored) {
            return new EmbeddedExtractionResult(false, Collections.emptyList());
        } finally {
            if (extractor != null) {
                try { extractor.release(); } catch (Throwable ignored) {}
            }
        }
    }

    private static boolean isSupportedEmbeddedTextSubtitleMime(String mime) {
        if (mime == null || mime.isEmpty()) return false;
        String m = mime.toLowerCase(Locale.ROOT);
        return m.contains("subrip")
            || m.contains("x-ssa")
            || m.contains("x-ass")
            || m.contains("vtt")
            || m.contains("3gpp-tt")
            || m.equals("text/plain");
    }

    private static String decodeEmbeddedSubtitleSample(byte[] bytes, String mime) {
        if (bytes == null || bytes.length == 0) return "";
        int offset = 0;
        int len = bytes.length;
        // 3gpp-tt / tx3g prefixes UTF-8 text with 2-byte big-endian string length
        if (mime.contains("3gpp-tt") && bytes.length >= 2) {
            int strLen = ((bytes[0] & 0xFF) << 8) | (bytes[1] & 0xFF);
            if (strLen > 0 && strLen <= bytes.length - 2) {
                offset = 2;
                len = strLen;
            }
        }
        String raw = new String(bytes, offset, len, StandardCharsets.UTF_8).trim();
        if (mime.contains("ssa") || mime.contains("ass")) {
            // Matroska SSA/ASS packet: ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,Effect,Text
            String[] parts = raw.split(",", 9);
            if (parts.length == 9) {
                raw = parts[8];
            }
            raw = raw.replaceAll("\\{[^}]*\\}", "").replace("\\N", "\n").replace("\\n", "\n");
        }
        return raw.replaceAll("<[^>]+>", "").trim();
    }

    // ==================== Language Detection & File Selection ====================

    public static boolean isLikelyKoreanCues(List<SubtitleCue> cues) {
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
                    if (isHangulChar(c)) hangul++;
                }
            }
        }
        if (letters == 0) return true;
        return ((double) hangul / (double) letters) >= 0.25;
    }

    public static boolean isLineLikelyKorean(String text) {
        if (text == null || text.isEmpty()) return true;
        String plain = text.replaceAll("<[^>]+>", " ").replaceAll("\\{\\\\[^}]+\\}", " ").trim();
        int hangul = 0;
        int letters = 0;
        for (int i = 0; i < plain.length(); i++) {
            char c = plain.charAt(i);
            if (Character.isLetter(c)) {
                letters++;
                if (isHangulChar(c)) hangul++;
            }
        }
        if (letters == 0) return true;
        return ((double) hangul / (double) letters) >= 0.65;
    }

    private static boolean isHangulChar(char c) {
        return (c >= 0xAC00 && c <= 0xD7A3) || (c >= 0x1100 && c <= 0x11FF) || (c >= 0x3130 && c <= 0x318F);
    }

    private static boolean hasKoreanNamedSubtitle(List<File> subs) {
        if (subs == null) return false;
        for (File sf : subs) {
            if (sf != null && sf.isFile() && sf.length() > 0L && KoraMediaVaultManager.isKoreanSubtitleFileNamePublic(sf.getName())) {
                return true;
            }
        }
        return false;
    }

    private static File pickBestSourceSubtitleFile(List<File> subs, boolean forceRetranslate) {
        if (subs == null || subs.isEmpty()) return null;
        File best = null;
        int bestScore = Integer.MIN_VALUE;
        for (File sf : subs) {
            if (sf == null || !sf.isFile() || sf.length() <= 0L) continue;
            String lower = sf.getName().toLowerCase(Locale.ROOT);
            if (!KoraMediaVaultManager.isTranslatableSubtitleFile(lower)) continue;
            boolean isKoNamed = KoraMediaVaultManager.isKoreanSubtitleFileNamePublic(lower);
            if (isKoNamed && forceRetranslate) {
                // Avoid re-translating already generated .ko.srt when original foreign subtitle exists
                continue;
            }
            int score = 0;
            if (lower.endsWith(".srt")) score += 30;
            else if (lower.endsWith(".vtt")) score += 25;
            else if (lower.endsWith(".ass") || lower.endsWith(".ssa")) score += 20;
            else if (lower.endsWith(".lrc")) score += 18;
            else score += 15;
            if (!isKoNamed) score += 50;
            if (score > bestScore) {
                bestScore = score;
                best = sf;
            }
        }
        return best;
    }

    private static String normalizeFolderPrefix(String raw) {
        if (raw == null) return "";
        String norm = raw.trim().replace('\\', '/');
        while (norm.startsWith("/")) norm = norm.substring(1);
        while (norm.endsWith("/")) norm = norm.substring(0, norm.length() - 1);
        return norm;
    }

    private static boolean matchesFolderPrefix(String relPath, String normPrefix) {
        if (normPrefix == null || normPrefix.isEmpty()) return true;
        if (relPath == null) return false;
        String cleanRel = relPath.replace('\\', '/');
        return cleanRel.startsWith(normPrefix + "/") || cleanRel.equals(normPrefix);
    }

    // ==================== Translation Backend Invocation ====================

    private static File resolveTranslationGguf(Context ctx, JSONObject settings, String engine) {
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

    private static String invokeTranslationBackend(
        String engine,
        JSONObject settings,
        String sysPrompt,
        String userPrompt,
        int maxTokens
    ) throws Exception {
        if ("aicore".equals(engine)) {
            String aiRes = RonaSubtitleHostBridge.translateViaAiCoreLightweight(sysPrompt + "\n\n" + userPrompt);
            if (aiRes == null || aiRes.trim().isEmpty()) {
                throw new IllegalStateException("AICore 번역 응답이 비어 있습니다");
            }
            return aiRes;
        }
        if ("remote_api".equals(engine)) {
            String apiUrl = settings.optString("remoteApiBaseUrl", "").trim();
            String apiKey = settings.optString("remoteApiKey", "").trim();
            String apiModel = settings.optString("remoteApiModel", "").trim();
            if (apiUrl.isEmpty()) {
                throw new IllegalStateException("원격 API 주소가 설정되지 않았습니다");
            }
            return callOpenAiChat(
                normalizeChatEndpoint(apiUrl),
                apiKey,
                apiModel.isEmpty() ? "gpt-4o-mini" : apiModel,
                sysPrompt,
                userPrompt,
                maxTokens
            );
        }
        String endpoint = RonaSubtitleHostBridge.getLocalLlamaCompletionsUrl();
        String token = RonaSubtitleHostBridge.getLocalLlamaBearerToken();
        if (endpoint == null || endpoint.trim().isEmpty()) {
            throw new IllegalStateException("로컬 번역 서버에 연결할 수 없습니다");
        }
        return callOpenAiChat(endpoint, token, "subtitle-local", sysPrompt, userPrompt, maxTokens);
    }

    private static String normalizeChatEndpoint(String baseUrl) {
        String clean = baseUrl.trim().replaceAll("/+$", "");
        if (clean.endsWith("/chat/completions")) return clean;
        if (clean.endsWith("/v1")) return clean + "/chat/completions";
        return clean + "/v1/chat/completions";
    }

    private static String callOpenAiChat(
        String completionsUrl,
        String bearerKey,
        String model,
        String sysPrompt,
        String userContent,
        int maxTokens
    ) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(completionsUrl).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(90_000);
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
            body.put("max_tokens", Math.max(128, maxTokens));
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

    private static String cleanTranslationOutput(String raw) {
        if (raw == null) return "";
        String out = raw.replaceAll("(?s)<think>.*?</think>", "").trim();
        if ((out.startsWith("\"") && out.endsWith("\"")) || (out.startsWith("'") && out.endsWith("'"))) {
            out = out.substring(1, out.length() - 1).trim();
        }
        return out;
    }

    public static String formatSrtTimestamp(long totalMs) {
        long safe = Math.max(0L, totalMs);
        long ms = safe % 1000L;
        long totalSec = safe / 1000L;
        long sec = totalSec % 60L;
        long totalMin = totalSec / 60L;
        long min = totalMin % 60L;
        long hr = totalMin / 60L;
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", hr, min, sec, ms);
    }

    public static String buildStandardSrtContent(List<SubtitleCue> cues) {
        StringBuilder sb = new StringBuilder(Math.max(1, cues.size()) * 72);
        for (int i = 0; i < cues.size(); i++) {
            SubtitleCue c = cues.get(i);
            sb.append(i + 1).append('\n');
            sb.append(formatSrtTimestamp(c.startMs))
                .append(" --> ")
                .append(formatSrtTimestamp(c.endMs))
                .append('\n');
            sb.append(c.text != null ? c.text.trim() : "").append("\n\n");
        }
        return sb.toString();
    }
}
