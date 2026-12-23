package com.korastudio.app;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.webkit.MimeTypeMap;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import androidx.core.content.FileProvider;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Manages RONA's private media vault (`rona_vault/media/<id>/` + `.nomedia`),
 * read-compatibility with legacy `kora_vault/media/<id>/`, playlists, playback settings,
 * post-import `.zip` cleanup helpers, `FileProvider` external player handoff,
 * and HTTP 206 Partial Content Range streaming for large video seeking.
 */
public final class KoraMediaVaultManager {
    private static final String REGISTRY_FILE_NAME = "rona_media_registry_v1.json";
    private static final String PLAYLISTS_FILE_NAME = "rona_media_playlists_v1.json";
    private static final String SETTINGS_FILE_NAME = "rona_media_settings_v1.json";
    private static final String THUMB_CACHE_FILE = ".rona_thumb.jpg";
    private static final String ITEM_META_FILE = ".rona_media_meta.json";

    private static final Object STATE_LOCK = new Object();

    private static final Set<String> VIDEO_EXTENSIONS = new HashSet<>(Arrays.asList(
        "mp4", "mkv", "webm", "avi", "wmv", "mov", "m4v", "flv", "ts", "m2ts", "mpg", "mpeg", "3gp", "ogv",
        "mts", "m2v", "tp", "trp", "rmvb", "rm", "asf", "divx", "f4v", "vob", "ifo", "3g2", "3gpp",
        "mxf", "dv", "dat", "nsv", "amv", "mp2v", "mpv2", "ogm"
    ));

    private static final Set<String> AUDIO_EXTENSIONS = new HashSet<>(Arrays.asList(
        "mp3", "flac", "wav", "ogg", "m4a", "aac", "opus", "wma", "aiff", "alac",
        "aif", "aifc", "m4b", "m4p", "m4r", "mka", "ape", "tta", "wv", "tak", "dsf", "dff",
        "amr", "awb", "ac3", "eac3", "dts", "mp2", "mpa", "mp1", "spx", "caf",
        "mid", "midi", "rmi", "mpc", "au", "snd", "ra", "voc"
    ));

    private static final Set<String> SUBTITLE_EXTENSIONS = new HashSet<>(Arrays.asList(
        "srt", "ass", "ssa", "vtt", "smi", "sub", "lrc", "sbv", "ttml", "dfxp"
    ));

    private static final Set<String> IMAGE_EXTENSIONS = new HashSet<>(Arrays.asList(
        "jpg", "jpeg", "png", "webp", "gif", "avif", "bmp", "heic", "heif", "jfif", "tif", "tiff", "svg"
    ));

    private static final Set<String> TEXT_EXTENSIONS = new HashSet<>(Arrays.asList(
        "txt", "md", "nfo", "cue", "log", "html", "htm"
    ));

    private static final Set<String> PDF_EXTENSIONS = new HashSet<>(Collections.singletonList(
        "pdf"
    ));

    private static final Set<String> ARCHIVE_EXTENSIONS = new HashSet<>(Collections.singletonList(
        "zip"
    ));

    private static final Set<String> MMR_SKIP_EXTENSIONS = new HashSet<>(Arrays.asList(
        "tta", "ape", "wv", "tak", "dsf", "dff", "ra", "voc", "rm", "rmvb",
        "nsv", "amv", "ifo", "mpc", "spx", "mid", "midi", "rmi"
    ));

    public static final class SourceZipRef {
        public final String token;
        public final Uri uri;
        public final String resolvedPath;
        public final String displayName;
        public final long sizeBytes;

        SourceZipRef(String token, Uri uri, String resolvedPath, String displayName, long sizeBytes) {
            this.token = token;
            this.uri = uri;
            this.resolvedPath = resolvedPath;
            this.displayName = displayName;
            this.sizeBytes = sizeBytes;
        }
    }

    private static final Map<String, SourceZipRef> PENDING_SOURCE_ZIPS = new ConcurrentHashMap<>();

    // Embedded Loopback HTTP 206 Range Server
    private static final Object HTTP_LOCK = new Object();
    private static volatile ServerSocket sRangeServerSocket = null;
    private static volatile int sRangeServerPort = 0;
    private static volatile String sRangeAuthToken = "";
    private static volatile Context sAppContext = null;
    private static final ExecutorService HTTP_POOL = newBoundedHttpPool();

    private static ExecutorService newBoundedHttpPool() {
        final AtomicInteger seq = new AtomicInteger(1);
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
            16, 16, 60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>(64),
            r -> {
                Thread t = new Thread(r, "rona-media-http-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.CallerRunsPolicy()
        );
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static Bitmap decodeSampledBitmap(File file, int targetMaxSide) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
        int sample = 1;
        if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            while ((bounds.outWidth / (sample * 2)) >= targetMaxSide || (bounds.outHeight / (sample * 2)) >= targetMaxSide) {
                sample *= 2;
            }
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        opts.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeFile(file.getAbsolutePath(), opts);
    }

    static {
        ensureSubtitleBridgeRegistered();
    }

    public static void ensureSubtitleBridgeRegistered() {
        RonaSubtitleHostBridge.setMediaSettingsProvider(new RonaSubtitleHostBridge.MediaSettingsProvider() {
            @Override
            public JSONObject getMediaSettings(Context ctx) {
                return KoraMediaVaultManager.getSettings(ctx);
            }
            @Override
            public File getKoSrtFileForMedia(File mediaFile) {
                return KoraMediaVaultManager.getKoSrtFileForMedia(mediaFile);
            }
        });
    }

    private KoraMediaVaultManager() {}

    public static File getRonaVaultMediaDir(Context ctx) {
        File dir = RonaVaultContract.getKoraVaultSubDir(ctx, RonaVaultContract.KORA_VAULT_MEDIA_SUBDIR);
        if (dir != null) {
            RonaVaultContract.ensureNoMediaSilent(dir);
            return dir;
        }
        if (ctx == null) return null;
        File fallback = new File(new File(ctx.getFilesDir(), RonaVaultContract.RONA_VAULT_DIR), RonaVaultContract.KORA_VAULT_MEDIA_SUBDIR);
        RonaVaultContract.ensureNoMediaSilent(fallback.getParentFile());
        RonaVaultContract.ensureNoMediaSilent(fallback);
        return fallback;
    }

    public static File getLegacyKoraVaultMediaDir(Context ctx) {
        return RonaVaultContract.getLegacyKoraVaultSubDir(ctx, RonaVaultContract.KORA_VAULT_MEDIA_SUBDIR);
    }

    public static File getRonaVaultAsrModelsDir(Context ctx) {
        File dir = RonaVaultContract.getKoraVaultSubDir(ctx, RonaVaultContract.KORA_VAULT_ASR_MODELS_SUBDIR);
        if (dir != null) {
            RonaVaultContract.ensureNoMediaSilent(dir);
            return dir;
        }
        if (ctx == null) return null;
        File fallback = new File(new File(ctx.getFilesDir(), RonaVaultContract.RONA_VAULT_DIR), RonaVaultContract.KORA_VAULT_ASR_MODELS_SUBDIR);
        RonaVaultContract.ensureNoMediaSilent(fallback.getParentFile());
        RonaVaultContract.ensureNoMediaSilent(fallback);
        return fallback;
    }

    public static void ensureNoMediaRecursive(File dir) {
        ensureNoMediaRecursiveInternal(dir, new HashSet<String>());
    }

    private static void ensureNoMediaRecursiveInternal(File dir, Set<String> visitedDirs) {
        if (dir == null || !dir.isDirectory()) return;
        try {
            String canon = dir.getCanonicalPath();
            if (!visitedDirs.add(canon)) return;
        } catch (Throwable ignored) {}
        RonaVaultContract.ensureNoMediaSilent(dir);
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            String name = child.getName();
            if (child.isDirectory() && !name.startsWith(".") && !"__MACOSX".equals(name)) {
                ensureNoMediaRecursiveInternal(child, visitedDirs);
            }
        }
    }

    public static boolean isVideoExtension(String fileName) {
        String ext = getExtensionLower(fileName);
        return !ext.isEmpty() && VIDEO_EXTENSIONS.contains(ext);
    }

    public static boolean isAudioExtension(String fileName) {
        String ext = getExtensionLower(fileName);
        return !ext.isEmpty() && AUDIO_EXTENSIONS.contains(ext);
    }

    public static boolean isMediaFile(String fileName) {
        return isVideoExtension(fileName) || isAudioExtension(fileName);
    }

    public static boolean isSubtitleFile(String fileName) {
        String ext = getExtensionLower(fileName);
        return !ext.isEmpty() && SUBTITLE_EXTENSIONS.contains(ext);
    }

    public static boolean isImageExtension(String fileName) {
        String ext = getExtensionLower(fileName);
        return !ext.isEmpty() && IMAGE_EXTENSIONS.contains(ext);
    }

    public static boolean isTextDocumentExtension(String fileName) {
        String ext = getExtensionLower(fileName);
        return !ext.isEmpty() && TEXT_EXTENSIONS.contains(ext);
    }

    public static boolean isPdfExtension(String fileName) {
        String ext = getExtensionLower(fileName);
        return !ext.isEmpty() && PDF_EXTENSIONS.contains(ext);
    }

    public static boolean isArchiveExtension(String fileName) {
        String ext = getExtensionLower(fileName);
        return !ext.isEmpty() && ARCHIVE_EXTENSIONS.contains(ext);
    }

    public static String classifyAttachmentKind(String fileName) {
        if (isImageExtension(fileName)) return "image";
        if (isTextDocumentExtension(fileName)) return "text";
        if (isPdfExtension(fileName)) return "pdf";
        if (isArchiveExtension(fileName)) return "archive";
        return "other";
    }

    private static String getExtensionLower(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return "";
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    public static String stripExtension(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static final Set<String> SUBTITLE_LANG_SUFFIXES = new HashSet<>(Arrays.asList(
        "ko", "kr", "kor", "korean", "ko-kr", "ko_kr",
        "en", "eng", "english", "en-us", "en_us", "en-gb", "en_gb",
        "ja", "jp", "jpn", "japanese", "ja-jp", "ja_jp",
        "zh", "cn", "zho", "chs", "cht", "zh-cn", "zh-tw", "zh_cn", "zh_tw",
        "es", "fr", "de", "ru", "pt", "vi", "th", "id",
        "forced", "sdh", "cc", "default", "hi", "sub", "subs"
    ));

    /**
     * Strips subtitle extension, trailing language/track tags, and optional embedded media
     * extensions (e.g. "ep01.ko.srt", "01.wav.vtt", "01.wav.ja.vtt", "01.ja.wav.vtt" -> "01")
     * so external subtitles match their corresponding media track across formats.
     */
    public static String normalizeSubtitleStem(String fileName) {
        String stem = stripExtension(fileName).trim();
        boolean strippedMediaExt = false;
        int strippedLangCount = 0;
        for (int pass = 0; pass < 4; pass++) {
            int dot = stem.lastIndexOf('.');
            if (dot <= 0 || dot >= stem.length() - 1) break;
            String suffix = stem.substring(dot + 1).trim().toLowerCase(Locale.ROOT);
            if (strippedLangCount < 2 && SUBTITLE_LANG_SUFFIXES.contains(suffix)) {
                stem = stem.substring(0, dot).trim();
                strippedLangCount++;
            } else if (!strippedMediaExt
                && (VIDEO_EXTENSIONS.contains(suffix) || AUDIO_EXTENSIONS.contains(suffix))) {
                stem = stem.substring(0, dot).trim();
                strippedMediaExt = true;
            } else {
                break;
            }
        }
        return stem;
    }

    public static boolean isKoreanSubtitleFileNamePublic(String fileName) {
        return isKoreanSubtitleFileName(fileName);
    }

    public static boolean isTranslatableSubtitleFile(String fileName) {
        String ext = getExtensionLower(fileName);
        return "srt".equals(ext)
            || "vtt".equals(ext)
            || "ass".equals(ext)
            || "ssa".equals(ext)
            || "lrc".equals(ext)
            || "sbv".equals(ext)
            || "ttml".equals(ext)
            || "dfxp".equals(ext);
    }

    /**
     * Computes a redundant single top-level wrapper directory shared by all relative paths
     * (e.g. ZIP archives extracted as "PackTitle/Season1/01.mp4"), returning "" if files sit at root
     * or span multiple top-level folders.
     */
    public static String computeCommonWrapperFolder(List<String> relPaths) {
        if (relPaths == null || relPaths.isEmpty()) return "";
        String candidate = null;
        for (String rel : relPaths) {
            if (rel == null || rel.isEmpty()) return "";
            String norm = rel.replace('\\', '/');
            int slash = norm.indexOf('/');
            if (slash <= 0) return "";
            String top = norm.substring(0, slash);
            if (candidate == null) {
                candidate = top;
            } else if (!candidate.equals(top)) {
                return "";
            }
        }
        return candidate != null ? candidate : "";
    }

    public static String extractDirPath(String relPath) {
        if (relPath == null || relPath.isEmpty()) return "";
        String norm = relPath.replace('\\', '/');
        int slash = norm.lastIndexOf('/');
        return slash > 0 ? norm.substring(0, slash) : "";
    }

    public static String stripWrapperFolder(String dirPath, String wrapperFolder) {
        if (dirPath == null || dirPath.isEmpty()) return "";
        if (wrapperFolder == null || wrapperFolder.isEmpty()) return dirPath;
        if (dirPath.equals(wrapperFolder)) return "";
        String prefix = wrapperFolder + "/";
        if (dirPath.startsWith(prefix)) {
            return dirPath.substring(prefix.length());
        }
        return dirPath;
    }

    private static boolean isKoreanSubtitleFileName(String fileName) {
        if (fileName == null || !isSubtitleFile(fileName)) return false;
        String stem = stripExtension(fileName).trim().toLowerCase(Locale.ROOT);
        for (int pass = 0; pass < 2; pass++) {
            int dot = stem.lastIndexOf('.');
            if (dot <= 0 || dot >= stem.length() - 1) return false;
            String suffix = stem.substring(dot + 1).trim();
            if ("ko".equals(suffix)
                || "kr".equals(suffix)
                || "kor".equals(suffix)
                || "korean".equals(suffix)
                || "ko-kr".equals(suffix)
                || "ko_kr".equals(suffix)) {
                return true;
            }
            if (VIDEO_EXTENSIONS.contains(suffix) || AUDIO_EXTENSIONS.contains(suffix)) {
                stem = stem.substring(0, dot).trim();
            } else {
                return false;
            }
        }
        return false;
    }

    public static File getKoSrtFileForMedia(File mediaFile) {
        if (mediaFile == null) return null;
        File parent = mediaFile.getParentFile();
        String base = stripExtension(mediaFile.getName());
        return new File(parent, base + ".ko.srt");
    }

    public static String guessMediaMimeType(String fileName) {
        String ext = getExtensionLower(fileName);
        switch (ext) {
            // Video
            case "mp4":
            case "m4v":
            case "f4v":
                return "video/mp4";
            case "mkv":
                return "video/x-matroska";
            case "webm":
                return "video/webm";
            case "avi":
            case "divx":
                return "video/x-msvideo";
            case "wmv":
                return "video/x-ms-wmv";
            case "asf":
                return "video/x-ms-asf";
            case "mov":
                return "video/quicktime";
            case "flv":
                return "video/x-flv";
            case "ts":
            case "m2ts":
            case "mts":
            case "tp":
            case "trp":
                return "video/mp2t";
            case "mpg":
            case "mpeg":
            case "m2v":
            case "mp2v":
            case "mpv2":
            case "vob":
            case "dat":
                return "video/mpeg";
            case "3gp":
            case "3gpp":
                return "video/3gpp";
            case "3g2":
                return "video/3gpp2";
            case "ogv":
            case "ogm":
                return "video/ogg";
            case "rm":
            case "rmvb":
                return "application/vnd.rn-realmedia-vbr";
            case "mxf":
                return "application/mxf";
            case "dv":
                return "video/x-dv";
            case "nsv":
                return "video/x-nsv";
            case "amv":
            case "ifo":
                return "video/*";
            // Audio
            case "mp3":
            case "mp2":
            case "mp1":
            case "mpa":
                return "audio/mpeg";
            case "flac":
                return "audio/flac";
            case "wav":
                return "audio/wav";
            case "ogg":
            case "spx":
                return "audio/ogg";
            case "opus":
                return "audio/opus";
            case "m4a":
            case "m4b":
            case "m4p":
            case "m4r":
            case "alac":
                return "audio/mp4";
            case "aac":
                return "audio/aac";
            case "wma":
                return "audio/x-ms-wma";
            case "aiff":
            case "aif":
            case "aifc":
                return "audio/aiff";
            case "mka":
                return "audio/x-matroska";
            case "ape":
                return "audio/x-ape";
            case "tta":
                return "audio/x-tta";
            case "wv":
                return "audio/x-wavpack";
            case "tak":
                return "audio/x-tak";
            case "dsf":
            case "dff":
                return "audio/x-dsf";
            case "amr":
                return "audio/amr";
            case "awb":
                return "audio/amr-wb";
            case "ac3":
                return "audio/ac3";
            case "eac3":
                return "audio/eac3";
            case "dts":
                return "audio/vnd.dts";
            case "caf":
                return "audio/x-caf";
            case "mid":
            case "midi":
            case "rmi":
                return "audio/midi";
            case "mpc":
                return "audio/x-musepack";
            case "au":
            case "snd":
                return "audio/basic";
            case "ra":
                return "audio/x-pn-realaudio";
            case "voc":
                return "audio/x-voc";
            // Subtitles & lyrics
            case "srt":
                return "application/x-subrip";
            case "vtt":
                return "text/vtt";
            case "ass":
            case "ssa":
                return "text/x-ssa";
            case "smi":
                return "application/smil+xml";
            case "ttml":
            case "dfxp":
                return "application/ttml+xml";
            case "lrc":
            case "sbv":
            case "sub":
                return "text/plain; charset=utf-8";
            // Images
            case "jpg":
            case "jpeg":
            case "jfif":
                return "image/jpeg";
            case "png":
                return "image/png";
            case "webp":
                return "image/webp";
            case "gif":
                return "image/gif";
            case "avif":
                return "image/avif";
            case "bmp":
                return "image/bmp";
            case "heic":
                return "image/heic";
            case "heif":
                return "image/heif";
            case "tif":
            case "tiff":
                return "image/tiff";
            case "svg":
                return "image/svg+xml";
            // Documents & archives
            case "pdf":
                return "application/pdf";
            case "zip":
                return "application/zip";
            case "html":
            case "htm":
                return "text/html; charset=utf-8";
            case "md":
                return "text/markdown; charset=utf-8";
            case "txt":
            case "nfo":
            case "cue":
            case "log":
                return "text/plain; charset=utf-8";
            default:
                if (isAudioExtension(fileName)) return "audio/*";
                if (isVideoExtension(fileName)) return "video/*";
                if (isImageExtension(fileName)) return "image/*";
                if (!ext.isEmpty()) {
                    try {
                        String sysMime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                        if (sysMime != null && !sysMime.trim().isEmpty()) {
                            return sysMime;
                        }
                    } catch (Throwable ignored) {}
                }
                return "application/octet-stream";
        }
    }

    public static String registerPendingSourceZip(Uri uri, String resolvedPath, String displayName, long sizeBytes) {
        String token = "sz_" + System.currentTimeMillis() + "_" + UUID.randomUUID().toString().substring(0, 8);
        PENDING_SOURCE_ZIPS.put(token, new SourceZipRef(token, uri, resolvedPath, displayName, sizeBytes));
        if (PENDING_SOURCE_ZIPS.size() > 32) {
            String firstKey = PENDING_SOURCE_ZIPS.keySet().iterator().next();
            if (firstKey != null && !firstKey.equals(token)) {
                PENDING_SOURCE_ZIPS.remove(firstKey);
            }
        }
        return token;
    }

    public static JSONObject deletePendingSourceZip(Context ctx, String token, String directPath) {
        JSONObject out = new JSONObject();
        boolean deleted = false;
        String msg = "원본 ZIP 파일을 삭제할 권한이 없거나 이미 삭제되었습니다.";
        try {
            SourceZipRef ref = (token != null && !token.isEmpty()) ? PENDING_SOURCE_ZIPS.remove(token) : null;
            String candidatePath = (directPath != null && !directPath.trim().isEmpty())
                ? directPath.trim()
                : (ref != null ? ref.resolvedPath : null);
            if (candidatePath != null && !candidatePath.isEmpty()) {
                File f = new File(candidatePath);
                if (f.isFile() && f.getName().toLowerCase(Locale.ROOT).endsWith(".zip")) {
                    if (f.delete()) {
                        deleted = true;
                        msg = "원본 ZIP 파일을 삭제했습니다.";
                    }
                }
            }
            if (!deleted && ref != null && ref.uri != null && ctx != null) {
                try {
                    if (DocumentsContract.deleteDocument(ctx.getContentResolver(), ref.uri)) {
                        deleted = true;
                        msg = "원본 ZIP 파일을 삭제했습니다.";
                    }
                } catch (Throwable uriErr) {
                    msg = "문서 공급자에서 삭제를 허용하지 않았습니다. 파일 앱에서 직접 삭제해 주세요.";
                }
            }
            out.put("ok", true);
            out.put("deleted", deleted);
            out.put("message", msg);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("deleted", false);
                out.put("message", "원본 ZIP 삭제 중 오류: " + e.getMessage());
            } catch (Exception ignored) {}
        }
        return out;
    }

    // ==================== Settings & Playlists Persistence ====================

    public static JSONObject getSettings(Context ctx) {
        synchronized (STATE_LOCK) {
            JSONObject defaults = buildDefaultSettings();
            if (ctx == null) return defaults;
            File f = new File(ctx.getFilesDir(), SETTINGS_FILE_NAME);
            if (!f.isFile()) return defaults;
            try {
                JSONObject saved = new JSONObject(readUtf8File(f));
                return mergeSettings(defaults, saved);
            } catch (Exception ignored) {
                return defaults;
            }
        }
    }

    public static JSONObject saveSettingsPatch(Context ctx, JSONObject patch) {
        synchronized (STATE_LOCK) {
            JSONObject current = getSettings(ctx);
            JSONObject merged = mergeSettings(current, patch);
            if (ctx != null) {
                writeUtf8FileAtomic(new File(ctx.getFilesDir(), SETTINGS_FILE_NAME), merged.toString());
            }
            return merged;
        }
    }

    private static JSONObject buildDefaultSettings() {
        JSONObject o = new JSONObject();
        try {
            o.put("koSubtitleEnabled", false);
            o.put("sourceLanguage", "auto");
            o.put("lookAheadSec", 12);
            o.put("translationEngine", "translategemma");
            o.put("translationContextSize", 768);
            o.put("translateGemmaModelPath", "");
            o.put("uncensoredGgufModelPath", "");
            o.put("remoteApiBaseUrl", "");
            o.put("remoteApiKey", "");
            o.put("remoteApiModel", "");
            o.put("doubleTapSeekSec", 10);
            o.put("longPressSpeed", 2.0);
            o.put("seekSensitivity", 1.0);
            o.put("verticalSensitivity", 1.0);
            o.put("subtitleFontSizeSp", 18);
            o.put("subtitleBottomMarginDp", 48);
            o.put("backgroundPlayForAudio", true);
            o.put("backgroundPlayForVideo", false);
            o.put("autoRestoreMainLlmOnExit", false);
        } catch (Exception ignored) {}
        return o;
    }

    private static JSONObject mergeSettings(JSONObject base, JSONObject patch) {
        JSONObject out = new JSONObject();
        try {
            JSONArray names = base.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    String k = names.getString(i);
                    out.put(k, base.get(k));
                }
            }
            if (patch != null) {
                if (patch.has("koSubtitleEnabled")) out.put("koSubtitleEnabled", patch.optBoolean("koSubtitleEnabled", false));
                if (patch.has("sourceLanguage")) {
                    String lang = patch.optString("sourceLanguage", "auto");
                    if (Arrays.asList("auto", "ja", "en", "zh", "ko").contains(lang)) {
                        out.put("sourceLanguage", lang);
                    }
                }
                if (patch.has("lookAheadSec")) {
                    int sec = Math.max(8, Math.min(20, patch.optInt("lookAheadSec", 12)));
                    out.put("lookAheadSec", sec);
                }
                if (patch.has("translationEngine")) {
                    String eng = patch.optString("translationEngine", "translategemma");
                    if (Arrays.asList("translategemma", "uncensored_gguf", "remote_api", "aicore").contains(eng)) {
                        out.put("translationEngine", eng);
                    }
                }
                if (patch.has("translationContextSize")) {
                    int nCtx = Math.max(512, Math.min(1024, patch.optInt("translationContextSize", 768)));
                    out.put("translationContextSize", nCtx);
                }
                if (patch.has("translateGemmaModelPath")) out.put("translateGemmaModelPath", patch.optString("translateGemmaModelPath", ""));
                if (patch.has("uncensoredGgufModelPath")) out.put("uncensoredGgufModelPath", patch.optString("uncensoredGgufModelPath", ""));
                if (patch.has("remoteApiBaseUrl")) out.put("remoteApiBaseUrl", patch.optString("remoteApiBaseUrl", ""));
                if (patch.has("remoteApiKey")) out.put("remoteApiKey", patch.optString("remoteApiKey", ""));
                if (patch.has("remoteApiModel")) out.put("remoteApiModel", patch.optString("remoteApiModel", ""));
                if (patch.has("doubleTapSeekSec")) {
                    out.put("doubleTapSeekSec", Math.max(3, Math.min(60, patch.optInt("doubleTapSeekSec", 10))));
                }
                if (patch.has("longPressSpeed")) {
                    double spd = patch.optDouble("longPressSpeed", 2.0);
                    if (Double.isNaN(spd) || spd < 1.25) spd = 2.0;
                    out.put("longPressSpeed", Math.min(4.0, spd));
                }
                if (patch.has("seekSensitivity")) {
                    double s = patch.optDouble("seekSensitivity", 1.0);
                    out.put("seekSensitivity", Double.isNaN(s) ? 1.0 : Math.max(0.3, Math.min(3.0, s)));
                }
                if (patch.has("verticalSensitivity")) {
                    double v = patch.optDouble("verticalSensitivity", 1.0);
                    out.put("verticalSensitivity", Double.isNaN(v) ? 1.0 : Math.max(0.3, Math.min(3.0, v)));
                }
                if (patch.has("subtitleFontSizeSp")) {
                    out.put("subtitleFontSizeSp", Math.max(12, Math.min(34, patch.optInt("subtitleFontSizeSp", 18))));
                }
                if (patch.has("subtitleBottomMarginDp")) {
                    out.put("subtitleBottomMarginDp", Math.max(16, Math.min(140, patch.optInt("subtitleBottomMarginDp", 48))));
                }
                if (patch.has("backgroundPlayForAudio")) out.put("backgroundPlayForAudio", patch.optBoolean("backgroundPlayForAudio", true));
                if (patch.has("backgroundPlayForVideo")) out.put("backgroundPlayForVideo", patch.optBoolean("backgroundPlayForVideo", false));
                if (patch.has("autoRestoreMainLlmOnExit")) out.put("autoRestoreMainLlmOnExit", patch.optBoolean("autoRestoreMainLlmOnExit", false));
            }
        } catch (Exception ignored) {}
        return out;
    }

    public static JSONArray getPlaylists(Context ctx) {
        synchronized (STATE_LOCK) {
            if (ctx == null) return new JSONArray();
            File f = new File(ctx.getFilesDir(), PLAYLISTS_FILE_NAME);
            if (!f.isFile()) return new JSONArray();
            try {
                return new JSONArray(readUtf8File(f));
            } catch (Exception ignored) {
                return new JSONArray();
            }
        }
    }

    public static JSONArray savePlaylists(Context ctx, JSONArray playlists) {
        synchronized (STATE_LOCK) {
            JSONArray safe = playlists != null ? playlists : new JSONArray();
            if (ctx != null) {
                writeUtf8FileAtomic(new File(ctx.getFilesDir(), PLAYLISTS_FILE_NAME), safe.toString());
            }
            return safe;
        }
    }

    // ==================== Vault Scanning, Registration & Resume State ====================

    private static JSONObject loadRegistryMap(Context ctx) {
        if (ctx == null) return new JSONObject();
        File f = new File(ctx.getFilesDir(), REGISTRY_FILE_NAME);
        if (!f.isFile()) return new JSONObject();
        try {
            return new JSONObject(readUtf8File(f));
        } catch (Exception ignored) {
            return new JSONObject();
        }
    }

    private static void saveRegistryMap(Context ctx, JSONObject reg) {
        if (ctx == null || reg == null) return;
        writeUtf8FileAtomic(new File(ctx.getFilesDir(), REGISTRY_FILE_NAME), reg.toString());
    }

    public static void updateResumeProgress(Context ctx, String itemId, int trackIndex, long positionMs) {
        if (ctx == null || itemId == null || itemId.isEmpty()) return;
        synchronized (STATE_LOCK) {
            try {
                JSONObject reg = loadRegistryMap(ctx);
                JSONObject entry = reg.optJSONObject(itemId);
                if (entry == null) entry = new JSONObject();
                entry.put("resumeTrackIndex", Math.max(0, trackIndex));
                entry.put("resumePositionMs", Math.max(0L, positionMs));
                entry.put("lastPlayedAt", System.currentTimeMillis());
                JSONObject trackPos = entry.optJSONObject("trackPositions");
                if (trackPos == null) trackPos = new JSONObject();
                trackPos.put(String.valueOf(Math.max(0, trackIndex)), Math.max(0L, positionMs));
                entry.put("trackPositions", trackPos);
                reg.put(itemId, entry);
                saveRegistryMap(ctx, reg);
            } catch (Exception ignored) {}
        }
    }

    public static File resolveVaultItemDir(Context ctx, String itemId) {
        if (ctx == null || itemId == null) return null;
        String rawTrimmed = itemId.trim();
        if (rawTrimmed.isEmpty()
            || ".".equals(rawTrimmed)
            || "..".equals(rawTrimmed)
            || rawTrimmed.indexOf('/') >= 0
            || rawTrimmed.indexOf('\\') >= 0
            || rawTrimmed.indexOf('\0') >= 0) {
            return null;
        }
        File internalBase = ctx.getFilesDir();
        File[] candidateRoots = new File[] {
            getRonaVaultMediaDir(ctx),
            getLegacyKoraVaultMediaDir(ctx),
            internalBase != null ? new File(new File(internalBase, RonaVaultContract.RONA_VAULT_DIR), RonaVaultContract.KORA_VAULT_MEDIA_SUBDIR) : null,
            internalBase != null ? new File(new File(internalBase, RonaVaultContract.LEGACY_KORA_VAULT_DIR), RonaVaultContract.KORA_VAULT_MEDIA_SUBDIR) : null
        };
        // 1. Exact directory match (supports Korean/Japanese/spaces/brackets copied via PC MTP)
        for (File root : candidateRoots) {
            File matched = resolveChildDirStrictlyInsideRoot(root, rawTrimmed);
            if (matched != null) return matched;
        }
        // 2. Fallback to ASCII-sanitized legacy ID
        String cleanId = sanitizeId(rawTrimmed);
        if (!cleanId.isEmpty() && !cleanId.equals(rawTrimmed)) {
            for (File root : candidateRoots) {
                File matched = resolveChildDirStrictlyInsideRoot(root, cleanId);
                if (matched != null) return matched;
            }
        }
        return null;
    }

    static File resolveChildEntryWithUnicodeFallback(File parentDir, String childName, boolean expectDirectory) {
        if (parentDir == null || !parentDir.isDirectory() || childName == null || childName.isEmpty()) {
            return null;
        }
        File direct = new File(parentDir, childName);
        if (expectDirectory ? direct.isDirectory() : direct.isFile()) {
            return direct;
        }
        String nfc = Normalizer.normalize(childName, Normalizer.Form.NFC);
        if (!nfc.equals(childName)) {
            File nfcFile = new File(parentDir, nfc);
            if (expectDirectory ? nfcFile.isDirectory() : nfcFile.isFile()) {
                return nfcFile;
            }
        }
        String nfd = Normalizer.normalize(childName, Normalizer.Form.NFD);
        if (!nfd.equals(childName)) {
            File nfdFile = new File(parentDir, nfd);
            if (expectDirectory ? nfdFile.isDirectory() : nfdFile.isFile()) {
                return nfdFile;
            }
        }
        File[] children = parentDir.listFiles();
        if (children == null) return null;
        for (File c : children) {
            if (expectDirectory ? !c.isDirectory() : !c.isFile()) continue;
            String cNfc = Normalizer.normalize(c.getName(), Normalizer.Form.NFC);
            if (cNfc.equals(nfc)) {
                return c;
            }
        }
        return null;
    }

    public static File resolveExistingFileWithUnicodeFallback(File target) {
        if (target == null) return null;
        if (target.isFile()) return target;
        File parent = target.getParentFile();
        if (parent == null) return null;
        if (!parent.isDirectory()) {
            parent = resolveExistingDirWithUnicodeFallback(parent);
        }
        if (parent == null || !parent.isDirectory()) return null;
        return resolveChildEntryWithUnicodeFallback(parent, target.getName(), false);
    }

    private static File resolveExistingDirWithUnicodeFallback(File dir) {
        if (dir == null) return null;
        if (dir.isDirectory()) return dir;
        File parent = dir.getParentFile();
        if (parent == null) return null;
        if (!parent.isDirectory()) {
            parent = resolveExistingDirWithUnicodeFallback(parent);
        }
        if (parent == null || !parent.isDirectory()) return null;
        return resolveChildEntryWithUnicodeFallback(parent, dir.getName(), true);
    }

    private static File resolveChildDirStrictlyInsideRoot(File root, String childName) {
        if (root == null || !root.isDirectory() || childName == null || childName.isEmpty()) return null;
        try {
            String rootPrefix = root.getCanonicalPath() + File.separator;
            File cand = resolveChildEntryWithUnicodeFallback(root, childName, true);
            if (cand != null && cand.isDirectory() && cand.getCanonicalPath().startsWith(rootPrefix)) {
                return cand;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static File resolveVaultFile(Context ctx, String itemId, String relPath) {
        if (relPath == null || relPath.trim().isEmpty()) return null;
        File itemDir = resolveVaultItemDir(ctx, itemId);
        if (itemDir == null) return null;
        return resolveRelativeFileStrictlyInsideDir(itemDir, relPath);
    }

    static File resolveRelativeFileStrictlyInsideDir(File baseDir, String relPath) {
        if (baseDir == null || !baseDir.isDirectory() || relPath == null || relPath.trim().isEmpty()) {
            return null;
        }
        try {
            File canonicalBase = baseDir.getCanonicalFile();
            String basePrefix = canonicalBase.getPath() + File.separator;
            String cleanRel = relPath.replace('\\', '/');
            while (cleanRel.startsWith("/")) cleanRel = cleanRel.substring(1);
            if (cleanRel.isEmpty() || cleanRel.indexOf('\0') >= 0) return null;

            File direct = new File(canonicalBase, cleanRel).getCanonicalFile();
            if (direct.getPath().startsWith(basePrefix) && direct.isFile()) {
                return direct;
            }

            // Walk segment-by-segment with NFC/NFD normalization fallback
            String[] segments = cleanRel.split("/");
            File current = canonicalBase;
            for (int i = 0; i < segments.length; i++) {
                String seg = segments[i];
                if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                    return null;
                }
                boolean isLast = (i == segments.length - 1);
                File next = resolveChildEntryWithUnicodeFallback(current, seg, !isLast);
                if (next == null) return null;
                File nextCanon = next.getCanonicalFile();
                if (!nextCanon.getPath().startsWith(basePrefix)) {
                    return null;
                }
                current = nextCanon;
            }
            return current.isFile() ? current : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    public static File resolveTrackFile(Context ctx, String itemId, int trackIndex, String relPath) {
        File itemDir = resolveVaultItemDir(ctx, itemId);
        if (itemDir == null) return null;
        try {
            File canonicalBase = itemDir.getCanonicalFile();
            if (relPath != null && !relPath.trim().isEmpty()) {
                File matched = resolveRelativeFileStrictlyInsideDir(canonicalBase, relPath);
                if (matched != null && matched.isFile()) {
                    return matched;
                }
            }
            List<File> files = collectMediaFilesSorted(canonicalBase);
            if (files.isEmpty()) return null;
            int idx = (trackIndex >= 0 && trackIndex < files.size()) ? trackIndex : 0;
            return files.get(idx);
        } catch (Exception ignored) {
            return null;
        }
    }

    public static List<File> collectMediaFilesSorted(File itemDir) {
        List<File> list = new ArrayList<>();
        collectMediaFilesRecursive(itemDir, list, new HashSet<String>());
        Collections.sort(list, (a, b) -> a.getAbsolutePath().compareToIgnoreCase(b.getAbsolutePath()));
        return list;
    }

    private static void collectMediaFilesRecursive(File dir, List<File> out, Set<String> visitedDirs) {
        if (dir == null || !dir.isDirectory()) return;
        try {
            String canon = dir.getCanonicalPath();
            if (!visitedDirs.add(canon)) return;
        } catch (Throwable ignored) {}
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File c : children) {
            String name = c.getName();
            if (name.startsWith(".") || "__MACOSX".equals(name)) continue;
            if (c.isDirectory()) {
                RonaVaultContract.ensureNoMediaSilent(c);
                collectMediaFilesRecursive(c, out, visitedDirs);
            } else if (c.isFile() && isMediaFile(name)) {
                out.add(c);
            }
        }
    }

    public static List<File> collectSubtitleFilesSorted(File itemDir) {
        List<File> list = new ArrayList<>();
        collectSubtitleFilesRecursive(itemDir, list, new HashSet<String>());
        Collections.sort(list, (a, b) -> a.getAbsolutePath().compareToIgnoreCase(b.getAbsolutePath()));
        return list;
    }

    private static void collectSubtitleFilesRecursive(File dir, List<File> out, Set<String> visitedDirs) {
        if (dir == null || !dir.isDirectory()) return;
        try {
            String canon = dir.getCanonicalPath();
            if (!visitedDirs.add(canon)) return;
        } catch (Throwable ignored) {}
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File c : children) {
            String name = c.getName();
            if (name.startsWith(".") || "__MACOSX".equals(name)) continue;
            if (c.isDirectory()) {
                collectSubtitleFilesRecursive(c, out, visitedDirs);
            } else if (c.isFile() && isSubtitleFile(name)) {
                out.add(c);
            }
        }
    }

    public static List<File> collectAttachmentFilesSorted(File itemDir) {
        List<File> list = new ArrayList<>();
        collectAttachmentFilesRecursive(itemDir, list, new HashSet<String>());
        Collections.sort(list, (a, b) -> a.getAbsolutePath().compareToIgnoreCase(b.getAbsolutePath()));
        return list;
    }

    private static void collectAttachmentFilesRecursive(File dir, List<File> out, Set<String> visitedDirs) {
        if (dir == null || !dir.isDirectory()) return;
        try {
            String canon = dir.getCanonicalPath();
            if (!visitedDirs.add(canon)) return;
        } catch (Throwable ignored) {}
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File c : children) {
            String name = c.getName();
            if (name.startsWith(".") || "__MACOSX".equals(name)) continue;
            if (c.isDirectory()) {
                RonaVaultContract.ensureNoMediaSilent(c);
                collectAttachmentFilesRecursive(c, out, visitedDirs);
            } else if (c.isFile() && !isMediaFile(name) && !isSubtitleFile(name)) {
                out.add(c);
            }
        }
    }

    public static final class SubtitleMatchPlan {
        public final Map<String, List<File>> matchedByMediaCanonicalPath;
        public final List<File> standaloneSubtitles;
        public final int matchedSubtitleCount;

        SubtitleMatchPlan(
            Map<String, List<File>> matchedByMediaCanonicalPath,
            List<File> standaloneSubtitles,
            int matchedSubtitleCount
        ) {
            this.matchedByMediaCanonicalPath = matchedByMediaCanonicalPath;
            this.standaloneSubtitles = standaloneSubtitles;
            this.matchedSubtitleCount = matchedSubtitleCount;
        }
    }

    private static String safeCanonicalPath(File f) {
        if (f == null) return "";
        try {
            return f.getCanonicalPath();
        } catch (Throwable ignored) {
            return f.getAbsolutePath();
        }
    }

    private static String relativeDirSegments(File rootDir, File file) {
        if (file == null) return "";
        File parent = file.getParentFile();
        if (parent == null) return "";
        String rootCanon = safeCanonicalPath(rootDir);
        String parentCanon = safeCanonicalPath(parent);
        if (parentCanon.equals(rootCanon)) return "";
        String prefix = rootCanon + File.separator;
        if (parentCanon.startsWith(prefix)) {
            return parentCanon.substring(prefix.length()).replace('\\', '/');
        }
        return "";
    }

    private static int commonDirPrefixDepth(String dirA, String dirB) {
        if (dirA.isEmpty() || dirB.isEmpty()) return 0;
        String[] segA = dirA.split("/");
        String[] segB = dirB.split("/");
        int limit = Math.min(segA.length, segB.length);
        int common = 0;
        for (int i = 0; i < limit; i++) {
            if (segA[i].equalsIgnoreCase(segB[i])) {
                common++;
            } else {
                break;
            }
        }
        return common;
    }

    /**
     * Automatically matches recursively discovered subtitles to media tracks:
     * 1) Same subfolder + exact or language-stripped filename stem match.
     * 2) Cross-folder stem match, preferring closest shared parent directory when duplicate stems exist.
     * Any unmatched subtitle is preserved in {@code standaloneSubtitles} without loss.
     */
    public static SubtitleMatchPlan matchSubtitles(File rootDir, List<File> mediaFiles, List<File> subtitleFiles) {
        Map<String, List<File>> matched = new LinkedHashMap<>();
        List<File> standalone = new ArrayList<>();
        if (subtitleFiles == null || subtitleFiles.isEmpty()) {
            return new SubtitleMatchPlan(matched, standalone, 0);
        }
        if (mediaFiles == null || mediaFiles.isEmpty()) {
            standalone.addAll(subtitleFiles);
            return new SubtitleMatchPlan(matched, standalone, 0);
        }

        int mCount = mediaFiles.size();
        String[] mediaCanon = new String[mCount];
        String[] mediaParent = new String[mCount];
        String[] mediaRelDir = new String[mCount];
        String[] mediaStem = new String[mCount];
        boolean[] mediaIsVideo = new boolean[mCount];
        for (int i = 0; i < mCount; i++) {
            File mf = mediaFiles.get(i);
            mediaCanon[i] = safeCanonicalPath(mf);
            mediaParent[i] = safeCanonicalPath(mf.getParentFile());
            mediaRelDir[i] = relativeDirSegments(rootDir, mf);
            mediaStem[i] = stripExtension(mf.getName()).trim().toLowerCase(Locale.ROOT);
            mediaIsVideo[i] = isVideoExtension(mf.getName());
        }

        int matchedSubCount = 0;
        for (File sub : subtitleFiles) {
            if (sub == null || !sub.isFile()) continue;
            String subParent = safeCanonicalPath(sub.getParentFile());
            String subRelDir = relativeDirSegments(rootDir, sub);
            String subExactStem = stripExtension(sub.getName()).trim().toLowerCase(Locale.ROOT);
            String subNormStem = normalizeSubtitleStem(sub.getName()).trim().toLowerCase(Locale.ROOT);

            // Pass 1: exact or language-stripped stem match in the SAME subfolder
            List<Integer> sameDirTargets = new ArrayList<>();
            for (int i = 0; i < mCount; i++) {
                if (!subParent.equals(mediaParent[i])) continue;
                if (mediaStem[i].equals(subExactStem) || (!subNormStem.isEmpty() && mediaStem[i].equals(subNormStem))) {
                    sameDirTargets.add(i);
                }
            }

            List<Integer> chosenTargets = new ArrayList<>();
            if (!sameDirTargets.isEmpty()) {
                // Prefer video over audio if both share exact stem in same folder
                for (int idx : sameDirTargets) {
                    if (mediaIsVideo[idx]) chosenTargets.add(idx);
                }
                if (chosenTargets.isEmpty()) {
                    chosenTargets.addAll(sameDirTargets);
                }
            } else {
                // Pass 2: cross-folder stem match, scored by closest common directory prefix
                int bestScore = Integer.MIN_VALUE;
                List<Integer> bestCandidates = new ArrayList<>();
                for (int i = 0; i < mCount; i++) {
                    boolean exact = mediaStem[i].equals(subExactStem);
                    boolean norm = !subNormStem.isEmpty() && mediaStem[i].equals(subNormStem);
                    if (!exact && !norm) continue;
                    int commonDepth = commonDirPrefixDepth(subRelDir, mediaRelDir[i]);
                    int score = commonDepth * 100 + (mediaIsVideo[i] ? 20 : 0) + (exact ? 5 : 0);
                    if (score > bestScore) {
                        bestScore = score;
                        bestCandidates.clear();
                        bestCandidates.add(i);
                    } else if (score == bestScore) {
                        bestCandidates.add(i);
                    }
                }
                chosenTargets.addAll(bestCandidates);
            }

            if (chosenTargets.isEmpty()) {
                standalone.add(sub);
            } else {
                matchedSubCount++;
                for (int idx : chosenTargets) {
                    String key = mediaCanon[idx];
                    List<File> list = matched.get(key);
                    if (list == null) {
                        list = new ArrayList<>();
                        matched.put(key, list);
                    }
                    list.add(sub);
                }
            }
        }

        // Order matched subtitles per track: same folder & Korean subtitles first
        for (Map.Entry<String, List<File>> entry : matched.entrySet()) {
            final String mediaDir = safeCanonicalPath(new File(entry.getKey()).getParentFile());
            Collections.sort(entry.getValue(), (a, b) -> {
                boolean aSame = mediaDir.equals(safeCanonicalPath(a.getParentFile()));
                boolean bSame = mediaDir.equals(safeCanonicalPath(b.getParentFile()));
                if (aSame != bSame) return aSame ? -1 : 1;
                boolean aKo = isKoreanSubtitleFileName(a.getName());
                boolean bKo = isKoreanSubtitleFileName(b.getName());
                if (aKo != bKo) return aKo ? -1 : 1;
                return a.getAbsolutePath().compareToIgnoreCase(b.getAbsolutePath());
            });
        }

        return new SubtitleMatchPlan(matched, standalone, matchedSubCount);
    }

    public static List<File> findMatchedSubtitlesForTrack(File itemDir, File mediaFile) {
        if (itemDir == null || mediaFile == null || !itemDir.isDirectory()) {
            return Collections.emptyList();
        }
        List<File> mediaFiles = collectMediaFilesSorted(itemDir);
        List<File> subFiles = collectSubtitleFilesSorted(itemDir);
        if (subFiles.isEmpty()) return Collections.emptyList();
        SubtitleMatchPlan plan = matchSubtitles(itemDir, mediaFiles, subFiles);
        List<File> found = plan.matchedByMediaCanonicalPath.get(safeCanonicalPath(mediaFile));
        return found != null ? found : Collections.emptyList();
    }

    public static JSONObject buildVaultItemJson(
        Context ctx,
        String itemId,
        File itemDir,
        String vaultOrigin,
        JSONObject regEntry,
        String explicitTitle
    ) throws Exception {
        ensureNoMediaRecursive(itemDir);
        List<File> mediaFiles = collectMediaFilesSorted(itemDir);
        List<File> subtitleFiles = collectSubtitleFilesSorted(itemDir);
        List<File> attachmentFiles = collectAttachmentFilesSorted(itemDir);
        if (mediaFiles.isEmpty() && subtitleFiles.isEmpty() && attachmentFiles.isEmpty()) return null;

        File canonicalRoot = itemDir.getCanonicalFile();
        String rootPrefix = canonicalRoot.getPath() + File.separator;
        SubtitleMatchPlan subPlan = matchSubtitles(canonicalRoot, mediaFiles, subtitleFiles);

        File metaFile = new File(itemDir, ITEM_META_FILE);
        JSONObject diskMeta = new JSONObject();
        if (metaFile.isFile()) {
            try {
                diskMeta = new JSONObject(readUtf8File(metaFile));
            } catch (Exception ignored) {}
        }

        String resolvedTitle = (explicitTitle != null && !explicitTitle.trim().isEmpty())
            ? explicitTitle.trim()
            : diskMeta.optString("title", "");
        if (resolvedTitle.isEmpty() && regEntry != null) {
            resolvedTitle = regEntry.optString("title", "");
        }
        if (resolvedTitle.isEmpty()) {
            if (mediaFiles.size() == 1) {
                resolvedTitle = stripExtension(mediaFiles.get(0).getName());
            } else if (mediaFiles.isEmpty() && subtitleFiles.size() == 1 && attachmentFiles.isEmpty()) {
                resolvedTitle = stripExtension(subtitleFiles.get(0).getName());
            } else if (mediaFiles.isEmpty() && subtitleFiles.isEmpty() && attachmentFiles.size() == 1) {
                resolvedTitle = stripExtension(attachmentFiles.get(0).getName());
            } else {
                resolvedTitle = itemDir.getName();
            }
        }

        long addedAt = diskMeta.optLong("addedAt", 0L);
        if (addedAt <= 0L && regEntry != null) addedAt = regEntry.optLong("addedAt", 0L);
        if (addedAt <= 0L) addedAt = itemDir.lastModified() > 0L ? itemDir.lastModified() : System.currentTimeMillis();

        if (!diskMeta.has("title") || (explicitTitle != null && !explicitTitle.trim().isEmpty())) {
            diskMeta.put("title", resolvedTitle);
            diskMeta.put("addedAt", addedAt);
            writeUtf8FileAtomic(metaFile, diskMeta.toString());
        }

        JSONObject trackPositions = regEntry != null ? regEntry.optJSONObject("trackPositions") : null;
        JSONObject cachedTrackMeta = diskMeta.optJSONObject("trackMeta");
        if (cachedTrackMeta == null) cachedTrackMeta = new JSONObject();
        boolean trackMetaDirty = false;

        int videoCount = 0;
        int audioCount = 0;
        long totalBytes = 0L;
        boolean anyKoSrt = false;
        int translatableTrackCount = 0;
        int koSubtitleTrackCount = 0;
        File firstVideo = null;
        JSONArray tracksArr = new JSONArray();

        List<String> allTrackRelPaths = new ArrayList<>(mediaFiles.size());
        for (int i = 0; i < mediaFiles.size(); i++) {
            File mf = mediaFiles.get(i).getCanonicalFile();
            String abs = mf.getPath();
            String rel = abs.startsWith(rootPrefix) ? abs.substring(rootPrefix.length()).replace('\\', '/') : mf.getName();
            allTrackRelPaths.add(rel);
        }
        List<String> allAttachmentRelPaths = new ArrayList<>(attachmentFiles.size());
        for (int i = 0; i < attachmentFiles.size(); i++) {
            File af = attachmentFiles.get(i).getCanonicalFile();
            String abs = af.getPath();
            String rel = abs.startsWith(rootPrefix) ? abs.substring(rootPrefix.length()).replace('\\', '/') : af.getName();
            allAttachmentRelPaths.add(rel);
        }
        List<String> allEntryRelPaths = new ArrayList<>(allTrackRelPaths.size() + allAttachmentRelPaths.size() + subPlan.standaloneSubtitles.size());
        allEntryRelPaths.addAll(allTrackRelPaths);
        allEntryRelPaths.addAll(allAttachmentRelPaths);
        for (File sf : subPlan.standaloneSubtitles) {
            String sAbs = safeCanonicalPath(sf);
            String sRel = sAbs.startsWith(rootPrefix)
                ? sAbs.substring(rootPrefix.length()).replace('\\', '/')
                : sf.getName();
            allEntryRelPaths.add(sRel);
        }
        String commonWrapper = computeCommonWrapperFolder(allEntryRelPaths);
        Set<String> distinctSubfolders = new HashSet<>();

        for (int i = 0; i < mediaFiles.size(); i++) {
            File mf = mediaFiles.get(i).getCanonicalFile();
            String abs = mf.getPath();
            String rel = allTrackRelPaths.get(i);
            String diskFolderPath = extractDirPath(rel);
            String displayFolderPath = stripWrapperFolder(diskFolderPath, commonWrapper);
            if (!displayFolderPath.isEmpty()) {
                distinctSubfolders.add(displayFolderPath);
            }
            boolean isVid = isVideoExtension(mf.getName());
            if (isVid) {
                videoCount++;
                if (firstVideo == null) firstVideo = mf;
            } else {
                audioCount++;
            }
            long sz = mf.length();
            totalBytes += sz;

            File koSrt = getKoSrtFileForMedia(mf);
            boolean hasKoSrt = koSrt != null && koSrt.isFile() && koSrt.length() > 0L;
            List<File> matchedSubs = subPlan.matchedByMediaCanonicalPath.get(abs);
            JSONArray matchedSubRelArr = new JSONArray();
            String primarySubRel = "";
            boolean hasTranslatableExtSub = false;
            File primaryNonKoSubFile = null;
            if (matchedSubs != null) {
                for (File sf : matchedSubs) {
                    String sAbs = safeCanonicalPath(sf);
                    String sRel = sAbs.startsWith(rootPrefix)
                        ? sAbs.substring(rootPrefix.length()).replace('\\', '/')
                        : sf.getName();
                    matchedSubRelArr.put(sRel);
                    if (primarySubRel.isEmpty()) primarySubRel = sRel;
                    boolean isKoNamed = isKoreanSubtitleFileName(sf.getName());
                    if (!hasKoSrt && isKoNamed && sf.length() > 0L) {
                        hasKoSrt = true;
                        koSrt = sf;
                    }
                    if (isTranslatableSubtitleFile(sf.getName()) && sf.length() > 0L) {
                        hasTranslatableExtSub = true;
                        if (!isKoNamed && primaryNonKoSubFile == null) {
                            primaryNonKoSubFile = sf;
                        }
                    }
                }
            }
            boolean subtitleIsKorean = hasKoSrt;
            if (!subtitleIsKorean && primaryNonKoSubFile != null) {
                subtitleIsKorean = isSubtitleSampleLikelyKorean(primaryNonKoSubFile);
            }
            if (hasKoSrt) anyKoSrt = true;
            if (subtitleIsKorean) {
                koSubtitleTrackCount++;
            } else if (hasTranslatableExtSub) {
                translatableTrackCount++;
            }

            String cacheKey = rel + "|" + sz + "|" + mf.lastModified();
            JSONObject tm = cachedTrackMeta.optJSONObject(cacheKey);
            double durSec = 0.0;
            int w = 0;
            int h = 0;
            if (tm != null) {
                durSec = tm.optDouble("d", 0.0);
                w = tm.optInt("w", 0);
                h = tm.optInt("h", 0);
            } else {
                double[] outDur = new double[] { 0.0 };
                int[] outDims = new int[] { 0, 0 };
                probeMediaDurationAndSize(mf, isVid, outDims, outDur);
                durSec = outDur[0];
                w = outDims[0];
                h = outDims[1];
                JSONObject savedTm = new JSONObject();
                savedTm.put("d", durSec);
                savedTm.put("w", w);
                savedTm.put("h", h);
                cachedTrackMeta.put(cacheKey, savedTm);
                trackMetaDirty = true;
            }

            JSONObject tObj = new JSONObject();
            tObj.put("index", i);
            tObj.put("relPath", rel);
            tObj.put("folderPath", displayFolderPath);
            tObj.put("diskFolderPath", diskFolderPath);
            tObj.put("fileName", mf.getName());
            tObj.put("mediaKind", isVid ? "video" : "audio");
            tObj.put("mimeType", guessMediaMimeType(mf.getName()));
            tObj.put("sizeBytes", sz);
            tObj.put("durationSec", durSec);
            tObj.put("width", w);
            tObj.put("height", h);
            tObj.put("hasKoSrt", hasKoSrt);
            tObj.put("subtitleIsKorean", subtitleIsKorean);
            tObj.put("hasTranslatableSubtitle", hasTranslatableExtSub);
            if (hasKoSrt && koSrt != null) {
                tObj.put("koSrtPath", koSrt.getAbsolutePath());
            }
            boolean hasExtSub = matchedSubRelArr.length() > 0;
            tObj.put("hasExternalSubtitle", hasExtSub);
            if (hasExtSub) {
                tObj.put("matchedSubtitlePath", primarySubRel);
                tObj.put("subtitles", matchedSubRelArr);
            }
            if (trackPositions != null && trackPositions.has(String.valueOf(i))) {
                tObj.put("resumePositionMs", trackPositions.optLong(String.valueOf(i), 0L));
            }
            tracksArr.put(tObj);
        }

        JSONArray standaloneSubArr = new JSONArray();
        for (File sf : subPlan.standaloneSubtitles) {
            String sAbs = safeCanonicalPath(sf);
            String sRel = sAbs.startsWith(rootPrefix)
                ? sAbs.substring(rootPrefix.length()).replace('\\', '/')
                : sf.getName();
            String sDiskDir = extractDirPath(sRel);
            String sDisplayDir = stripWrapperFolder(sDiskDir, commonWrapper);
            if (!sDisplayDir.isEmpty()) {
                distinctSubfolders.add(sDisplayDir);
            }
            long sLen = sf.length();
            JSONObject sObj = new JSONObject();
            sObj.put("relPath", sRel);
            sObj.put("folderPath", sDisplayDir);
            sObj.put("diskFolderPath", sDiskDir);
            sObj.put("fileName", sf.getName());
            sObj.put("ext", getExtensionLower(sf.getName()));
            sObj.put("sizeBytes", sLen);
            standaloneSubArr.put(sObj);
        }
        for (File sf : subtitleFiles) {
            totalBytes += sf.length();
        }

        int imageCount = 0;
        int documentCount = 0;
        int archiveCount = 0;
        int otherFileCount = 0;
        JSONArray attachmentsArr = new JSONArray();
        for (int i = 0; i < attachmentFiles.size(); i++) {
            File af = attachmentFiles.get(i);
            String aRel = allAttachmentRelPaths.get(i);
            String aDiskDir = extractDirPath(aRel);
            String aDisplayDir = stripWrapperFolder(aDiskDir, commonWrapper);
            if (!aDisplayDir.isEmpty()) {
                distinctSubfolders.add(aDisplayDir);
            }
            String aKind = classifyAttachmentKind(af.getName());
            if ("image".equals(aKind)) imageCount++;
            else if ("text".equals(aKind) || "pdf".equals(aKind)) documentCount++;
            else if ("archive".equals(aKind)) archiveCount++;
            else otherFileCount++;

            long aLen = af.length();
            totalBytes += aLen;

            JSONObject aObj = new JSONObject();
            aObj.put("relPath", aRel);
            aObj.put("folderPath", aDisplayDir);
            aObj.put("diskFolderPath", aDiskDir);
            aObj.put("fileName", af.getName());
            aObj.put("ext", getExtensionLower(af.getName()));
            aObj.put("kind", aKind);
            aObj.put("mimeType", guessMediaMimeType(af.getName()));
            aObj.put("sizeBytes", aLen);
            attachmentsArr.put(aObj);
        }

        if (trackMetaDirty) {
            diskMeta.put("trackMeta", cachedTrackMeta);
            writeUtf8FileAtomic(metaFile, diskMeta.toString());
        }

        String thumbDataUrl = loadOrGenerateThumbDataUrl(itemDir, firstVideo, attachmentFiles);
        JSONObject primaryTrack = tracksArr.optJSONObject(0);

        JSONObject item = new JSONObject();
        item.put("id", itemId);
        item.put("title", resolvedTitle);
        item.put("folderPath", itemDir.getAbsolutePath());
        item.put("vaultOrigin", vaultOrigin);
        item.put("mediaKind", videoCount > 0 ? "video" : "audio");
        item.put("primaryRelPath", primaryTrack != null ? primaryTrack.optString("relPath", "") : "");
        item.put("trackCount", mediaFiles.size());
        item.put("videoCount", videoCount);
        item.put("audioCount", audioCount);
        item.put("subtitleCount", subtitleFiles.size());
        item.put("matchedSubtitleCount", subPlan.matchedSubtitleCount);
        item.put("standaloneSubtitleCount", subPlan.standaloneSubtitles.size());
        item.put("hasExternalSubtitle", !subtitleFiles.isEmpty());
        if (standaloneSubArr.length() > 0) {
            item.put("standaloneSubtitles", standaloneSubArr);
        }
        item.put("attachmentCount", attachmentFiles.size());
        item.put("imageCount", imageCount);
        item.put("documentCount", documentCount);
        item.put("archiveCount", archiveCount);
        item.put("otherFileCount", otherFileCount);
        if (attachmentsArr.length() > 0) {
            item.put("attachments", attachmentsArr);
        }
        item.put("totalSizeBytes", totalBytes);
        item.put("durationSec", primaryTrack != null ? primaryTrack.optDouble("durationSec", 0.0) : 0.0);
        item.put("width", primaryTrack != null ? primaryTrack.optInt("width", 0) : 0);
        item.put("height", primaryTrack != null ? primaryTrack.optInt("height", 0) : 0);
        if (!thumbDataUrl.isEmpty()) {
            item.put("thumbDataUrl", thumbDataUrl);
        }
        item.put("hasKoSrt", anyKoSrt);
        item.put("hasSubfolders", !distinctSubfolders.isEmpty());
        item.put("subfolderCount", distinctSubfolders.size());
        item.put("translatableTrackCount", translatableTrackCount);
        item.put("koSubtitleTrackCount", koSubtitleTrackCount);
        if (!commonWrapper.isEmpty()) {
            item.put("commonWrapperFolder", commonWrapper);
        }
        if (regEntry != null) {
            if (regEntry.has("resumeTrackIndex")) item.put("resumeTrackIndex", regEntry.optInt("resumeTrackIndex", 0));
            if (regEntry.has("resumePositionMs")) item.put("resumePositionMs", regEntry.optLong("resumePositionMs", 0L));
            if (regEntry.has("lastPlayedAt")) item.put("lastPlayedAt", regEntry.optLong("lastPlayedAt", 0L));
        }
        item.put("addedAt", addedAt);
        item.put("tracks", tracksArr);
        return item;
    }

    public static JSONObject listVaultItems(Context ctx) throws Exception {
        synchronized (STATE_LOCK) {
            JSONObject reg = loadRegistryMap(ctx);
            Map<String, JSONObject> byId = new LinkedHashMap<>();

            File ronaMediaRoot = getRonaVaultMediaDir(ctx);
            if (ronaMediaRoot != null && ronaMediaRoot.isDirectory()) {
                RonaVaultContract.ensureNoMediaSilent(ronaMediaRoot);
                File[] dirs = ronaMediaRoot.listFiles();
                if (dirs != null) {
                    for (File d : dirs) {
                        if (!d.isDirectory() || d.getName().startsWith(".")) continue;
                        String id = d.getName();
                        JSONObject built = buildVaultItemJson(ctx, id, d, "rona_vault", reg.optJSONObject(id), null);
                        if (built != null) {
                            byId.put(id, built);
                        }
                    }
                }
            }

            // Read-compatibility with legacy kora_vault/media/<id>/
            File legacyMediaRoot = getLegacyKoraVaultMediaDir(ctx);
            if (legacyMediaRoot != null && legacyMediaRoot.isDirectory()) {
                RonaVaultContract.ensureNoMediaSilent(legacyMediaRoot);
                File[] dirs = legacyMediaRoot.listFiles();
                if (dirs != null) {
                    for (File d : dirs) {
                        if (!d.isDirectory() || d.getName().startsWith(".")) continue;
                        String id = d.getName();
                        if (byId.containsKey(id)) continue;
                        JSONObject built = buildVaultItemJson(ctx, id, d, "kora_vault", reg.optJSONObject(id), null);
                        if (built != null) {
                            byId.put(id, built);
                        }
                    }
                }
            }

            List<JSONObject> sorted = new ArrayList<>(byId.values());
            Collections.sort(sorted, (a, b) -> {
                long ta = Math.max(a.optLong("lastPlayedAt", 0L), a.optLong("addedAt", 0L));
                long tb = Math.max(b.optLong("lastPlayedAt", 0L), b.optLong("addedAt", 0L));
                return Long.compare(tb, ta);
            });

            JSONArray arr = new JSONArray();
            for (JSONObject o : sorted) arr.put(o);

            JSONObject res = new JSONObject();
            res.put("items", arr);
            res.put("vaultPath", ronaMediaRoot != null ? ronaMediaRoot.getAbsolutePath() : "");
            if (legacyMediaRoot != null && legacyMediaRoot.isDirectory()) {
                res.put("legacyVaultPath", legacyMediaRoot.getAbsolutePath());
            }
            return res;
        }
    }

    public static boolean deleteVaultItem(Context ctx, String itemId) {
        if (ctx == null || itemId == null || itemId.isEmpty()) return false;
        synchronized (STATE_LOCK) {
            File dir = resolveVaultItemDir(ctx, itemId);
            boolean deleted = false;
            if (dir != null && dir.isDirectory()) {
                deleteDirRecursive(dir);
                deleted = !dir.exists();
            }
            JSONObject reg = loadRegistryMap(ctx);
            if (reg.has(itemId)) {
                reg.remove(itemId);
                saveRegistryMap(ctx, reg);
            }
            return deleted;
        }
    }

    public static int clearSubtitleCache(Context ctx, String itemId, int trackIndex) {
        File itemDir = resolveVaultItemDir(ctx, itemId);
        if (itemDir == null) return 0;
        List<File> files = collectMediaFilesSorted(itemDir);
        int count = 0;
        for (int i = 0; i < files.size(); i++) {
            if (trackIndex >= 0 && i != trackIndex) continue;
            File koSrt = getKoSrtFileForMedia(files.get(i));
            if (koSrt != null && koSrt.isFile() && koSrt.delete()) {
                count++;
            }
        }
        return count;
    }

    public static JSONObject registerImportedMediaFolder(Context ctx, String itemId, File itemDir, String title) throws Exception {
        synchronized (STATE_LOCK) {
            ensureNoMediaRecursive(itemDir);
            JSONObject reg = loadRegistryMap(ctx);
            JSONObject entry = reg.optJSONObject(itemId);
            if (entry == null) entry = new JSONObject();
            entry.put("title", title);
            entry.put("addedAt", System.currentTimeMillis());
            reg.put(itemId, entry);
            saveRegistryMap(ctx, reg);
            return buildVaultItemJson(ctx, itemId, itemDir, "rona_vault", entry, title);
        }
    }

    public static JSONObject importPickedMediaUris(Context ctx, List<Uri> uris, String explicitTitle) throws Exception {
        if (ctx == null || uris == null || uris.isEmpty()) {
            throw new IOException("선택된 미디어 파일이 없습니다.");
        }
        String itemId = "med_" + System.currentTimeMillis();
        File root = getRonaVaultMediaDir(ctx);
        if (root == null) throw new IOException("rona_vault/media 경로를 생성할 수 없습니다.");
        File destDir = new File(root, itemId);
        if (!destDir.mkdirs() && !destDir.isDirectory()) {
            throw new IOException("보관함 하위 폴더 생성 실패");
        }
        RonaVaultContract.ensureNoMediaSilent(destDir);

        int imported = 0;
        String firstTitle = "";
        byte[] buf = new byte[131072];
        for (Uri u : uris) {
            if (u == null) continue;
            String rawName = queryDisplayName(ctx, u);
            if (rawName == null || rawName.trim().isEmpty()) {
                rawName = "media_" + (imported + 1) + ".mp4";
            }
            String safeName = sanitizeFileName(rawName);
            if (!isMediaFile(safeName)
                && !isSubtitleFile(safeName)
                && !isImageExtension(safeName)
                && !isTextDocumentExtension(safeName)
                && !isPdfExtension(safeName)) {
                continue;
            }
            File outFile = uniqueTargetFile(destDir, safeName);
            try (InputStream in = ctx.getContentResolver().openInputStream(u);
                 FileOutputStream fos = new FileOutputStream(outFile)) {
                if (in == null) continue;
                int n;
                while ((n = in.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                }
            }
            if (outFile.length() > 0L) {
                imported++;
                if (firstTitle.isEmpty() || (isMediaFile(outFile.getName()) && !isMediaFile(firstTitle))) {
                    firstTitle = stripExtension(outFile.getName());
                }
            } else {
                //noinspection ResultOfMethodCallIgnored
                outFile.delete();
            }
        }

        if (imported == 0) {
            deleteDirRecursive(destDir);
            throw new IOException("지원되는 미디어, 자막, 이미지 또는 문서 파일이 없습니다.");
        }

        String title = (explicitTitle != null && !explicitTitle.trim().isEmpty())
            ? explicitTitle.trim()
            : (!firstTitle.isEmpty() ? firstTitle : "미디어 보관함 항목");
        JSONObject item = registerImportedMediaFolder(ctx, itemId, destDir, title);
        JSONObject ret = new JSONObject();
        ret.put("item", item);
        ret.put("importedCount", imported);
        return ret;
    }

    // ==================== External Player Handoff (FileProvider) ====================

    public static Uri launchExternalPlayer(Context ctx, File mediaFile) throws Exception {
        if (ctx == null || mediaFile == null) {
            throw new IOException("열 파일을 찾을 수 없습니다.");
        }
        File resolved = resolveExistingFileWithUnicodeFallback(mediaFile);
        if (resolved == null || !resolved.isFile()) {
            throw new IOException("열 파일을 찾을 수 없습니다.");
        }
        File canonicalMedia = resolved.getCanonicalFile();
        String authority = ctx.getPackageName() + ".fileprovider";
        Uri contentUri = FileProvider.getUriForFile(ctx, authority, canonicalMedia);
        String mime = guessMediaMimeType(canonicalMedia.getName());
        if ("application/octet-stream".equals(mime)) {
            mime = "*/*";
        }
        boolean isAudioOrVideo = isMediaFile(canonicalMedia.getName());
        String chooserTitle = isAudioOrVideo ? "외부 플레이어로 열기" : "외부 앱으로 열기";

        Intent viewIntent = new Intent(Intent.ACTION_VIEW);
        viewIntent.setDataAndType(contentUri, mime);
        viewIntent.setClipData(ClipData.newRawUri("", contentUri));
        viewIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);

        Intent chooser = Intent.createChooser(viewIntent, chooserTitle);
        chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(chooser);
        return contentUri;
    }

    // ==================== In-App Text Reader & PDF Renderer ====================

    public static final class DecodedTextResult {
        public final String text;
        public final String charset;

        public DecodedTextResult(String text, String charset) {
            this.text = text != null ? text : "";
            this.charset = charset != null ? charset : "UTF-8";
        }
    }

    public static JSONObject readVaultTextFile(
        Context ctx,
        String itemId,
        String relPath,
        String preferredCharset,
        int maxBytes
    ) throws IOException {
        File target = resolveVaultFile(ctx, itemId, relPath);
        if (target == null || !target.isFile()) {
            throw new IOException("요청한 문서 파일을 찾을 수 없습니다.");
        }
        long totalLen = target.length();
        int cap = maxBytes > 0 ? Math.min(maxBytes, 2 * 1024 * 1024) : (512 * 1024);
        int toRead = (int) Math.min(totalLen, (long) cap);
        byte[] bytes = new byte[toRead];
        int read = 0;
        try (FileInputStream fis = new FileInputStream(target)) {
            while (read < toRead) {
                int n = fis.read(bytes, read, toRead - read);
                if (n <= 0) break;
                read += n;
            }
        }
        if (read < toRead) {
            bytes = Arrays.copyOf(bytes, read);
        }
        DecodedTextResult decoded = decodeTextBytesWithCharsetInfo(bytes, preferredCharset);
        JSONObject out = new JSONObject();
        try {
            out.put("text", decoded.text);
            out.put("charset", decoded.charset);
            out.put("fileName", target.getName());
            out.put("mimeType", guessMediaMimeType(target.getName()));
            out.put("sizeBytes", totalLen);
            out.put("truncated", totalLen > (long) read);
        } catch (Exception ignored) {}
        return out;
    }

    public static JSONObject getPdfInfo(Context ctx, String itemId, String relPath) throws IOException {
        File target = resolveVaultFile(ctx, itemId, relPath);
        if (target == null || !target.isFile()) {
            throw new IOException("PDF 파일을 찾을 수 없습니다.");
        }
        ParcelFileDescriptor pfd = null;
        PdfRenderer renderer = null;
        try {
            pfd = ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_READ_ONLY);
            renderer = new PdfRenderer(pfd);
            int pageCount = renderer.getPageCount();
            JSONObject out = new JSONObject();
            try {
                out.put("pageCount", pageCount);
                out.put("fileName", target.getName());
                out.put("sizeBytes", target.length());
            } catch (Exception ignored) {}
            return out;
        } catch (Throwable err) {
            throw new IOException("PDF 문서를 열 수 없습니다: " + (err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName()));
        } finally {
            if (renderer != null) {
                try { renderer.close(); } catch (Throwable ignored) {}
            }
            if (pfd != null) {
                try { pfd.close(); } catch (Throwable ignored) {}
            }
        }
    }

    public static JSONObject renderPdfPage(
        Context ctx,
        String itemId,
        String relPath,
        int pageIndex,
        int maxWidth
    ) throws IOException {
        File target = resolveVaultFile(ctx, itemId, relPath);
        if (target == null || !target.isFile()) {
            throw new IOException("PDF 파일을 찾을 수 없습니다.");
        }
        int targetMaxW = maxWidth > 0 ? Math.max(320, Math.min(2200, maxWidth)) : 1440;
        ParcelFileDescriptor pfd = null;
        PdfRenderer renderer = null;
        PdfRenderer.Page page = null;
        Bitmap bmp = null;
        try {
            pfd = ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_READ_ONLY);
            renderer = new PdfRenderer(pfd);
            int pageCount = renderer.getPageCount();
            if (pageCount <= 0) {
                throw new IOException("PDF 문서에 표시할 페이지가 없습니다.");
            }
            int safeIndex = Math.max(0, Math.min(pageCount - 1, pageIndex));
            page = renderer.openPage(safeIndex);
            int origW = Math.max(1, page.getWidth());
            int origH = Math.max(1, page.getHeight());
            float scale = Math.min((float) targetMaxW / (float) origW, 3.0f);
            int renderW = Math.max(120, Math.min(2200, Math.round(origW * scale)));
            int renderH = Math.max(120, Math.min(3400, Math.round(origH * scale)));
            bmp = Bitmap.createBitmap(renderW, renderH, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bmp);
            canvas.drawColor(Color.WHITE);
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 86, baos);
            String dataUrl = "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);

            JSONObject out = new JSONObject();
            try {
                out.put("pageIndex", safeIndex);
                out.put("pageCount", pageCount);
                out.put("width", renderW);
                out.put("height", renderH);
                out.put("dataUrl", dataUrl);
            } catch (Exception ignored) {}
            return out;
        } catch (IOException io) {
            throw io;
        } catch (Throwable err) {
            throw new IOException("PDF 페이지 렌더링 오류: " + (err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName()));
        } finally {
            if (bmp != null) {
                try { bmp.recycle(); } catch (Throwable ignored) {}
            }
            if (page != null) {
                try { page.close(); } catch (Throwable ignored) {}
            }
            if (renderer != null) {
                try { renderer.close(); } catch (Throwable ignored) {}
            }
            if (pfd != null) {
                try { pfd.close(); } catch (Throwable ignored) {}
            }
        }
    }

    // ==================== WebView & Loopback HTTP 206 Range Streaming ====================

    public static String encodeUrlPathSegment(String segment) {
        if (segment == null || segment.isEmpty()) return "";
        try {
            return URLEncoder.encode(segment, "UTF-8").replace("+", "%20");
        } catch (Exception ignored) {
            return segment;
        }
    }

    /**
     * RFC 3986 path-segment percent decoder. Unlike {@link java.net.URLDecoder},
     * literal '+' characters are preserved verbatim and malformed '%' sequences never throw.
     */
    public static String decodeUrlPathSegment(String encoded) {
        if (encoded == null || encoded.isEmpty()) return "";
        if (encoded.indexOf('%') < 0) return encoded;
        int len = encoded.length();
        ByteArrayOutputStream out = new ByteArrayOutputStream(len);
        for (int i = 0; i < len; i++) {
            char c = encoded.charAt(i);
            if (c == '%' && i + 2 < len) {
                int hi = Character.digit(encoded.charAt(i + 1), 16);
                int lo = Character.digit(encoded.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            if (c < 0x80) {
                out.write((byte) c);
            } else {
                byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                out.write(utf8, 0, utf8.length);
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    public static WebResourceResponse tryServeWebViewMediaRequest(Context ctx, WebResourceRequest request) {
        if (ctx == null || request == null) return null;
        Uri uri = request.getUrl();
        if (uri == null) return null;
        String host = uri.getHost();
        if (host == null || !("localhost".equalsIgnoreCase(host) || "127.0.0.1".equalsIgnoreCase(host))) {
            return null;
        }
        String rawEncodedPath = uri.getEncodedPath();
        String path = (rawEncodedPath != null && !rawEncodedPath.isEmpty()) ? rawEncodedPath : uri.getPath();
        if (path == null || !path.startsWith("/rona-media/")) {
            return null;
        }
        String rem = path.substring("/rona-media/".length());
        int slash = rem.indexOf('/');
        String itemId = decodeUrlPathSegment(slash >= 0 ? rem.substring(0, slash) : rem);
        String encodedRel = slash >= 0 ? rem.substring(slash + 1) : "";
        String[] segs = encodedRel.isEmpty() ? new String[0] : encodedRel.split("/");
        StringBuilder decodedRel = new StringBuilder();
        for (int i = 0; i < segs.length; i++) {
            if (i > 0) decodedRel.append('/');
            decodedRel.append(decodeUrlPathSegment(segs[i]));
        }
        File target = resolveVaultFile(ctx, itemId, decodedRel.toString());
        if (target == null || !target.isFile()) {
            Map<String, String> h404 = new HashMap<>();
            h404.put("Cache-Control", "no-store");
            h404.put("Access-Control-Allow-Origin", "*");
            return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", h404, new ByteArrayInputStream(new byte[0]));
        }

        String mime = guessMediaMimeType(target.getName());
        long fileLen = target.length();
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "no-store");
        headers.put("Accept-Ranges", "bytes");
        headers.put("Access-Control-Allow-Origin", "*");

        Map<String, String> reqHeaders = request.getRequestHeaders();
        String rangeHeader = reqHeaders != null
            ? (reqHeaders.get("Range") != null ? reqHeaders.get("Range") : reqHeaders.get("range"))
            : null;
        if (rangeHeader != null && rangeHeader.startsWith("bytes=") && fileLen > 0L) {
            long[] range = parseHttpByteRange(rangeHeader, fileLen);
            if (range != null) {
                long start = range[0];
                long end = range[1];
                long contentLen = (end - start) + 1L;
                try {
                    FileInputStream fis = new FileInputStream(target);
                    long remSkip = start;
                    while (remSkip > 0L) {
                        long sk = fis.skip(remSkip);
                        if (sk <= 0L) break;
                        remSkip -= sk;
                    }
                    headers.put("Content-Range", "bytes " + start + "-" + end + "/" + fileLen);
                    headers.put("Content-Length", String.valueOf(contentLen));
                    return new WebResourceResponse(
                        mime,
                        null,
                        206,
                        "Partial Content",
                        headers,
                        new LimitedFileInputStream(fis, contentLen)
                    );
                } catch (IOException ignored) {}
            }
        }

        try {
            headers.put("Content-Length", String.valueOf(fileLen));
            return new WebResourceResponse(mime, null, 200, "OK", headers, new FileInputStream(target));
        } catch (IOException e) {
            return null;
        }
    }

    public static String buildLoopbackRangeStreamUrl(Context ctx, String itemId, File targetFile) throws IOException {
        ensureLoopbackRangeServerStarted(ctx);
        File itemDir = resolveVaultItemDir(ctx, itemId);
        String rel = targetFile.getName();
        if (itemDir != null) {
            String basePrefix = itemDir.getCanonicalPath() + File.separator;
            String targetCanon = targetFile.getCanonicalPath();
            if (targetCanon.startsWith(basePrefix)) {
                rel = targetCanon.substring(basePrefix.length()).replace('\\', '/');
            }
        }
        String[] segs = rel.split("/");
        StringBuilder encodedRel = new StringBuilder();
        for (int i = 0; i < segs.length; i++) {
            if (i > 0) encodedRel.append('/');
            encodedRel.append(encodeUrlPathSegment(segs[i]));
        }
        return "http://127.0.0.1:" + sRangeServerPort + "/media/" + sRangeAuthToken + "/"
            + encodeUrlPathSegment(itemId) + "/" + encodedRel;
    }

    public static String buildWebViewRangeUrl(Context ctx, String itemId, File targetFile) throws IOException {
        File itemDir = resolveVaultItemDir(ctx, itemId);
        String rel = targetFile.getName();
        if (itemDir != null) {
            String basePrefix = itemDir.getCanonicalPath() + File.separator;
            String targetCanon = targetFile.getCanonicalPath();
            if (targetCanon.startsWith(basePrefix)) {
                rel = targetCanon.substring(basePrefix.length()).replace('\\', '/');
            }
        }
        String[] segs = rel.split("/");
        StringBuilder encodedRel = new StringBuilder();
        for (int i = 0; i < segs.length; i++) {
            if (i > 0) encodedRel.append('/');
            encodedRel.append(encodeUrlPathSegment(segs[i]));
        }
        return "/rona-media/" + encodeUrlPathSegment(itemId) + "/" + encodedRel;
    }

    private static void ensureLoopbackRangeServerStarted(Context ctx) throws IOException {
        synchronized (HTTP_LOCK) {
            if (ctx != null) {
                sAppContext = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
            }
            if (sRangeServerSocket != null && !sRangeServerSocket.isClosed() && sRangeServerPort > 0) {
                return;
            }
            sRangeAuthToken = UUID.randomUUID().toString().replace("-", "");
            ServerSocket server = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
            sRangeServerSocket = server;
            sRangeServerPort = server.getLocalPort();
            Thread acceptThread = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        final Socket client = server.accept();
                        HTTP_POOL.execute(() -> handleRangeClient(client));
                    } catch (Throwable ignored) {
                        if (server.isClosed()) break;
                    }
                }
            }, "rona-media-range-http");
            acceptThread.setDaemon(true);
            acceptThread.start();
        }
    }

    private static void handleRangeClient(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(30_000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
            OutputStream rawOut = new BufferedOutputStream(s.getOutputStream(), 65536);

            String reqLine = reader.readLine();
            if (reqLine == null || reqLine.isEmpty()) return;
            String[] reqParts = reqLine.split(" ");
            if (reqParts.length < 2) return;
            String method = reqParts[0].toUpperCase(Locale.ROOT);
            String rawPath = reqParts[1];
            int qIdx = rawPath.indexOf('?');
            if (qIdx >= 0) rawPath = rawPath.substring(0, qIdx);

            String rangeHeader = null;
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                if (line.regionMatches(true, 0, "Range:", 0, 6)) {
                    rangeHeader = line.substring(6).trim();
                }
            }

            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                writeSimpleHttpError(rawOut, 405, "Method Not Allowed");
                return;
            }

            // Expected path: /media/<token>/<itemId>/<relPath...>
            String prefix = "/media/" + sRangeAuthToken + "/";
            if (!rawPath.startsWith(prefix)) {
                writeSimpleHttpError(rawOut, 403, "Forbidden");
                return;
            }
            String rem = rawPath.substring(prefix.length());
            int slash = rem.indexOf('/');
            if (slash <= 0) {
                writeSimpleHttpError(rawOut, 404, "Not Found");
                return;
            }
            String itemId = decodeUrlPathSegment(rem.substring(0, slash));
            String encodedRel = rem.substring(slash + 1);
            String[] segs = encodedRel.split("/");
            StringBuilder decodedRel = new StringBuilder();
            for (int i = 0; i < segs.length; i++) {
                if (i > 0) decodedRel.append('/');
                decodedRel.append(decodeUrlPathSegment(segs[i]));
            }

            File target = resolveVaultFile(sAppContext, itemId, decodedRel.toString());
            if (target == null || !target.isFile()) {
                writeSimpleHttpError(rawOut, 404, "Not Found");
                return;
            }

            long fileLen = target.length();
            String mime = guessMediaMimeType(target.getName());
            long start = 0L;
            long end = Math.max(0L, fileLen - 1L);
            boolean isPartial = false;

            if (rangeHeader != null && rangeHeader.startsWith("bytes=") && fileLen > 0L) {
                long[] parsed = parseHttpByteRange(rangeHeader, fileLen);
                if (parsed == null) {
                    String hdr416 = "HTTP/1.1 416 Range Not Satisfiable\r\n"
                        + "Content-Range: bytes */" + fileLen + "\r\n"
                        + "Connection: close\r\n\r\n";
                    rawOut.write(hdr416.getBytes(StandardCharsets.US_ASCII));
                    rawOut.flush();
                    return;
                }
                start = parsed[0];
                end = parsed[1];
                isPartial = true;
            }

            long contentLen = fileLen == 0L ? 0L : (end - start) + 1L;
            StringBuilder hdr = new StringBuilder();
            hdr.append(isPartial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
            hdr.append("Content-Type: ").append(mime).append("\r\n");
            hdr.append("Accept-Ranges: bytes\r\n");
            if (isPartial) {
                hdr.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(fileLen).append("\r\n");
            }
            hdr.append("Content-Length: ").append(contentLen).append("\r\n");
            hdr.append("Access-Control-Allow-Origin: *\r\n");
            hdr.append("Cache-Control: no-store\r\n");
            hdr.append("Connection: close\r\n\r\n");
            rawOut.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));
            rawOut.flush();

            if ("HEAD".equals(method) || contentLen <= 0L) {
                return;
            }

            try (RandomAccessFile raf = new RandomAccessFile(target, "r")) {
                raf.seek(start);
                byte[] buf = new byte[65536];
                long remaining = contentLen;
                while (remaining > 0L) {
                    int toRead = (int) Math.min(buf.length, remaining);
                    int n = raf.read(buf, 0, toRead);
                    if (n <= 0) break;
                    rawOut.write(buf, 0, n);
                    remaining -= n;
                }
                rawOut.flush();
            }
        } catch (Throwable ignored) {
            // Client closed socket during rapid video scrub (expected for HTTP Range seeking)
        }
    }

    private static void writeSimpleHttpError(OutputStream out, int code, String status) throws IOException {
        String resp = "HTTP/1.1 " + code + " " + status + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static long[] parseHttpByteRange(String rangeHeader, long fileLen) {
        try {
            String spec = rangeHeader.substring("bytes=".length()).split(",")[0].trim();
            String[] parts = spec.split("-", 2);
            long start;
            long end;
            if (parts[0].isEmpty() && parts.length > 1 && !parts[1].trim().isEmpty()) {
                long suffix = Long.parseLong(parts[1].trim());
                if (suffix <= 0L) return null;
                start = Math.max(0L, fileLen - suffix);
                end = fileLen - 1L;
            } else {
                start = parts[0].isEmpty() ? 0L : Long.parseLong(parts[0].trim());
                end = (parts.length > 1 && !parts[1].trim().isEmpty())
                    ? Long.parseLong(parts[1].trim())
                    : (fileLen - 1L);
            }
            if (start < 0L || start >= fileLen) return null;
            if (end >= fileLen) end = fileLen - 1L;
            if (start > end) return null;
            return new long[] { start, end };
        } catch (Exception ignored) {
            return null;
        }
    }

    private static final class LimitedFileInputStream extends InputStream {
        private final FileInputStream delegate;
        private long remaining;

        LimitedFileInputStream(FileInputStream delegate, long remaining) {
            this.delegate = delegate;
            this.remaining = remaining;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0L) return -1;
            int b = delegate.read();
            if (b >= 0) remaining--;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0L) return -1;
            int toRead = (int) Math.min(len, remaining);
            int n = delegate.read(b, off, toRead);
            if (n > 0) remaining -= n;
            return n;
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }
    }

    // ==================== Metadata & Thumbnail Helpers ====================

    private static void probeMediaDurationAndSize(File file, boolean isVideo, int[] outDims, double[] outDurationSec) {
        if (file == null || !file.isFile() || file.length() <= 0L) return;
        String ext = getExtensionLower(file.getName());
        if (MMR_SKIP_EXTENSIONS.contains(ext)) {
            return;
        }
        MediaMetadataRetriever mmr = null;
        try {
            mmr = new MediaMetadataRetriever();
            boolean opened = false;
            try (FileInputStream fis = new FileInputStream(file)) {
                mmr.setDataSource(fis.getFD());
                opened = true;
            } catch (Throwable ignored) {}
            if (!opened) {
                mmr.setDataSource(file.getAbsolutePath());
            }
            String dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (dur != null) {
                long ms = Long.parseLong(dur.trim());
                if (ms > 0L) outDurationSec[0] = Math.round(ms / 100.0) / 10.0;
            }
            if (isVideo) {
                String w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
                String h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
                if (w != null) outDims[0] = Math.max(0, Integer.parseInt(w.trim()));
                if (h != null) outDims[1] = Math.max(0, Integer.parseInt(h.trim()));
            }
        } catch (Throwable ignored) {
        } finally {
            if (mmr != null) {
                try { mmr.release(); } catch (Throwable ignored) {}
            }
        }
    }

    private static boolean isRasterCoverCandidate(File f) {
        if (f == null || !f.isFile() || f.length() <= 0L || f.length() > 8L * 1024L * 1024L) return false;
        String ext = getExtensionLower(f.getName());
        return "jpg".equals(ext) || "jpeg".equals(ext) || "png".equals(ext)
            || "webp".equals(ext) || "bmp".equals(ext) || "jfif".equals(ext);
    }

    private static String trySaveThumbFromImageFile(File imgFile, File thumbCacheFile) {
        if (!isRasterCoverCandidate(imgFile)) return "";
        try {
            Bitmap decoded = decodeSampledBitmap(imgFile, 440);
            if (decoded != null) {
                try {
                    byte[] jpg = scaleAndCompressJpeg(decoded, 440);
                    if (jpg != null) {
                        try (FileOutputStream fos = new FileOutputStream(thumbCacheFile)) {
                            fos.write(jpg);
                        }
                        return "data:image/jpeg;base64," + Base64.encodeToString(jpg, Base64.NO_WRAP);
                    }
                } finally {
                    decoded.recycle();
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static String loadOrGenerateThumbDataUrl(File itemDir, File videoFile, List<File> attachmentFiles) {
        File thumbFile = new File(itemDir, THUMB_CACHE_FILE);
        if (thumbFile.isFile() && thumbFile.length() > 64L && thumbFile.length() < 512 * 1024L) {
            try {
                byte[] bytes = readFileBytes(thumbFile);
                return "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP);
            } catch (Throwable ignored) {}
        }
        // 1. Check for root folder cover image first (cover/poster/thumb/folder)
        File[] children = itemDir.listFiles();
        if (children != null) {
            for (File c : children) {
                if (!c.isFile() || c.getName().startsWith(".")) continue;
                String lower = c.getName().toLowerCase(Locale.ROOT);
                if (lower.startsWith("cover.") || lower.startsWith("poster.") || lower.startsWith("thumb.") || lower.startsWith("folder.")) {
                    String dataUrl = trySaveThumbFromImageFile(c, thumbFile);
                    if (!dataUrl.isEmpty()) return dataUrl;
                }
            }
        }
        // 2. Video frame via MediaMetadataRetriever (skipping unsupported exotic extensions)
        if (videoFile != null && videoFile.isFile() && !MMR_SKIP_EXTENSIONS.contains(getExtensionLower(videoFile.getName()))) {
            MediaMetadataRetriever mmr = null;
            try {
                mmr = new MediaMetadataRetriever();
                boolean opened = false;
                try (FileInputStream fis = new FileInputStream(videoFile)) {
                    mmr.setDataSource(fis.getFD());
                    opened = true;
                } catch (Throwable ignored) {}
                if (!opened) {
                    mmr.setDataSource(videoFile.getAbsolutePath());
                }
                Bitmap frame = mmr.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                if (frame == null) frame = mmr.getFrameAtTime(-1L);
                if (frame != null) {
                    try {
                        byte[] jpg = scaleAndCompressJpeg(frame, 440);
                        if (jpg != null) {
                            try (FileOutputStream fos = new FileOutputStream(thumbFile)) {
                                fos.write(jpg);
                            }
                            return "data:image/jpeg;base64," + Base64.encodeToString(jpg, Base64.NO_WRAP);
                        }
                    } finally {
                        frame.recycle();
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (mmr != null) {
                    try { mmr.release(); } catch (Throwable ignored) {}
                }
            }
        }
        // 3. Fallback to bundled cover/artwork image in attachments (useful for voice packs and booklets)
        if (attachmentFiles != null && !attachmentFiles.isEmpty()) {
            File namedCover = null;
            File firstRaster = null;
            for (File af : attachmentFiles) {
                if (!isRasterCoverCandidate(af)) continue;
                if (firstRaster == null) firstRaster = af;
                String lower = af.getName().toLowerCase(Locale.ROOT);
                if (lower.contains("cover") || lower.contains("poster") || lower.contains("jacket")
                    || lower.contains("thumb") || lower.contains("folder") || lower.contains("front")) {
                    namedCover = af;
                    break;
                }
            }
            File chosen = namedCover != null ? namedCover : firstRaster;
            if (chosen != null) {
                String dataUrl = trySaveThumbFromImageFile(chosen, thumbFile);
                if (!dataUrl.isEmpty()) return dataUrl;
            }
        }
        return "";
    }

    private static byte[] scaleAndCompressJpeg(Bitmap src, int maxSide) {
        int fw = src.getWidth();
        int fh = src.getHeight();
        if (fw <= 0 || fh <= 0) return null;
        int curMax = Math.max(fw, fh);
        Bitmap scaled = src;
        if (curMax > maxSide) {
            float ratio = (float) maxSide / (float) curMax;
            scaled = Bitmap.createScaledBitmap(
                src,
                Math.max(48, Math.round(fw * ratio)),
                Math.max(48, Math.round(fh * ratio)),
                true
            );
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, 80, out);
            return out.toByteArray();
        } finally {
            if (scaled != src) scaled.recycle();
        }
    }

    // ==================== General File Utilities ====================

    private static String sanitizeId(String raw) {
        if (raw == null) return "";
        return raw.trim().replaceAll("[^a-zA-Z0-9._-]", "");
    }

    private static String sanitizeFileName(String raw) {
        if (raw == null) return "media.mp4";
        String cleaned = raw.replace('\\', '/');
        int slash = cleaned.lastIndexOf('/');
        if (slash >= 0) cleaned = cleaned.substring(slash + 1);
        cleaned = cleaned.replaceAll("[\\r\\n\\t\\0]", "").trim();
        if (cleaned.isEmpty() || ".".equals(cleaned) || "..".equals(cleaned)) {
            return "media_" + System.currentTimeMillis() + ".mp4";
        }
        return cleaned;
    }

    private static File uniqueTargetFile(File dir, String fileName) {
        File cand = new File(dir, fileName);
        if (!cand.exists()) return cand;
        String base = stripExtension(fileName);
        String ext = getExtensionLower(fileName);
        int idx = 2;
        while (cand.exists()) {
            String nextName = ext.isEmpty() ? (base + "_" + idx) : (base + "_" + idx + "." + ext);
            cand = new File(dir, nextName);
            idx++;
        }
        return cand;
    }

    public static String queryDisplayName(Context ctx, Uri uri) {
        if (ctx == null || uri == null) return null;
        try (Cursor c = ctx.getContentResolver().query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return c.getString(idx);
            }
        } catch (Throwable ignored) {}
        String seg = uri.getLastPathSegment();
        if (seg != null) {
            int slash = seg.lastIndexOf('/');
            return slash >= 0 ? seg.substring(slash + 1) : seg;
        }
        return null;
    }

    public static void deleteDirRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteDirRecursive(c);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    public static String readUtf8File(File file) throws IOException {
        return new String(readFileBytes(file), StandardCharsets.UTF_8);
    }

    public static String readSubtitleTextWithCharsetFallback(File file) throws IOException {
        byte[] bytes = readFileBytes(file);
        return decodeSubtitleBytes(bytes);
    }

    private static boolean isSubtitleSampleLikelyKorean(File file) {
        if (file == null || !file.isFile() || file.length() <= 0L) return false;
        try {
            int maxBytes = (int) Math.min(file.length(), 6144L);
            byte[] sample = new byte[maxBytes];
            try (FileInputStream fis = new FileInputStream(file)) {
                int read = 0;
                while (read < maxBytes) {
                    int n = fis.read(sample, read, maxBytes - read);
                    if (n <= 0) break;
                    read += n;
                }
                if (read < maxBytes) {
                    sample = Arrays.copyOf(sample, read);
                }
            }
            String decoded = decodeSubtitleBytes(sample);
            List<KoraMediaSubtitleBatchTranslator.SubtitleCue> cues =
                KoraMediaSubtitleBatchTranslator.parseSubtitleText(decoded, file.getName());
            if (!cues.isEmpty()) {
                return KoraMediaSubtitleBatchTranslator.isLikelyKoreanCues(cues);
            }
            int hangul = 0;
            int letters = 0;
            for (int i = 0; i < decoded.length(); i++) {
                char c = decoded.charAt(i);
                if (Character.isLetter(c)) {
                    letters++;
                    if ((c >= 0xAC00 && c <= 0xD7A3) || (c >= 0x1100 && c <= 0x11FF) || (c >= 0x3130 && c <= 0x318F)) {
                        hangul++;
                    }
                }
            }
            return letters > 0 && ((double) hangul / (double) letters) >= 0.25;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String decodeSubtitleBytes(byte[] bytes) {
        return decodeTextBytesWithCharsetInfo(bytes, "auto").text;
    }

    public static DecodedTextResult decodeTextBytesWithCharsetInfo(byte[] bytes, String preferredCharset) {
        if (bytes == null || bytes.length == 0) {
            return new DecodedTextResult("", "UTF-8");
        }
        String pref = preferredCharset != null ? preferredCharset.trim() : "";
        if (!pref.isEmpty() && !"auto".equalsIgnoreCase(pref)) {
            String normalizedPref = normalizeRequestedCharsetName(pref);
            try {
                Charset cs = Charset.forName(normalizedPref);
                int offset = 0;
                if (StandardCharsets.UTF_8.equals(cs)
                    && bytes.length >= 3
                    && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
                    offset = 3;
                } else if ((StandardCharsets.UTF_16LE.equals(cs) || StandardCharsets.UTF_16.equals(cs))
                    && bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
                    offset = 2;
                    cs = StandardCharsets.UTF_16LE;
                } else if ((StandardCharsets.UTF_16BE.equals(cs) || StandardCharsets.UTF_16.equals(cs))
                    && bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
                    offset = 2;
                    cs = StandardCharsets.UTF_16BE;
                }
                return new DecodedTextResult(new String(bytes, offset, bytes.length - offset, cs), displayCharsetLabel(normalizedPref));
            } catch (Throwable ignored) {}
        }

        // 1. BOM checks
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            return new DecodedTextResult(new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8), "UTF-8");
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
            return new DecodedTextResult(new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE), "UTF-16LE");
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
            return new DecodedTextResult(new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE), "UTF-16BE");
        }

        // 2. BOM-less UTF-16 heuristic (null byte cadence)
        if (bytes.length >= 4 && (bytes.length % 2 == 0)) {
            int checkLen = Math.min(bytes.length, 512);
            int evenZeros = 0;
            int oddZeros = 0;
            int pairs = checkLen / 2;
            for (int i = 0; i + 1 < checkLen; i += 2) {
                if (bytes[i] == 0) evenZeros++;
                if (bytes[i + 1] == 0) oddZeros++;
            }
            if (oddZeros >= pairs * 0.35 && evenZeros < pairs * 0.1) {
                return new DecodedTextResult(new String(bytes, StandardCharsets.UTF_16LE), "UTF-16LE");
            }
            if (evenZeros >= pairs * 0.35 && oddZeros < pairs * 0.1) {
                return new DecodedTextResult(new String(bytes, StandardCharsets.UTF_16BE), "UTF-16BE");
            }
        }

        // 3. Strict UTF-8 check
        try {
            CharsetDecoder utf8 = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
            return new DecodedTextResult(utf8.decode(ByteBuffer.wrap(bytes)).toString(), "UTF-8");
        } catch (CharacterCodingException ignored) {}

        // 4. Score CJK legacy encodings (CP949 / Shift-JIS / GBK / Big5)
        String[] candidates = new String[] { "x-windows-949", "MS932", "GBK", "Big5" };
        String bestText = null;
        String bestLabel = "UTF-8";
        int bestScore = Integer.MIN_VALUE;

        for (String csName : candidates) {
            try {
                Charset cs = Charset.forName(csName);
                CharsetDecoder dec = cs.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
                String decoded = dec.decode(ByteBuffer.wrap(bytes)).toString();
                int score = scoreDecodedLegacyCjk(decoded, csName);
                if (score > bestScore) {
                    bestScore = score;
                    bestText = decoded;
                    bestLabel = displayCharsetLabel(csName);
                }
            } catch (Throwable ignored2) {}
        }
        if (bestText != null) {
            return new DecodedTextResult(bestText, bestLabel);
        }

        // 5. Permissive fallback when a few stray invalid bytes exist
        for (String csName : candidates) {
            try {
                Charset cs = Charset.forName(csName);
                String decoded = new String(bytes, cs);
                int score = scoreDecodedLegacyCjk(decoded, csName);
                if (score > bestScore) {
                    bestScore = score;
                    bestText = decoded;
                    bestLabel = displayCharsetLabel(csName);
                }
            } catch (Throwable ignored3) {}
        }
        if (bestText != null) {
            return new DecodedTextResult(bestText, bestLabel);
        }
        return new DecodedTextResult(new String(bytes, StandardCharsets.UTF_8), "UTF-8");
    }

    private static String normalizeRequestedCharsetName(String pref) {
        String lower = pref.toLowerCase(Locale.ROOT);
        if ("cp949".equals(lower) || "euc-kr".equals(lower) || "ms949".equals(lower)) return "x-windows-949";
        if ("shift-jis".equals(lower) || "shift_jis".equals(lower) || "sjis".equals(lower) || "ms932".equals(lower)) return "MS932";
        if ("gbk".equals(lower) || "gb2312".equals(lower) || "gb18030".equals(lower)) return "GBK";
        if ("big5".equals(lower)) return "Big5";
        if ("utf-16".equals(lower) || "utf16".equals(lower)) return "UTF-16";
        if ("utf-16le".equals(lower)) return "UTF-16LE";
        if ("utf-16be".equals(lower)) return "UTF-16BE";
        return "UTF-8";
    }

    private static String displayCharsetLabel(String csName) {
        if ("x-windows-949".equalsIgnoreCase(csName)) return "CP949";
        if ("MS932".equalsIgnoreCase(csName)) return "Shift-JIS";
        if ("GBK".equalsIgnoreCase(csName)) return "GBK";
        if ("Big5".equalsIgnoreCase(csName)) return "Big5";
        return csName.toUpperCase(Locale.ROOT);
    }

    private static int scoreDecodedLegacyCjk(String text, String csName) {
        if (text == null || text.isEmpty()) return 0;
        int limit = Math.min(text.length(), 4096);
        int hangul = 0;
        int kana = 0;
        int cjk = 0;
        int halfKana = 0;
        int replacement = 0;
        int weirdCtrl = 0;
        int cjkPunct = 0;
        for (int i = 0; i < limit; i++) {
            char c = text.charAt(i);
            if (c == '\uFFFD') {
                replacement++;
            } else if (c < 0x20 && c != '\n' && c != '\r' && c != '\t') {
                weirdCtrl++;
            } else if (c >= 0xAC00 && c <= 0xD7A3) {
                hangul++;
            } else if ((c >= 0x3040 && c <= 0x309F) || (c >= 0x30A0 && c <= 0x30FF)) {
                kana++;
            } else if (c >= 0x4E00 && c <= 0x9FFF) {
                cjk++;
            } else if (c >= 0xFF61 && c <= 0xFF9F) {
                halfKana++;
            } else if ((c >= 0x3000 && c <= 0x303F) || (c >= 0xFF01 && c <= 0xFF60)) {
                cjkPunct++;
            }
        }
        int score = cjkPunct * 3 - replacement * 40 - weirdCtrl * 25 - halfKana * 6;
        if ("MS932".equals(csName)) {
            score += kana * 10 + cjk * 4 - hangul * 15;
        } else if ("x-windows-949".equals(csName)) {
            // Genuine Korean text has dense Hangul; Shift-JIS bytes decoded as CP949 often mix stray Hangul + CJK
            score += hangul * 8 + cjk * 2 - kana * 4;
        } else if ("GBK".equals(csName) || "Big5".equals(csName)) {
            score += cjk * 6 - hangul * 12 - kana * 6;
        }
        return score;
    }

    private static byte[] readFileBytes(File file) throws IOException {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(file.length(), 65536L))) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    public static void writeUtf8FileAtomic(File target, String content) {
        if (target == null || content == null) return;
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        File tmp = new File(parent, target.getName() + ".tmp");
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(content.getBytes(StandardCharsets.UTF_8));
                fos.getFD().sync();
            }
            if (!tmp.renameTo(target)) {
                try (FileOutputStream fos = new FileOutputStream(target)) {
                    fos.write(content.getBytes(StandardCharsets.UTF_8));
                }
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        } catch (Throwable ignored) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }
}
