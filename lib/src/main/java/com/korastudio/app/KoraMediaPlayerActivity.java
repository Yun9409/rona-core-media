package com.korastudio.app;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.graphics.drawable.DrawableCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import com.rona.core.media.R;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.util.VLCVideoLayout;

/**
 * Dedicated LibVLC Native Media Player Activity for RONA (`rona-mod-media`).
 * Supports 60fps touch gestures (double-tap cumulative seek, horizontal precision seek HUD,
 * left brightness drag with exit restoration, right smooth volume drag, long-press 2x speed,
 * pinch zoom & aspect-ratio cycling, touch lock), background voice-pack playback with notification
 * controls, FileProvider external player fallback, and real-time `.ko.srt` Korean subtitle overlay.
 */
public class KoraMediaPlayerActivity extends AppCompatActivity implements KoraMediaPlaybackService.SessionObserver {
    public static final String EXTRA_ITEM_ID = "rona_media_item_id";
    public static final String EXTRA_TRACK_INDEX = "rona_media_track_index";
    public static final String EXTRA_PLAYLIST_ID = "rona_media_playlist_id";
    public static final String EXTRA_START_POS_MS = "rona_media_start_pos_ms";
    public static final String EXTRA_HAS_BG_OVERRIDE = "rona_media_has_bg_override";
    public static final String EXTRA_BG_PLAY = "rona_media_bg_play";
    public static final String EXTRA_HAS_KO_SUB_OVERRIDE = "rona_media_has_ko_sub_override";
    public static final String EXTRA_KO_SUB = "rona_media_ko_sub";
    public static final String EXTRA_RESUME_EXISTING_SESSION = "rona_media_resume_existing";

    private static final int GESTURE_NONE = 0;
    private static final int GESTURE_SEEK = 1;
    private static final int GESTURE_BRIGHTNESS = 2;
    private static final int GESTURE_VOLUME = 3;

    private static final long AUTO_HIDE_CONTROLS_MS = 3800L;
    private static final long DOUBLE_TAP_ACCUM_WINDOW_MS = 720L;

    private static final MediaPlayer.ScaleType[] SCALE_MODES = new MediaPlayer.ScaleType[] {
        MediaPlayer.ScaleType.SURFACE_BEST_FIT,
        MediaPlayer.ScaleType.SURFACE_FIT_SCREEN,
        MediaPlayer.ScaleType.SURFACE_FILL,
        MediaPlayer.ScaleType.SURFACE_16_9,
        MediaPlayer.ScaleType.SURFACE_4_3,
        MediaPlayer.ScaleType.SURFACE_ORIGINAL
    };

    private static final String[] SCALE_LABELS = new String[] {
        "화면 맞춤",
        "화면 채우기",
        "늘리기",
        "16:9",
        "4:3",
        "원본 1:1"
    };

    private static final float[] SPEED_PRESETS = new float[] { 0.75f, 1.0f, 1.25f, 1.5f, 2.0f };
    private static final int ORIENTATION_AUTO = 0;
    private static final int ORIENTATION_LANDSCAPE = 1;
    private static final int ORIENTATION_PORTRAIT = 2;

    private static final int COLOR_ICON_DEFAULT = Color.parseColor("#F1F5F9");
    private static final int COLOR_ICON_ACCENT = Color.parseColor("#38BDF8");
    private static final int COLOR_ICON_ACTIVE_BLUE = Color.parseColor("#E0F2FE");
    private static final int COLOR_ICON_ACTIVE_GREEN = Color.parseColor("#D1FAE5");
    private static final int COLOR_ICON_WARN = Color.parseColor("#FBBF24");
    private static final int COLOR_ICON_SUCCESS = Color.parseColor("#34D399");

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private AudioManager audioManager;

    // Settings-driven gesture parameters
    private int doubleTapSeekSec = 10;
    private float longPressSpeed = 2.0f;
    private float seekSensitivity = 1.0f;
    private float verticalSensitivity = 1.0f;
    private int subtitleFontSizeSp = 18;
    private int subtitleBottomMarginDp = 48;

    // Brightness restoration state
    private float initialWindowBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
    private float activeBrightness = -1.0f;
    private boolean brightnessRestored = false;

    // Views
    private FrameLayout rootContainer;
    private FrameLayout videoZoomContainer;
    private VLCVideoLayout vlcVideoLayout;
    private LinearLayout audioStageCard;
    private TextView audioStageBadgeLabel;
    private TextView audioStageTitle;
    private TextView audioStageSubtitle;
    private LinearLayout audioControlsRow;
    private ImageButton audioPrevBtn;
    private ImageButton audioPlayPauseBtn;
    private ImageButton audioNextBtn;

    private TextView koSubtitleView;
    private LinearLayout topBadgesCol;
    private LinearLayout subtitleStatusBadge;
    private ProgressBar subtitleStatusSpinner;
    private ImageView subtitleStatusIcon;
    private TextView subtitleStatusText;
    private TextView subtitleStatusStopBtn;
    private TextView speedHoldBadge;

    // Center & Side Gesture HUDs
    private LinearLayout centerPlayOverlay;
    private ImageButton centerPrevBtn;
    private ImageButton centerNextBtn;
    private LinearLayout centerHudCard;
    private ImageView centerHudIcon;
    private TextView centerHudTitle;
    private TextView centerHudValue;
    private ProgressBar centerHudBar;
    private TextView leftRippleBadge;
    private TextView rightRippleBadge;

    // Chrome controls
    private LinearLayout topChromeBar;
    private ImageButton backBtn;
    private ImageButton extPlayerBtn;
    private TextView titleText;
    private DistributedChipRow topAudioChipsSlot;
    private DistributedChipRow topVideoActionsRow;
    private TextView trackCountBadge;
    private TextView tracksBtn;
    private TextView rotateChip;
    private TextView subToggleChip;
    private TextView srtTranslateChip;
    private TextView bgToggleChip;
    private TextView aspectChip;
    private TextView speedChip;

    private LinearLayout bottomChromeBar;
    private LinearLayout bottomControlsContainer;
    private DistributedChipRow bottomPrimaryRow;
    private DistributedChipRow bottomVideoRow;
    private TextView elapsedTimeText;
    private TextView totalTimeText;
    private SeekBar timelineSeekBar;
    private ImageButton playPauseBtn;
    private TextView lockUnlockFloatingBtn;

    // Runtime UI & gesture state
    private boolean isAudioMode = false;
    private boolean controlsVisible = true;
    private boolean touchLocked = false;
    private boolean userScrubbingSeekBar = false;
    private int currentScaleModeIdx = 0;
    private int orientationMode = ORIENTATION_AUTO;
    private float currentPinchZoom = 1.0f;

    private int gestureMode = GESTURE_NONE;
    private boolean isPinching = false;
    private boolean isLongPressSpeedActive = false;
    private float touchDownX = 0f;
    private float touchDownY = 0f;
    private long seekDragStartPosMs = 0L;
    private long seekDragTargetPosMs = 0L;
    private long lastFastScrubDispatchAt = 0L;
    private float dragStartBrightness = 0.5f;
    private float dragStartVolumeFraction = 0.5f;
    private int touchSlopPx = 24;
    private int topEdgeGuardPx = 36;
    private int bottomEdgeGuardPx = 44;
    private int sideEdgeGuardPx = 24;
    private int safeInsetLeft = 0;
    private int safeInsetTop = 0;
    private int safeInsetRight = 0;
    private int safeInsetBottom = 0;
    private int gestureSideInset = 0;
    private boolean windowInsetsApplied = false;

    // Cumulative double-tap state
    private int cumulativeLeftTapSec = 0;
    private long lastLeftTapAt = 0L;
    private int cumulativeRightTapSec = 0;
    private long lastRightTapAt = 0L;

    private ScaleGestureDetector scaleDetector;
    private GestureDetector gestureDetector;

    private final Runnable hideControlsRunnable = () -> {
        if (!userScrubbingSeekBar && !touchLocked) {
            setControlsVisible(false);
        }
    };

    private final Runnable hideCenterHudRunnable = () -> {
        if (centerHudCard != null) centerHudCard.setVisibility(View.GONE);
        if (audioStageCard != null) audioStageCard.setAlpha(1.0f);
        if (centerPlayOverlay != null && !isAudioMode && controlsVisible && !touchLocked) {
            centerPlayOverlay.setVisibility(View.VISIBLE);
        }
    };

    private final Runnable hideLeftRippleRunnable = () -> {
        cumulativeLeftTapSec = 0;
        if (leftRippleBadge != null) leftRippleBadge.setVisibility(View.GONE);
    };

    private final Runnable hideRightRippleRunnable = () -> {
        cumulativeRightTapSec = 0;
        if (rightRippleBadge != null) rightRippleBadge.setVisibility(View.GONE);
    };

    private final Runnable hideUnlockPillRunnable = () -> {
        if (touchLocked && lockUnlockFloatingBtn != null) {
            lockUnlockFloatingBtn.setVisibility(View.GONE);
        }
    };

    private final Runnable hideSubStatusRunnable = () -> {
        if (subtitleStatusBadge != null) {
            subtitleStatusBadge.setVisibility(View.GONE);
        }
    };

    private final Runnable uiTickerRunnable = new Runnable() {
        @Override
        public void run() {
            syncProgressAndSubtitles();
            uiHandler.postDelayed(this, 100L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        try {
            WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                getWindow().getAttributes().layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                getWindow().getAttributes().layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            }
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            initialWindowBrightness = getWindow().getAttributes().screenBrightness;
            audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);

            touchSlopPx = ViewConfiguration.get(this).getScaledTouchSlop();
            topEdgeGuardPx = dp(36);
            bottomEdgeGuardPx = dp(44);
            sideEdgeGuardPx = dp(24);

            loadUserMediaSettings();
            buildPlayerUi();
            setupWindowInsetsHandling();
            setupGestureDetectors();
            applyImmersiveFullscreen();

            getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
                @Override
                public void handleOnBackPressed() {
                    if (touchLocked) {
                        Toast.makeText(KoraMediaPlayerActivity.this, "터치 잠금 상태입니다. 자물쇠 버튼을 눌러 해제하세요.", Toast.LENGTH_SHORT).show();
                        revealUnlockPillTemporarily();
                        return;
                    }
                    exitPlayerCleanly();
                }
            });

            KoraMediaPlaybackService.addObserver(this);
            handleLaunchIntent(getIntent());
        } catch (Throwable fatalErr) {
            Toast.makeText(
                this,
                "내장 미디어 플레이어 초기화 오류: " + (fatalErr.getMessage() != null ? fatalErr.getMessage() : fatalErr.getClass().getSimpleName()),
                Toast.LENGTH_LONG
            ).show();
            finish();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        try {
            setIntent(intent);
            loadUserMediaSettings();
            handleLaunchIntent(intent);
        } catch (Throwable err) {
            Toast.makeText(
                this,
                "미디어 전환 중 오류: " + (err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName()),
                Toast.LENGTH_LONG
            ).show();
        }
    }

    private void loadUserMediaSettings() {
        JSONObject s = KoraMediaVaultManager.getSettings(this);
        doubleTapSeekSec = Math.max(3, Math.min(60, s.optInt("doubleTapSeekSec", 10)));
        longPressSpeed = (float) Math.max(1.25, Math.min(4.0, s.optDouble("longPressSpeed", 2.0)));
        seekSensitivity = (float) Math.max(0.3, Math.min(3.0, s.optDouble("seekSensitivity", 1.0)));
        verticalSensitivity = (float) Math.max(0.3, Math.min(3.0, s.optDouble("verticalSensitivity", 1.0)));
        subtitleFontSizeSp = Math.max(12, Math.min(34, s.optInt("subtitleFontSizeSp", 18)));
        subtitleBottomMarginDp = Math.max(16, Math.min(140, s.optInt("subtitleBottomMarginDp", 48)));
    }

    private void handleLaunchIntent(Intent intent) {
        if (intent != null && intent.getBooleanExtra(EXTRA_RESUME_EXISTING_SESSION, false)) {
            KoraMediaPlaybackService.QueueTrack existing = KoraMediaPlaybackService.getCurrentTrack();
            if (existing != null) {
                updateUiForTrack(existing, KoraMediaPlaybackService.getCurrentIndex(), KoraMediaPlaybackService.getQueueSnapshot().size());
                syncControlChips();
                return;
            }
        }

        JSONObject settings = KoraMediaVaultManager.getSettings(this);
        String playlistId = intent != null ? intent.getStringExtra(EXTRA_PLAYLIST_ID) : null;
        String itemId = intent != null ? intent.getStringExtra(EXTRA_ITEM_ID) : null;
        int requestedTrackIdx = intent != null ? intent.getIntExtra(EXTRA_TRACK_INDEX, -1) : -1;
        long startPosOverride = intent != null ? intent.getLongExtra(EXTRA_START_POS_MS, -1L) : -1L;

        List<KoraMediaPlaybackService.QueueTrack> queue = new ArrayList<>();
        int startQueueIdx = 0;

        try {
            if (playlistId != null && !playlistId.trim().isEmpty()) {
                JSONArray playlists = KoraMediaVaultManager.getPlaylists(this);
                JSONObject matchedPl = null;
                for (int i = 0; i < playlists.length(); i++) {
                    JSONObject pl = playlists.optJSONObject(i);
                    if (pl != null && playlistId.equals(pl.optString("id", ""))) {
                        matchedPl = pl;
                        break;
                    }
                }
                if (matchedPl != null) {
                    String plName = matchedPl.optString("name", "재생목록");
                    JSONArray items = matchedPl.optJSONArray("items");
                    if (items != null) {
                        for (int i = 0; i < items.length(); i++) {
                            JSONObject ref = items.optJSONObject(i);
                            if (ref == null) continue;
                            String refItemId = ref.optString("itemId", "");
                            int refTrackIdx = ref.optInt("trackIndex", 0);
                            String refRel = ref.optString("relPath", "");
                            File f = KoraMediaVaultManager.resolveTrackFile(this, refItemId, refTrackIdx, refRel);
                            if (f != null && f.isFile()) {
                                String tTitle = ref.optString("title", KoraMediaVaultManager.stripExtension(f.getName()));
                                File refItemDir = KoraMediaVaultManager.resolveVaultItemDir(this, refItemId);
                                List<File> matchedSubs = KoraMediaVaultManager.findMatchedSubtitlesForTrack(refItemDir, f);
                                queue.add(new KoraMediaPlaybackService.QueueTrack(
                                    refItemId,
                                    refTrackIdx,
                                    tTitle,
                                    plName,
                                    f,
                                    KoraMediaVaultManager.isAudioExtension(f.getName()),
                                    0L,
                                    matchedSubs
                                ));
                            }
                        }
                    }
                    if (requestedTrackIdx >= 0 && requestedTrackIdx < queue.size()) {
                        startQueueIdx = requestedTrackIdx;
                    }
                }
            } else if (itemId != null && !itemId.trim().isEmpty()) {
                File dir = KoraMediaVaultManager.resolveVaultItemDir(this, itemId);
                if (dir != null && dir.isDirectory()) {
                    JSONObject vaultSnapshot = KoraMediaVaultManager.listVaultItems(this);
                    JSONArray allItems = vaultSnapshot.optJSONArray("items");
                    JSONObject itemMeta = null;
                    if (allItems != null) {
                        for (int i = 0; i < allItems.length(); i++) {
                            JSONObject cand = allItems.optJSONObject(i);
                            if (cand != null && itemId.equals(cand.optString("id", ""))) {
                                itemMeta = cand;
                                break;
                            }
                        }
                    }
                    String packTitle = itemMeta != null ? itemMeta.optString("title", dir.getName()) : dir.getName();
                    JSONArray tracksArr = itemMeta != null ? itemMeta.optJSONArray("tracks") : null;
                    List<File> files = KoraMediaVaultManager.collectMediaFilesSorted(dir);
                    List<File> subtitleFiles = KoraMediaVaultManager.collectSubtitleFilesSorted(dir);
                    KoraMediaVaultManager.SubtitleMatchPlan subPlan =
                        KoraMediaVaultManager.matchSubtitles(dir, files, subtitleFiles);
                    java.util.Map<String, Integer> nameFreq = new java.util.HashMap<>();
                    for (File mf : files) {
                        String key = mf.getName().toLowerCase(java.util.Locale.ROOT);
                        Integer cnt = nameFreq.get(key);
                        nameFreq.put(key, cnt == null ? 1 : (cnt + 1));
                    }
                    for (int i = 0; i < files.size(); i++) {
                        File f = files.get(i);
                        JSONObject tJson = (tracksArr != null && i < tracksArr.length()) ? tracksArr.optJSONObject(i) : null;
                        long resumeMs = tJson != null ? tJson.optLong("resumePositionMs", 0L) : 0L;
                        String baseName = KoraMediaVaultManager.stripExtension(f.getName());
                        Integer dupCount = nameFreq.get(f.getName().toLowerCase(java.util.Locale.ROOT));
                        String trackTitle;
                        if (files.size() == 1) {
                            trackTitle = packTitle;
                        } else if (dupCount != null && dupCount > 1 && f.getParentFile() != null && !f.getParentFile().equals(dir)) {
                            trackTitle = f.getParentFile().getName() + " / " + baseName;
                        } else {
                            trackTitle = baseName;
                        }
                        List<File> matchedSubs = null;
                        try {
                            matchedSubs = subPlan.matchedByMediaCanonicalPath.get(f.getCanonicalPath());
                        } catch (Throwable ignored) {}
                        queue.add(new KoraMediaPlaybackService.QueueTrack(
                            itemId,
                            i,
                            trackTitle,
                            packTitle,
                            f,
                            KoraMediaVaultManager.isAudioExtension(f.getName()),
                            resumeMs,
                            matchedSubs
                        ));
                    }
                    int savedResumeTrack = itemMeta != null ? itemMeta.optInt("resumeTrackIndex", 0) : 0;
                    int effIdx = requestedTrackIdx >= 0 ? requestedTrackIdx : savedResumeTrack;
                    if (effIdx >= 0 && effIdx < queue.size()) {
                        startQueueIdx = effIdx;
                    }
                }
            }
        } catch (Exception e) {
            Toast.makeText(this, "미디어를 불러오지 못했습니다: " + e.getMessage(), Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        if (queue.isEmpty()) {
            Toast.makeText(this, "재생할 수 있는 미디어 파일이 없습니다.", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        final KoraMediaPlaybackService.QueueTrack initialTrack = queue.get(startQueueIdx);
        boolean defaultBg = initialTrack.isAudio
            ? settings.optBoolean("backgroundPlayForAudio", true)
            : settings.optBoolean("backgroundPlayForVideo", false);
        boolean bgEnabled = (intent != null && intent.getBooleanExtra(EXTRA_HAS_BG_OVERRIDE, false))
            ? intent.getBooleanExtra(EXTRA_BG_PLAY, defaultBg)
            : defaultBg;

        boolean defaultKoSub = settings.optBoolean("koSubtitleEnabled", false);
        boolean koSubEnabled = (intent != null && intent.getBooleanExtra(EXTRA_HAS_KO_SUB_OVERRIDE, false))
            ? intent.getBooleanExtra(EXTRA_KO_SUB, defaultKoSub)
            : defaultKoSub;

        try {
            applyOrientationMode(orientationMode, false);

            KoraMediaPlaybackService.startQueue(
                this,
                queue,
                startQueueIdx,
                startPosOverride,
                bgEnabled,
                koSubEnabled,
                vlcVideoLayout
            );
            updateUiForTrack(initialTrack, startQueueIdx, queue.size());
            syncControlChips();
            scheduleAutoHideControls();
        } catch (Throwable startErr) {
            showStartupFallbackDialog(initialTrack.file, startErr);
        }
    }

    private void showStartupFallbackDialog(final File fallbackFile, Throwable err) {
        String detail = (err != null && err.getMessage() != null && !err.getMessage().isEmpty())
            ? err.getMessage()
            : (err != null ? err.getClass().getSimpleName() : "알 수 없는 오류");
        if (isFinishing() || isDestroyed()) return;
        if (fallbackFile != null && fallbackFile.isFile()) {
            try {
                new AlertDialog.Builder(this)
                    .setTitle("내장 미디어 엔진 시작 오류")
                    .setMessage("LibVLC 내장 플레이어를 시작하지 못했습니다 (" + detail + ").\n외부 미디어 플레이어(FileProvider)로 재생하시겠습니까?")
                    .setCancelable(false)
                    .setPositiveButton("외부 플레이어로 열기", (d, w) -> {
                        try {
                            KoraMediaVaultManager.launchExternalPlayer(this, fallbackFile);
                        } catch (Exception extErr) {
                            Toast.makeText(this, "외부 플레이어 실행 실패: " + extErr.getMessage(), Toast.LENGTH_LONG).show();
                        }
                        finish();
                    })
                    .setNegativeButton("닫기", (d, w) -> finish())
                    .show();
                return;
            } catch (Throwable ignored) {}
        }
        Toast.makeText(this, "미디어 재생을 시작할 수 없습니다: " + detail, Toast.LENGTH_LONG).show();
        finish();
    }

    @Override
    protected void onStart() {
        super.onStart();
        try {
            applyImmersiveFullscreen();
            if (vlcVideoLayout != null) {
                if (!KoraMediaPlaybackService.areVideoViewsAttached()) {
                    KoraMediaPlaybackService.attachVideoSurface(vlcVideoLayout);
                }
                MediaPlayer mp = KoraMediaPlaybackService.getMediaPlayer();
                if (mp != null && !mp.isReleased()) {
                    mp.setVideoScale(SCALE_MODES[currentScaleModeIdx]);
                }
            }
            uiHandler.removeCallbacks(uiTickerRunnable);
            uiHandler.post(uiTickerRunnable);
        } catch (Throwable err) {
            Toast.makeText(
                this,
                "비디오 화면 연결 오류: " + (err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName()),
                Toast.LENGTH_LONG
            ).show();
        }
    }

    @Override
    protected void onStop() {
        uiHandler.removeCallbacks(uiTickerRunnable);
        if (!isChangingConfigurations()) {
            boolean keepBg = KoraMediaPlaybackService.isBackgroundPlayEnabled();
            KoraMediaPlaybackService.detachVideoSurfaceForBackground(keepBg);
        }
        super.onStop();
    }

    @Override
    public void finish() {
        restoreInitialBrightness();
        super.finish();
    }

    @Override
    protected void onDestroy() {
        KoraMediaPlaybackService.removeObserver(this);
        uiHandler.removeCallbacksAndMessages(null);
        restoreInitialBrightness();
        if (!isChangingConfigurations() && isFinishing()) {
            if (!KoraMediaPlaybackService.isBackgroundPlayEnabled()) {
                KoraMediaPlaybackService.stopSessionCompletely(this);
            }
        }
        super.onDestroy();
    }

    private void exitPlayerCleanly() {
        restoreInitialBrightness();
        if (KoraMediaPlaybackService.isBackgroundPlayEnabled()) {
            MediaPlayer mp = KoraMediaPlaybackService.getMediaPlayer();
            if (mp != null && !mp.isReleased() && mp.isPlaying()) {
                Toast.makeText(this, "백그라운드 재생이 상단 알림에서 계속됩니다.", Toast.LENGTH_SHORT).show();
                finish();
                return;
            }
        }
        KoraMediaPlaybackService.stopSessionCompletely(this);
        finish();
    }

    private void restoreInitialBrightness() {
        if (brightnessRestored) return;
        brightnessRestored = true;
        try {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.screenBrightness = initialWindowBrightness;
            getWindow().setAttributes(lp);
        } catch (Throwable ignored) {}
    }

    private void applyImmersiveFullscreen() {
        WindowInsetsControllerCompat controller = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        if (controller != null) {
            controller.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            controller.hide(WindowInsetsCompat.Type.systemBars());
        }
    }

    // ==================== Programmatic 60fps HUD Construction ====================

    private void buildPlayerUi() {
        rootContainer = new FrameLayout(this);
        rootContainer.setBackgroundColor(Color.BLACK);
        rootContainer.setLayoutParams(new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ));

        // 1. Pinch-zoomable LibVLC video stage
        videoZoomContainer = new FrameLayout(this);
        vlcVideoLayout = new VLCVideoLayout(this);
        videoZoomContainer.addView(vlcVideoLayout, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.CENTER
        ));
        rootContainer.addView(videoZoomContainer, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.CENTER
        ));

        // 2. Touch gesture capture layer (sits below interactive audio card and HUD buttons)
        View gestureOverlay = new View(this);
        gestureOverlay.setOnTouchListener(this::handleStageTouch);
        rootContainer.addView(gestureOverlay, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ));

        // 3. Audio / Voice-pack center glass stage (vertical layout: badge -> title -> subtitle -> controls)
        audioStageCard = new LinearLayout(this);
        audioStageCard.setOrientation(LinearLayout.VERTICAL);
        audioStageCard.setGravity(Gravity.CENTER_HORIZONTAL);
        audioStageCard.setPadding(dp(24), dp(22), dp(24), dp(22));
        audioStageCard.setBackground(makeRoundedBg(Color.parseColor("#CC141720"), dp(22), Color.parseColor("#33FFFFFF"), dp(1)));
        audioStageCard.setVisibility(View.GONE);

        LinearLayout audioBadgeRow = new LinearLayout(this);
        audioBadgeRow.setOrientation(LinearLayout.HORIZONTAL);
        audioBadgeRow.setGravity(Gravity.CENTER_VERTICAL);

        ImageView audioBadgeIcon = new ImageView(this);
        audioBadgeIcon.setImageResource(R.drawable.ic_player_headphones);
        audioBadgeIcon.setImageTintList(ColorStateList.valueOf(COLOR_ICON_ACCENT));
        audioBadgeIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        audioBadgeRow.addView(audioBadgeIcon, new LinearLayout.LayoutParams(dp(18), dp(18)));

        audioStageBadgeLabel = new TextView(this);
        audioStageBadgeLabel.setText("오디오");
        audioStageBadgeLabel.setTextColor(COLOR_ICON_ACCENT);
        audioStageBadgeLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        audioStageBadgeLabel.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams badgeLabelLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        badgeLabelLp.setMarginStart(dp(6));
        audioBadgeRow.addView(audioStageBadgeLabel, badgeLabelLp);
        audioStageCard.addView(audioBadgeRow);

        audioStageTitle = new TextView(this);
        audioStageTitle.setTextColor(Color.WHITE);
        audioStageTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        audioStageTitle.setTypeface(Typeface.DEFAULT_BOLD);
        audioStageTitle.setGravity(Gravity.CENTER);
        audioStageTitle.setMaxLines(2);
        audioStageTitle.setEllipsize(TextUtils.TruncateAt.END);
        audioStageTitle.setLineSpacing(dp(2), 1.0f);
        LinearLayout.LayoutParams audioTitleLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        audioTitleLp.topMargin = dp(12);
        audioStageCard.addView(audioStageTitle, audioTitleLp);

        audioStageSubtitle = new TextView(this);
        audioStageSubtitle.setTextColor(Color.parseColor("#94A3B8"));
        audioStageSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        audioStageSubtitle.setGravity(Gravity.CENTER);
        audioStageSubtitle.setMaxLines(1);
        audioStageSubtitle.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams audioSubLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        audioSubLp.topMargin = dp(6);
        audioStageCard.addView(audioStageSubtitle, audioSubLp);

        audioControlsRow = new LinearLayout(this);
        audioControlsRow.setOrientation(LinearLayout.HORIZONTAL);
        audioControlsRow.setGravity(Gravity.CENTER);

        audioPrevBtn = makeCircleIconButton(R.drawable.ic_player_prev, "이전 트랙", 52, 26, false);
        audioPrevBtn.setVisibility(View.GONE);
        audioPrevBtn.setOnClickListener(v -> {
            KoraMediaPlaybackService.playPreviousOrRewind(this);
            scheduleAutoHideControls();
        });
        LinearLayout.LayoutParams audioPrevLp = new LinearLayout.LayoutParams(dp(52), dp(52));
        audioPrevLp.setMarginEnd(dp(20));
        audioControlsRow.addView(audioPrevBtn, audioPrevLp);

        audioPlayPauseBtn = makeCircleIconButton(R.drawable.ic_player_pause, "재생 또는 일시정지", 64, 34, true);
        audioPlayPauseBtn.setOnClickListener(v -> {
            KoraMediaPlaybackService.togglePlayPause();
            syncPlayPauseButton();
            scheduleAutoHideControls();
        });
        audioControlsRow.addView(audioPlayPauseBtn, new LinearLayout.LayoutParams(dp(64), dp(64)));

        audioNextBtn = makeCircleIconButton(R.drawable.ic_player_next, "다음 트랙", 52, 26, false);
        audioNextBtn.setVisibility(View.GONE);
        audioNextBtn.setOnClickListener(v -> {
            KoraMediaPlaybackService.playNext(this);
            scheduleAutoHideControls();
        });
        LinearLayout.LayoutParams audioNextLp = new LinearLayout.LayoutParams(dp(52), dp(52));
        audioNextLp.setMarginStart(dp(20));
        audioControlsRow.addView(audioNextBtn, audioNextLp);

        LinearLayout.LayoutParams audioCtrlLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        audioCtrlLp.topMargin = dp(22);
        audioStageCard.addView(audioControlsRow, audioCtrlLp);

        int audioStageWidth = Math.min(dp(340), Math.max(dp(260), getResources().getDisplayMetrics().widthPixels - dp(40)));
        FrameLayout.LayoutParams audioCardLp = new FrameLayout.LayoutParams(
            audioStageWidth,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        );
        rootContainer.addView(audioStageCard, audioCardLp);

        // 4. Real-time Korean Subtitle (.ko.srt) Overlay
        koSubtitleView = new TextView(this);
        koSubtitleView.setTextColor(Color.WHITE);
        koSubtitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, subtitleFontSizeSp);
        koSubtitleView.setTypeface(Typeface.DEFAULT_BOLD);
        koSubtitleView.setGravity(Gravity.CENTER);
        koSubtitleView.setMaxLines(4);
        koSubtitleView.setLineSpacing(dp(2), 1.05f);
        koSubtitleView.setPadding(dp(18), dp(8), dp(18), dp(8));
        koSubtitleView.setShadowLayer(6f, 0f, 2f, Color.BLACK);
        koSubtitleView.setBackground(makeRoundedBg(Color.parseColor("#B80B0D13"), dp(12), 0, 0));
        koSubtitleView.setVisibility(View.GONE);
        FrameLayout.LayoutParams subLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL
        );
        subLp.setMargins(dp(28), 0, dp(28), dp(subtitleBottomMarginDp + 44));
        rootContainer.addView(koSubtitleView, subLp);

        // 5. Top Floating Badges (2.0x Long-Press Speed & Subtitle Status)
        topBadgesCol = new LinearLayout(this);
        topBadgesCol.setOrientation(LinearLayout.VERTICAL);
        topBadgesCol.setGravity(Gravity.CENTER_HORIZONTAL);

        speedHoldBadge = new TextView(this);
        speedHoldBadge.setTextColor(Color.WHITE);
        speedHoldBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        speedHoldBadge.setTypeface(Typeface.DEFAULT_BOLD);
        speedHoldBadge.setGravity(Gravity.CENTER_VERTICAL);
        speedHoldBadge.setCompoundDrawablePadding(dp(6));
        setTextViewStartIcon(speedHoldBadge, R.drawable.ic_player_fast_forward, 16, COLOR_ICON_DEFAULT);
        speedHoldBadge.setPadding(dp(14), dp(7), dp(14), dp(7));
        speedHoldBadge.setBackground(makeRoundedBg(Color.parseColor("#D90284C7"), dp(999), Color.parseColor("#55FFFFFF"), dp(1)));
        speedHoldBadge.setVisibility(View.GONE);
        topBadgesCol.addView(speedHoldBadge);

        subtitleStatusBadge = new LinearLayout(this);
        subtitleStatusBadge.setOrientation(LinearLayout.HORIZONTAL);
        subtitleStatusBadge.setGravity(Gravity.CENTER_VERTICAL);
        subtitleStatusBadge.setPadding(dp(14), dp(7), dp(14), dp(7));
        subtitleStatusBadge.setBackground(makeRoundedBg(Color.parseColor("#CC111827"), dp(999), Color.parseColor("#3338BDF8"), dp(1)));
        subtitleStatusBadge.setVisibility(View.GONE);

        subtitleStatusSpinner = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        subtitleStatusSpinner.setIndeterminate(true);
        subtitleStatusSpinner.setIndeterminateTintList(ColorStateList.valueOf(COLOR_ICON_ACCENT));
        subtitleStatusSpinner.setVisibility(View.GONE);
        subtitleStatusBadge.addView(subtitleStatusSpinner, new LinearLayout.LayoutParams(dp(15), dp(15)));

        subtitleStatusIcon = new ImageView(this);
        subtitleStatusIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        subtitleStatusIcon.setVisibility(View.GONE);
        subtitleStatusBadge.addView(subtitleStatusIcon, new LinearLayout.LayoutParams(dp(15), dp(15)));

        subtitleStatusText = new TextView(this);
        subtitleStatusText.setTextColor(Color.parseColor("#E2E8F0"));
        subtitleStatusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        LinearLayout.LayoutParams subTextLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        subTextLp.setMarginStart(dp(6));
        subtitleStatusBadge.addView(subtitleStatusText, subTextLp);

        subtitleStatusStopBtn = new TextView(this);
        subtitleStatusStopBtn.setText("중지");
        subtitleStatusStopBtn.setTextColor(Color.parseColor("#FECDD3"));
        subtitleStatusStopBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        subtitleStatusStopBtn.setTypeface(Typeface.DEFAULT_BOLD);
        subtitleStatusStopBtn.setPadding(dp(8), dp(3), dp(8), dp(3));
        subtitleStatusStopBtn.setBackground(makeRoundedBg(Color.parseColor("#99BE123C"), dp(999), Color.parseColor("#66FDA4AF"), dp(1)));
        subtitleStatusStopBtn.setVisibility(View.GONE);
        subtitleStatusStopBtn.setOnClickListener(v -> {
            KoraMediaPlaybackService.cancelStaticSrtTranslation();
            syncControlChips();
        });
        LinearLayout.LayoutParams subStopLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        subStopLp.setMarginStart(dp(8));
        subtitleStatusBadge.addView(subtitleStatusStopBtn, subStopLp);

        LinearLayout.LayoutParams subStatusLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        subStatusLp.topMargin = dp(6);
        topBadgesCol.addView(subtitleStatusBadge, subStatusLp);

        FrameLayout.LayoutParams badgesLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP | Gravity.CENTER_HORIZONTAL
        );
        badgesLp.topMargin = dp(112);
        rootContainer.addView(topBadgesCol, badgesLp);

        // 6. Double-Tap Left / Right Cumulative Seek Pills
        leftRippleBadge = makeDoubleTapPill(R.drawable.ic_player_fast_rewind, true);
        FrameLayout.LayoutParams leftLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_VERTICAL | Gravity.START
        );
        leftLp.leftMargin = dp(42);
        rootContainer.addView(leftRippleBadge, leftLp);

        rightRippleBadge = makeDoubleTapPill(R.drawable.ic_player_fast_forward, false);
        FrameLayout.LayoutParams rightLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_VERTICAL | Gravity.END
        );
        rightLp.rightMargin = dp(42);
        rootContainer.addView(rightRippleBadge, rightLp);

        // 7. Video Center Play/Pause Overlay & Center Gesture HUD
        buildCenterPlayOverlay();

        centerHudCard = new LinearLayout(this);
        centerHudCard.setOrientation(LinearLayout.VERTICAL);
        centerHudCard.setGravity(Gravity.CENTER);
        centerHudCard.setPadding(dp(22), dp(14), dp(22), dp(14));
        centerHudCard.setBackground(makeRoundedBg(Color.parseColor("#EB0F131C"), dp(16), Color.parseColor("#33FFFFFF"), dp(1)));
        centerHudCard.setVisibility(View.GONE);

        LinearLayout hudHeaderRow = new LinearLayout(this);
        hudHeaderRow.setOrientation(LinearLayout.HORIZONTAL);
        hudHeaderRow.setGravity(Gravity.CENTER_VERTICAL);

        centerHudIcon = new ImageView(this);
        centerHudIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        centerHudIcon.setVisibility(View.GONE);
        LinearLayout.LayoutParams hudIconLp = new LinearLayout.LayoutParams(dp(16), dp(16));
        hudIconLp.setMarginEnd(dp(6));
        hudHeaderRow.addView(centerHudIcon, hudIconLp);

        centerHudTitle = new TextView(this);
        centerHudTitle.setTextColor(Color.parseColor("#94A3B8"));
        centerHudTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        centerHudTitle.setTypeface(Typeface.DEFAULT_BOLD);
        hudHeaderRow.addView(centerHudTitle);
        centerHudCard.addView(hudHeaderRow);

        centerHudValue = new TextView(this);
        centerHudValue.setTextColor(Color.WHITE);
        centerHudValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        centerHudValue.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        centerHudValue.setPadding(0, dp(4), 0, dp(6));
        centerHudCard.addView(centerHudValue);

        centerHudBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        centerHudBar.setMax(1000);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(dp(160), dp(5));
        centerHudCard.addView(centerHudBar, barLp);

        rootContainer.addView(centerHudCard, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ));

        // 8. Top Control Bar
        buildTopChromeBar();

        // 9. Bottom Control Bar
        buildBottomChromeBar();

        // 10. Touch Lock Floating Unlock Button
        lockUnlockFloatingBtn = makeIconChipButton(R.drawable.ic_player_lock_open, "터치 잠금 해제", true);
        lockUnlockFloatingBtn.setPadding(dp(16), dp(10), dp(16), dp(10));
        lockUnlockFloatingBtn.setVisibility(View.GONE);
        lockUnlockFloatingBtn.setOnClickListener(v -> {
            touchLocked = false;
            lockUnlockFloatingBtn.setVisibility(View.GONE);
            if (audioControlsRow != null) {
                audioControlsRow.setVisibility(View.VISIBLE);
            }
            setControlsVisible(true);
            Toast.makeText(this, "터치 잠금이 해제되었습니다.", Toast.LENGTH_SHORT).show();
        });
        FrameLayout.LayoutParams unlockLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_VERTICAL | Gravity.START
        );
        unlockLp.leftMargin = dp(24);
        rootContainer.addView(lockUnlockFloatingBtn, unlockLp);

        setContentView(rootContainer);
    }

    private void setupWindowInsetsHandling() {
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer, (view, windowInsets) -> {
            Insets visibleSysBars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars());
            Insets persistentSysBars = windowInsets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars());
            Insets cutoutInsets = windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout());
            Insets gestureInsets = windowInsets.getInsets(WindowInsetsCompat.Type.systemGestures());

            // Top inset uses strictly max(systemBars.top, displayCutout.top) without systemGestures inflation
            safeInsetTop = Math.max(Math.max(visibleSysBars.top, persistentSysBars.top), cutoutInsets.top);
            // Side insets use systemBars/displayCutout so top/bottom controls align cleanly to screen edges
            safeInsetLeft = Math.max(Math.max(visibleSysBars.left, persistentSysBars.left), cutoutInsets.left);
            safeInsetRight = Math.max(Math.max(visibleSysBars.right, persistentSysBars.right), cutoutInsets.right);
            gestureSideInset = Math.max(gestureInsets.left, gestureInsets.right);
            // Bottom inset preserves systemBars, displayCutout, and gesture/Samsung Wallet clearance
            safeInsetBottom = Math.max(
                Math.max(visibleSysBars.bottom, persistentSysBars.bottom),
                Math.max(cutoutInsets.bottom, gestureInsets.bottom)
            );
            windowInsetsApplied = true;
            applySafeChromeInsets();
            return windowInsets;
        });
        applySafeChromeInsets();
        ViewCompat.requestApplyInsets(rootContainer);
    }

    private void applySafeChromeInsets() {
        boolean isPortrait = getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT;
        int screenWidthDp = getScreenWidthDp();
        int topBreath = dp(6);
        int topPad = windowInsetsApplied
            ? (safeInsetTop + topBreath)
            : (dp(isPortrait ? 28 : 8) + topBreath);
        int bottomPad = Math.max(safeInsetBottom, dp(isPortrait ? 40 : 14)) + dp(isPortrait ? 24 : 12);

        int bottomBaseH = dp(isPortrait ? 16 : 20);
        int bottomLeftPad = safeInsetLeft > 0 ? Math.max(safeInsetLeft + dp(4), bottomBaseH) : bottomBaseH;
        int bottomRightPad = safeInsetRight > 0 ? Math.max(safeInsetRight + dp(4), bottomBaseH) : bottomBaseH;

        int topBaseH = isAudioMode
            ? dp(isPortrait ? (screenWidthDp >= 400 ? 14 : 12) : 16)
            : bottomBaseH;
        int topLeftPad = safeInsetLeft > 0 ? Math.max(safeInsetLeft + dp(4), topBaseH) : topBaseH;
        int topRightPad = safeInsetRight > 0 ? Math.max(safeInsetRight + dp(4), topBaseH) : topBaseH;

        topEdgeGuardPx = Math.max(dp(32), topPad + dp(8));
        bottomEdgeGuardPx = bottomPad + dp(12);
        sideEdgeGuardPx = Math.max(dp(24), Math.max(Math.max(safeInsetLeft, safeInsetRight), gestureSideInset) + dp(8));

        if (topChromeBar != null) {
            topChromeBar.setPadding(topLeftPad, topPad, topRightPad, dp(10));
        }
        if (bottomChromeBar != null) {
            bottomChromeBar.setPadding(bottomLeftPad, dp(12), bottomRightPad, bottomPad);
        }
        if (topBadgesCol != null && topBadgesCol.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) topBadgesCol.getLayoutParams();
            lp.topMargin = topPad + dp(isAudioMode ? 52 : 98);
            topBadgesCol.setLayoutParams(lp);
        }
        if (koSubtitleView != null && koSubtitleView.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) koSubtitleView.getLayoutParams();
            lp.setMargins(bottomLeftPad + dp(12), 0, bottomRightPad + dp(12), dp(subtitleBottomMarginDp) + bottomPad + dp(isPortrait ? 64 : 40));
            koSubtitleView.setLayoutParams(lp);
        }
        if (lockUnlockFloatingBtn != null && lockUnlockFloatingBtn.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) lockUnlockFloatingBtn.getLayoutParams();
            lp.leftMargin = bottomLeftPad + dp(4);
            lockUnlockFloatingBtn.setLayoutParams(lp);
        }
    }

    private void buildCenterPlayOverlay() {
        centerPlayOverlay = new LinearLayout(this);
        centerPlayOverlay.setOrientation(LinearLayout.HORIZONTAL);
        centerPlayOverlay.setGravity(Gravity.CENTER);

        centerPrevBtn = makeCircleIconButton(R.drawable.ic_player_prev, "이전 트랙", 52, 26, false);
        centerPrevBtn.setVisibility(View.GONE);
        centerPrevBtn.setOnClickListener(v -> {
            KoraMediaPlaybackService.playPreviousOrRewind(this);
            scheduleAutoHideControls();
        });
        LinearLayout.LayoutParams prevLp = new LinearLayout.LayoutParams(dp(52), dp(52));
        prevLp.setMarginEnd(dp(22));
        centerPlayOverlay.addView(centerPrevBtn, prevLp);

        playPauseBtn = makeCircleIconButton(R.drawable.ic_player_pause, "재생 또는 일시정지", 64, 34, true);
        playPauseBtn.setOnClickListener(v -> {
            KoraMediaPlaybackService.togglePlayPause();
            syncPlayPauseButton();
            scheduleAutoHideControls();
        });
        centerPlayOverlay.addView(playPauseBtn, new LinearLayout.LayoutParams(dp(64), dp(64)));

        centerNextBtn = makeCircleIconButton(R.drawable.ic_player_next, "다음 트랙", 52, 26, false);
        centerNextBtn.setVisibility(View.GONE);
        centerNextBtn.setOnClickListener(v -> {
            KoraMediaPlaybackService.playNext(this);
            scheduleAutoHideControls();
        });
        LinearLayout.LayoutParams nextLp = new LinearLayout.LayoutParams(dp(52), dp(52));
        nextLp.setMarginStart(dp(22));
        centerPlayOverlay.addView(centerNextBtn, nextLp);

        rootContainer.addView(centerPlayOverlay, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ));
    }

    private void buildTopChromeBar() {
        topChromeBar = new LinearLayout(this);
        topChromeBar.setOrientation(LinearLayout.VERTICAL);
        topChromeBar.setPadding(dp(16), dp(12), dp(16), dp(10));
        topChromeBar.setBackground(new GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            new int[] { Color.parseColor("#E007090E"), Color.TRANSPARENT }
        ));

        // Row 1: Close icon button + (Audio: 3 distributed chips | Video: Track title) + External player icon button
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        backBtn = makeBarIconButton(R.drawable.ic_player_close, "닫기");
        backBtn.setOnClickListener(v -> exitPlayerCleanly());
        titleRow.addView(backBtn, new LinearLayout.LayoutParams(dp(42), dp(42)));

        titleText = new TextView(this);
        titleText.setTextColor(Color.WHITE);
        titleText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        titleText.setTypeface(Typeface.DEFAULT_BOLD);
        titleText.setSingleLine(true);
        titleText.setMaxLines(1);
        titleText.setEllipsize(TextUtils.TruncateAt.END);
        titleText.setPadding(dp(10), 0, dp(10), 0);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleRow.addView(titleText, titleLp);

        topAudioChipsSlot = new DistributedChipRow(this, true);
        topAudioChipsSlot.configure(
            dp(40),
            11.5f, dp(9), dp(4), dp(6),
            11.0f, dp(6), dp(3), dp(4),
            10.5f, dp(4), dp(3), dp(4)
        );
        topAudioChipsSlot.setVisibility(View.GONE);
        LinearLayout.LayoutParams audioSlotLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleRow.addView(topAudioChipsSlot, audioSlotLp);

        extPlayerBtn = makeBarIconButton(R.drawable.ic_player_external, "외부 재생");
        extPlayerBtn.setOnClickListener(v -> openCurrentInExternalPlayer());
        titleRow.addView(extPlayerBtn, new LinearLayout.LayoutParams(dp(42), dp(42)));

        topChromeBar.addView(titleRow, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        // Row 2 (Video mode): Queue, Background Play, Tracks distributed across full bar width
        topVideoActionsRow = new DistributedChipRow(this, false);
        topVideoActionsRow.configure(
            dp(42),
            12.0f, dp(12), dp(6), dp(10),
            11.5f, dp(8), dp(4), dp(6),
            10.5f, dp(5), dp(3), dp(4)
        );

        trackCountBadge = makeIconChipButton(R.drawable.ic_player_playlist, "목록 1/1", false);
        trackCountBadge.setOnClickListener(v -> showQueuePickerDialog());
        topVideoActionsRow.addView(trackCountBadge);

        bgToggleChip = makeIconChipButton(R.drawable.ic_player_headphones, "백그라운드", false);
        bgToggleChip.setOnClickListener(v -> toggleBackgroundPlay());
        topVideoActionsRow.addView(bgToggleChip);

        tracksBtn = makeIconChipButton(R.drawable.ic_player_tracks, "트랙", false);
        tracksBtn.setOnClickListener(v -> showAudioSpuTrackDialog());
        topVideoActionsRow.addView(tracksBtn);

        LinearLayout.LayoutParams actionsRowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        actionsRowLp.topMargin = dp(8);
        topChromeBar.addView(topVideoActionsRow, actionsRowLp);

        rootContainer.addView(topChromeBar, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        ));
        syncTopChromeLayout();
    }

    private void syncTopChromeLayout() {
        if (topAudioChipsSlot == null || topVideoActionsRow == null || titleText == null) return;
        boolean isPortrait = getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT;
        int screenWidthDp = getScreenWidthDp();
        int btnSizePx = dp((isAudioMode && isPortrait && screenWidthDp < 380) ? 40 : 42);
        updateSquareButtonSize(backBtn, btnSizePx);
        updateSquareButtonSize(extPlayerBtn, btnSizePx);

        DistributedChipRow targetRow = isAudioMode ? topAudioChipsSlot : topVideoActionsRow;
        reparentChipToRow(trackCountBadge, targetRow);
        reparentChipToRow(bgToggleChip, targetRow);
        reparentChipToRow(tracksBtn, targetRow);

        int topIconDp = isAudioMode ? 14 : 15;
        setTextViewStartIcon(trackCountBadge, R.drawable.ic_player_playlist, topIconDp, COLOR_ICON_DEFAULT);
        boolean bgOn = KoraMediaPlaybackService.isBackgroundPlayEnabled();
        setTextViewStartIcon(bgToggleChip, R.drawable.ic_player_headphones, topIconDp, bgOn ? COLOR_ICON_ACTIVE_GREEN : COLOR_ICON_DEFAULT);
        setTextViewStartIcon(tracksBtn, R.drawable.ic_player_tracks, topIconDp, COLOR_ICON_DEFAULT);

        titleText.setVisibility(isAudioMode ? View.GONE : View.VISIBLE);
        topAudioChipsSlot.setVisibility(isAudioMode ? View.VISIBLE : View.GONE);
        topVideoActionsRow.setVisibility(isAudioMode ? View.GONE : View.VISIBLE);
        targetRow.resetStyleCache();
    }

    private void updateSquareButtonSize(ImageButton btn, int sizePx) {
        if (btn == null) return;
        ViewGroup.LayoutParams lp = btn.getLayoutParams();
        if (lp != null && (lp.width != sizePx || lp.height != sizePx)) {
            lp.width = sizePx;
            lp.height = sizePx;
            btn.setLayoutParams(lp);
        }
    }

    private void buildBottomChromeBar() {
        bottomChromeBar = new LinearLayout(this);
        bottomChromeBar.setOrientation(LinearLayout.VERTICAL);
        bottomChromeBar.setPadding(dp(16), dp(14), dp(16), dp(36));
        bottomChromeBar.setBackground(new GradientDrawable(
            GradientDrawable.Orientation.BOTTOM_TOP,
            new int[] { Color.parseColor("#E607090E"), Color.TRANSPARENT }
        ));

        // Row 1: Timeline SeekBar
        LinearLayout seekRow = new LinearLayout(this);
        seekRow.setOrientation(LinearLayout.HORIZONTAL);
        seekRow.setGravity(Gravity.CENTER_VERTICAL);

        elapsedTimeText = new TextView(this);
        elapsedTimeText.setText("00:00");
        elapsedTimeText.setTextColor(Color.WHITE);
        elapsedTimeText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        elapsedTimeText.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        seekRow.addView(elapsedTimeText);

        timelineSeekBar = new SeekBar(this);
        timelineSeekBar.setMax(1000);
        timelineSeekBar.setMinimumHeight(dp(48));
        timelineSeekBar.setPadding(dp(12), dp(12), dp(12), dp(12));
        timelineSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) return;
                MediaPlayer mp = KoraMediaPlaybackService.getMediaPlayer();
                long dur = (mp != null && !mp.isReleased()) ? mp.getLength() : 0L;
                if (dur > 0L) {
                    long target = (dur * progress) / 1000L;
                    elapsedTimeText.setText(formatClock(target));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                userScrubbingSeekBar = true;
                uiHandler.removeCallbacks(hideControlsRunnable);
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                userScrubbingSeekBar = false;
                MediaPlayer mp = KoraMediaPlaybackService.getMediaPlayer();
                long dur = (mp != null && !mp.isReleased()) ? mp.getLength() : 0L;
                if (dur > 0L) {
                    long target = (dur * seekBar.getProgress()) / 1000L;
                    KoraMediaPlaybackService.seekTo(target, false);
                }
                scheduleAutoHideControls();
            }
        });
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        sbLp.setMargins(dp(8), 0, dp(8), 0);
        seekRow.addView(timelineSeekBar, sbLp);

        totalTimeText = new TextView(this);
        totalTimeText.setText("00:00");
        totalTimeText.setTextColor(Color.parseColor("#CBD5E1"));
        totalTimeText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        totalTimeText.setTypeface(Typeface.MONOSPACE);
        seekRow.addView(totalTimeText);

        bottomChromeBar.addView(seekRow);

        // Row 2+: Auxiliary Controls (Audio mode hides video-only Aspect/Rotate; portrait video splits cleanly into 2 rows)
        bottomControlsContainer = new LinearLayout(this);
        bottomControlsContainer.setOrientation(LinearLayout.VERTICAL);
        bottomControlsContainer.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams ctrlContainerLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        ctrlContainerLp.topMargin = dp(10);

        bottomPrimaryRow = new DistributedChipRow(this, false);
        bottomPrimaryRow.configure(
            dp(46),
            12.0f, dp(14), dp(6), dp(12),
            11.5f, dp(10), dp(5), dp(12),
            10.5f, dp(6), dp(4), dp(8)
        );

        TextView lockBtn = makeIconChipButton(R.drawable.ic_player_lock, "잠금", false);
        lockBtn.setOnClickListener(v -> {
            touchLocked = true;
            if (audioControlsRow != null) {
                audioControlsRow.setVisibility(View.INVISIBLE);
            }
            setControlsVisible(false);
            revealUnlockPillTemporarily();
        });
        bottomPrimaryRow.addView(lockBtn);

        subToggleChip = makeIconChipButton(R.drawable.ic_player_subtitles, "한글자막 OFF", false);
        subToggleChip.setOnClickListener(v -> toggleKoreanSubtitles());
        bottomPrimaryRow.addView(subToggleChip);

        srtTranslateChip = makeIconChipButton(R.drawable.ic_player_subtitles, "한국어 번역", false);
        srtTranslateChip.setVisibility(View.GONE);
        srtTranslateChip.setOnClickListener(v -> handleStaticSrtTranslateClick());
        bottomPrimaryRow.addView(srtTranslateChip);

        speedChip = makeIconChipButton(R.drawable.ic_player_speed, "1.0x", false);
        speedChip.setOnClickListener(v -> cyclePlaybackSpeed());
        bottomPrimaryRow.addView(speedChip);

        bottomControlsContainer.addView(bottomPrimaryRow, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        bottomVideoRow = new DistributedChipRow(this, false);
        bottomVideoRow.configure(
            dp(46),
            12.0f, dp(14), dp(6), dp(12),
            11.5f, dp(10), dp(5), dp(12),
            10.5f, dp(6), dp(4), dp(8)
        );

        aspectChip = makeIconChipButton(R.drawable.ic_player_aspect, SCALE_LABELS[0], false);
        aspectChip.setOnClickListener(v -> cycleAspectRatioMode());
        bottomVideoRow.addView(aspectChip);

        rotateChip = makeIconChipButton(R.drawable.ic_player_rotate, "자동회전", false);
        rotateChip.setOnClickListener(v -> cycleOrientationMode());
        bottomVideoRow.addView(rotateChip);

        LinearLayout.LayoutParams videoRowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        videoRowLp.topMargin = dp(8);
        bottomControlsContainer.addView(bottomVideoRow, videoRowLp);

        bottomChromeBar.addView(bottomControlsContainer, ctrlContainerLp);

        rootContainer.addView(bottomChromeBar, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ));
    }

    private void syncBottomControlsLayout() {
        if (bottomPrimaryRow == null || bottomVideoRow == null || aspectChip == null || rotateChip == null) return;
        if (isAudioMode) {
            aspectChip.setVisibility(View.GONE);
            rotateChip.setVisibility(View.GONE);
            bottomVideoRow.setVisibility(View.GONE);
            bottomPrimaryRow.resetStyleCache();
            return;
        }
        aspectChip.setVisibility(View.VISIBLE);
        rotateChip.setVisibility(View.VISIBLE);

        boolean isLandscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        boolean singleRowVideo = isLandscape && getScreenWidthDp() >= 540;
        DistributedChipRow targetRow = singleRowVideo ? bottomPrimaryRow : bottomVideoRow;
        reparentChipToRow(aspectChip, targetRow);
        reparentChipToRow(rotateChip, targetRow);
        bottomVideoRow.setVisibility(singleRowVideo ? View.GONE : View.VISIBLE);
        bottomPrimaryRow.resetStyleCache();
        bottomVideoRow.resetStyleCache();
    }

    private void reparentChipToRow(View chip, DistributedChipRow targetRow) {
        if (chip == null || targetRow == null) return;
        if (chip.getParent() == targetRow) return;
        if (chip.getParent() instanceof ViewGroup) {
            ((ViewGroup) chip.getParent()).removeView(chip);
        }
        targetRow.addView(chip);
    }

    private ImageButton makeBarIconButton(int iconRes, String contentDesc) {
        ImageButton btn = new ImageButton(this);
        btn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        btn.setContentDescription(contentDesc);
        btn.setMinimumWidth(dp(40));
        btn.setMinimumHeight(dp(40));
        btn.setPadding(dp(10), dp(10), dp(10), dp(10));
        setSizedImageButtonVector(btn, iconRes, 20, COLOR_ICON_DEFAULT);
        btn.setBackground(makeRoundedBg(Color.parseColor("#991E293B"), dp(999), Color.parseColor("#33FFFFFF"), dp(1)));
        applyBorderlessRippleForeground(btn);
        return btn;
    }

    private ImageButton makeCircleIconButton(int iconRes, String contentDesc, int sizeDp, int iconSizeDp, boolean primary) {
        ImageButton btn = new ImageButton(this);
        btn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        btn.setContentDescription(contentDesc);
        btn.setMinimumWidth(dp(sizeDp));
        btn.setMinimumHeight(dp(sizeDp));
        int padDp = Math.max(8, (sizeDp - iconSizeDp) / 2);
        btn.setPadding(dp(padDp), dp(padDp), dp(padDp), dp(padDp));
        setSizedImageButtonVector(btn, iconRes, iconSizeDp, COLOR_ICON_DEFAULT);
        btn.setBackground(makeRoundedBg(
            primary ? Color.parseColor("#CC0F172A") : Color.parseColor("#A60F172A"),
            dp(999),
            primary ? Color.parseColor("#66FFFFFF") : Color.parseColor("#4DFFFFFF"),
            dp(primary ? 2 : 1)
        ));
        applyBorderlessRippleForeground(btn);
        return btn;
    }

    private void setSizedImageButtonVector(ImageButton btn, int iconRes, int iconSizeDp, int tintColor) {
        Drawable raw = ContextCompat.getDrawable(this, iconRes);
        if (raw == null) return;
        Drawable wrapped = DrawableCompat.wrap(raw.mutate());
        DrawableCompat.setTint(wrapped, tintColor);
        int sz = dp(iconSizeDp);
        LayerDrawable sized = new LayerDrawable(new Drawable[] { wrapped });
        sized.setLayerSize(0, sz, sz);
        btn.setImageDrawable(sized);
    }

    private void applyBorderlessRippleForeground(View v) {
        TypedValue outValue = new TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outValue, true)) {
            Drawable ripple = ContextCompat.getDrawable(this, outValue.resourceId);
            if (ripple != null) {
                v.setForeground(ripple);
            }
        }
    }

    private TextView makeIconChipButton(int iconRes, String label, boolean accent) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setSingleLine(true);
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setGravity(Gravity.CENTER_VERTICAL | Gravity.CENTER_HORIZONTAL);
        tv.setCompoundDrawablePadding(dp(6));
        setTextViewStartIcon(tv, iconRes, 16, accent ? COLOR_ICON_ACTIVE_BLUE : COLOR_ICON_DEFAULT);
        tv.setMinWidth(dp(40));
        tv.setMinHeight(dp(40));
        tv.setPadding(dp(11), dp(6), dp(11), dp(6));
        tv.setBackground(makeRoundedBg(
            accent ? Color.parseColor("#E60284C7") : Color.parseColor("#B31E293B"),
            dp(999),
            accent ? Color.parseColor("#667DD3FC") : Color.parseColor("#3DFFFFFF"),
            dp(1)
        ));
        applyBorderlessRippleForeground(tv);
        return tv;
    }

    private void setTextViewStartIcon(TextView tv, int iconRes, int sizeDp, int tintColor) {
        Drawable d = loadTintedVector(iconRes, sizeDp, tintColor);
        tv.setCompoundDrawablesRelative(d, null, null, null);
    }

    private void setTextViewEndIcon(TextView tv, int iconRes, int sizeDp, int tintColor) {
        Drawable d = loadTintedVector(iconRes, sizeDp, tintColor);
        tv.setCompoundDrawablesRelative(null, null, d, null);
    }

    private Drawable loadTintedVector(int iconRes, int sizeDp, int tintColor) {
        Drawable raw = ContextCompat.getDrawable(this, iconRes);
        if (raw == null) return null;
        Drawable wrapped = DrawableCompat.wrap(raw.mutate());
        DrawableCompat.setTint(wrapped, tintColor);
        int sz = dp(sizeDp);
        wrapped.setBounds(0, 0, sz, sz);
        return wrapped;
    }

    private TextView makeDoubleTapPill(int iconRes, boolean iconAtStart) {
        TextView tv = new TextView(this);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER_VERTICAL | Gravity.CENTER_HORIZONTAL);
        tv.setCompoundDrawablePadding(dp(6));
        if (iconAtStart) {
            setTextViewStartIcon(tv, iconRes, 18, COLOR_ICON_DEFAULT);
        } else {
            setTextViewEndIcon(tv, iconRes, 18, COLOR_ICON_DEFAULT);
        }
        tv.setPadding(dp(18), dp(12), dp(18), dp(12));
        tv.setBackground(makeRoundedBg(Color.parseColor("#CC0F172A"), dp(999), Color.parseColor("#5538BDF8"), dp(1)));
        tv.setVisibility(View.GONE);
        return tv;
    }

    /**
     * Horizontal chip row that evenly distributes children across its full measured width.
     * Supports edge-flush spacing (outerSpacers=false) and balanced inner spacing between side
     * icon buttons (outerSpacers=true), with 3-tier adaptive padding/text sizing so narrow portrait
     * screens never overlap or clip trailing controls.
     */
    private static final class DistributedChipRow extends ViewGroup {
        private final boolean outerSpacers;
        private int chipHeightPx;
        private float normalTextSp;
        private int normalPadHPx;
        private int normalDrawablePadPx;
        private int normalMinGapPx;
        private float compactTextSp;
        private int compactPadHPx;
        private int compactDrawablePadPx;
        private int compactMinGapPx;
        private float tightTextSp;
        private int tightPadHPx;
        private int tightDrawablePadPx;
        private int tightMinGapPx;

        private final TextPaint measurePaint = new TextPaint();
        private final List<View> visibleChildren = new ArrayList<>(6);
        private int appliedTier = -1;

        DistributedChipRow(Context context, boolean outerSpacers) {
            super(context);
            this.outerSpacers = outerSpacers;
        }

        void configure(
            int chipHeightPx,
            float normalTextSp, int normalPadHPx, int normalDrawablePadPx, int normalMinGapPx,
            float compactTextSp, int compactPadHPx, int compactDrawablePadPx, int compactMinGapPx,
            float tightTextSp, int tightPadHPx, int tightDrawablePadPx, int tightMinGapPx
        ) {
            this.chipHeightPx = chipHeightPx;
            this.normalTextSp = normalTextSp;
            this.normalPadHPx = normalPadHPx;
            this.normalDrawablePadPx = normalDrawablePadPx;
            this.normalMinGapPx = normalMinGapPx;
            this.compactTextSp = compactTextSp;
            this.compactPadHPx = compactPadHPx;
            this.compactDrawablePadPx = compactDrawablePadPx;
            this.compactMinGapPx = compactMinGapPx;
            this.tightTextSp = tightTextSp;
            this.tightPadHPx = tightPadHPx;
            this.tightDrawablePadPx = tightDrawablePadPx;
            this.tightMinGapPx = tightMinGapPx;
            this.appliedTier = -1;
            requestLayout();
        }

        void resetStyleCache() {
            this.appliedTier = -1;
            requestLayout();
        }

        private int estimateNaturalWidth(View child, float textSp, int padHPx, int drawablePadPx) {
            if (child instanceof TextView) {
                TextView tv = (TextView) child;
                measurePaint.set(tv.getPaint());
                measurePaint.setTextSize(TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP,
                    textSp,
                    getResources().getDisplayMetrics()
                ));
                CharSequence text = tv.getText();
                int textW = text != null ? (int) Math.ceil(measurePaint.measureText(text, 0, text.length())) : 0;
                Drawable[] drawables = tv.getCompoundDrawablesRelative();
                int iconW = 0;
                if (drawables[0] != null) iconW += drawables[0].getBounds().width() + drawablePadPx;
                if (drawables[2] != null) iconW += drawables[2].getBounds().width() + drawablePadPx;
                return Math.max(chipHeightPx, textW + iconW + padHPx * 2 + 2);
            }
            return chipHeightPx;
        }

        private void applyTierToChildren(int tier, float textSp, int padHPx, int drawablePadPx) {
            float targetTextPx = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                textSp,
                getResources().getDisplayMetrics()
            );
            for (int i = 0; i < visibleChildren.size(); i++) {
                View child = visibleChildren.get(i);
                if (child instanceof TextView) {
                    TextView tv = (TextView) child;
                    if (Math.abs(tv.getTextSize() - targetTextPx) > 0.5f) {
                        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp);
                    }
                    if (tv.getPaddingLeft() != padHPx || tv.getPaddingRight() != padHPx || tv.getPaddingTop() != 0 || tv.getPaddingBottom() != 0) {
                        tv.setPadding(padHPx, 0, padHPx, 0);
                    }
                    if (tv.getCompoundDrawablePadding() != drawablePadPx) {
                        tv.setCompoundDrawablePadding(drawablePadPx);
                    }
                    if (tv.getMinHeight() != chipHeightPx) {
                        tv.setMinHeight(chipHeightPx);
                        tv.setMinimumHeight(chipHeightPx);
                    }
                }
            }
            appliedTier = tier;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            visibleChildren.clear();
            int totalChildCount = getChildCount();
            for (int i = 0; i < totalChildCount; i++) {
                View child = getChildAt(i);
                if (child.getVisibility() != GONE) {
                    visibleChildren.add(child);
                }
            }

            int widthSize = MeasureSpec.getSize(widthMeasureSpec);
            if (visibleChildren.isEmpty()) {
                setMeasuredDimension(widthSize, 0);
                return;
            }

            int availW = Math.max(0, widthSize - getPaddingLeft() - getPaddingRight());
            int count = visibleChildren.size();
            int gapSlots = outerSpacers ? (count + 1) : Math.max(0, count - 1);

            int sumNormal = 0;
            for (int i = 0; i < count; i++) {
                sumNormal += estimateNaturalWidth(visibleChildren.get(i), normalTextSp, normalPadHPx, normalDrawablePadPx);
            }

            int tier;
            float textSp;
            int padHPx;
            int drawablePadPx;
            int minGapPx;
            if (availW <= 0 || sumNormal + gapSlots * normalMinGapPx <= availW) {
                tier = 0;
                textSp = normalTextSp;
                padHPx = normalPadHPx;
                drawablePadPx = normalDrawablePadPx;
                minGapPx = normalMinGapPx;
            } else {
                int sumCompact = 0;
                for (int i = 0; i < count; i++) {
                    sumCompact += estimateNaturalWidth(visibleChildren.get(i), compactTextSp, compactPadHPx, compactDrawablePadPx);
                }
                if (sumCompact + gapSlots * compactMinGapPx <= availW) {
                    tier = 1;
                    textSp = compactTextSp;
                    padHPx = compactPadHPx;
                    drawablePadPx = compactDrawablePadPx;
                    minGapPx = compactMinGapPx;
                } else {
                    tier = 2;
                    textSp = tightTextSp;
                    padHPx = tightPadHPx;
                    drawablePadPx = tightDrawablePadPx;
                    minGapPx = tightMinGapPx;
                }
            }

            applyTierToChildren(tier, textSp, padHPx, drawablePadPx);

            int heightSpec = MeasureSpec.makeMeasureSpec(chipHeightPx, MeasureSpec.EXACTLY);
            int widthAtMostSpec = availW > 0
                ? MeasureSpec.makeMeasureSpec(availW, MeasureSpec.AT_MOST)
                : MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
            int totalMeasuredW = 0;
            for (int i = 0; i < count; i++) {
                View child = visibleChildren.get(i);
                child.measure(widthAtMostSpec, heightSpec);
                totalMeasuredW += child.getMeasuredWidth();
            }

            int maxAllowedW = availW - gapSlots * minGapPx;
            if (availW > 0 && totalMeasuredW > maxAllowedW && totalMeasuredW > 0) {
                int budgetW = Math.max(count, maxAllowedW);
                float scale = (float) budgetW / (float) totalMeasuredW;
                int remainingBudget = budgetW;
                for (int i = 0; i < count; i++) {
                    View child = visibleChildren.get(i);
                    int targetW = (i == count - 1)
                        ? Math.max(1, remainingBudget)
                        : Math.max(1, Math.round(child.getMeasuredWidth() * scale));
                    remainingBudget -= targetW;
                    child.measure(MeasureSpec.makeMeasureSpec(targetW, MeasureSpec.EXACTLY), heightSpec);
                }
            }

            setMeasuredDimension(widthSize, chipHeightPx + getPaddingTop() + getPaddingBottom());
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            visibleChildren.clear();
            int totalChildCount = getChildCount();
            for (int i = 0; i < totalChildCount; i++) {
                View child = getChildAt(i);
                if (child.getVisibility() != GONE) {
                    visibleChildren.add(child);
                }
            }
            int count = visibleChildren.size();
            if (count == 0) return;

            int padL = getPaddingLeft();
            int padT = getPaddingTop();
            int availW = Math.max(0, (r - l) - padL - getPaddingRight());
            int totalW = 0;
            for (int i = 0; i < count; i++) {
                totalW += visibleChildren.get(i).getMeasuredWidth();
            }

            if (count == 1) {
                View c = visibleChildren.get(0);
                int cx = padL + Math.max(0, (availW - c.getMeasuredWidth()) / 2);
                c.layout(cx, padT, cx + c.getMeasuredWidth(), padT + c.getMeasuredHeight());
                return;
            }

            if (outerSpacers) {
                float gap = Math.max(0f, (availW - totalW) / (float) (count + 1));
                float curX = padL + gap;
                for (int i = 0; i < count; i++) {
                    View c = visibleChildren.get(i);
                    int cx = Math.round(curX);
                    int cw = c.getMeasuredWidth();
                    c.layout(cx, padT, cx + cw, padT + c.getMeasuredHeight());
                    curX += cw + gap;
                }
            } else {
                float gap = Math.max(0f, (availW - totalW) / (float) (count - 1));
                float curX = padL;
                for (int i = 0; i < count; i++) {
                    View c = visibleChildren.get(i);
                    int cw = c.getMeasuredWidth();
                    int cx = (i == count - 1) ? (padL + availW - cw) : Math.round(curX);
                    c.layout(cx, padT, cx + cw, padT + c.getMeasuredHeight());
                    curX += cw + gap;
                }
            }
        }
    }

    private static GradientDrawable makeRoundedBg(int fillColor, int radiusPx, int strokeColor, int strokePx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        gd.setCornerRadius(radiusPx);
        if (strokePx > 0) {
            gd.setStroke(strokePx, strokeColor);
        }
        return gd;
    }

    // ==================== 60fps Gesture Handling ====================

    private void setupGestureDetectors() {
        scaleDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScaleBegin(ScaleGestureDetector detector) {
                if (touchLocked) return false;
                isPinching = true;
                gestureMode = GESTURE_NONE;
                stopLongPressSpeedIfActive();
                return true;
            }

            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                if (touchLocked) return false;
                currentPinchZoom = Math.max(0.75f, Math.min(3.0f, currentPinchZoom * detector.getScaleFactor()));
                videoZoomContainer.setScaleX(currentPinchZoom);
                videoZoomContainer.setScaleY(currentPinchZoom);
                showCenterHud(
                    "핀치 화면 확대",
                    String.format(Locale.US, "%.2fx", currentPinchZoom),
                    (int) (((currentPinchZoom - 0.75f) / 2.25f) * 1000f),
                    true
                );
                return true;
            }

            @Override
            public void onScaleEnd(ScaleGestureDetector detector) {
                uiHandler.postDelayed(hideCenterHudRunnable, 650L);
            }
        });

        gestureDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                if (touchLocked) {
                    revealUnlockPillTemporarily();
                    return true;
                }
                setControlsVisible(!controlsVisible);
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                if (touchLocked) return true;
                int w = Math.max(1, rootContainer.getWidth());
                float x = e.getX();
                if (x < w * 0.38f) {
                    handleCumulativeDoubleTap(true);
                } else if (x > w * 0.62f) {
                    handleCumulativeDoubleTap(false);
                } else {
                    KoraMediaPlaybackService.togglePlayPause();
                    syncPlayPauseButton();
                    boolean playingNow = isCurrentlyPlaying();
                    showCenterHud(
                        playingNow ? R.drawable.ic_player_play : R.drawable.ic_player_pause,
                        "재생 제어",
                        playingNow ? "재생" : "일시정지",
                        0,
                        false
                    );
                    uiHandler.postDelayed(hideCenterHudRunnable, 650L);
                }
                return true;
            }

            @Override
            public void onLongPress(MotionEvent e) {
                if (touchLocked || isPinching || gestureMode != GESTURE_NONE) return;
                MediaPlayer mp = KoraMediaPlaybackService.getMediaPlayer();
                if (mp == null || mp.isReleased() || !mp.isPlaying()) return;
                isLongPressSpeedActive = true;
                mp.setRate(longPressSpeed);
                speedHoldBadge.setText(String.format(Locale.US, "%.1fx 배속 재생 중", longPressSpeed));
                speedHoldBadge.setVisibility(View.VISIBLE);
            }
        });
    }

    private boolean handleStageTouch(View v, MotionEvent event) {
        if (touchLocked) {
            gestureDetector.onTouchEvent(event);
            return true;
        }

        scaleDetector.onTouchEvent(event);
        if (event.getPointerCount() > 1) {
            isPinching = true;
        }
        gestureDetector.onTouchEvent(event);

        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                isPinching = false;
                gestureMode = GESTURE_NONE;
                touchDownX = event.getX();
                touchDownY = event.getY();
                MediaPlayer mp = KoraMediaPlaybackService.getMediaPlayer();
                seekDragStartPosMs = (mp != null && !mp.isReleased()) ? Math.max(0L, mp.getTime()) : 0L;
                seekDragTargetPosMs = seekDragStartPosMs;
                dragStartBrightness = resolveCurrentBrightness();
                dragStartVolumeFraction = resolveCurrentVolumeFraction();
                break;
            }

            case MotionEvent.ACTION_MOVE: {
                if (isPinching || isLongPressSpeedActive || event.getPointerCount() > 1) {
                    break;
                }
                int w = Math.max(1, rootContainer.getWidth());
                int h = Math.max(1, rootContainer.getHeight());
                // Ignore drags originating inside system bar / cutout / gesture handle guard bands
                if (touchDownY < topEdgeGuardPx
                    || touchDownY > h - bottomEdgeGuardPx
                    || touchDownX < sideEdgeGuardPx
                    || touchDownX > w - sideEdgeGuardPx) {
                    break;
                }

                float dx = event.getX() - touchDownX;
                float dy = event.getY() - touchDownY;

                if (gestureMode == GESTURE_NONE) {
                    if (Math.abs(dx) > touchSlopPx && Math.abs(dx) > Math.abs(dy) * 1.25f) {
                        gestureMode = GESTURE_SEEK;
                        uiHandler.removeCallbacks(hideCenterHudRunnable);
                    } else if (Math.abs(dy) > touchSlopPx && Math.abs(dy) > Math.abs(dx) * 1.25f) {
                        gestureMode = (touchDownX < w * 0.5f) ? GESTURE_BRIGHTNESS : GESTURE_VOLUME;
                        uiHandler.removeCallbacks(hideCenterHudRunnable);
                    }
                }

                if (gestureMode == GESTURE_SEEK) {
                    MediaPlayer mp = KoraMediaPlaybackService.getMediaPlayer();
                    long dur = (mp != null && !mp.isReleased()) ? mp.getLength() : 0L;
                    if (dur > 0L) {
                        long fullSweepMs = (long) (Math.min(180_000L, Math.max(45_000L, dur / 4L)) * seekSensitivity);
                        long deltaMs = (long) ((dx / (float) w) * fullSweepMs);
                        seekDragTargetPosMs = Math.max(0L, Math.min(dur, seekDragStartPosMs + deltaMs));
                        long effectiveDelta = seekDragTargetPosMs - seekDragStartPosMs;

                        String targetStr = formatClock(seekDragTargetPosMs);
                        String deltaStr = (effectiveDelta >= 0 ? "+" : "-") + formatClock(Math.abs(effectiveDelta));
                        int progressPermille = (int) ((seekDragTargetPosMs * 1000L) / dur);
                        showCenterHud("정밀 탐색", targetStr + " (" + deltaStr + ")", progressPermille, true);

                        long now = System.currentTimeMillis();
                        if (now - lastFastScrubDispatchAt >= 90L) {
                            lastFastScrubDispatchAt = now;
                            KoraMediaPlaybackService.seekTo(seekDragTargetPosMs, true);
                        }
                    }
                } else if (gestureMode == GESTURE_BRIGHTNESS) {
                    float normDelta = (-dy / (h * 0.68f)) * verticalSensitivity;
                    activeBrightness = Math.max(0.01f, Math.min(1.0f, dragStartBrightness + normDelta));
                    WindowManager.LayoutParams lp = getWindow().getAttributes();
                    lp.screenBrightness = activeBrightness;
                    getWindow().setAttributes(lp);

                    int pct = Math.round(activeBrightness * 100f);
                    showCenterHud(R.drawable.ic_player_brightness, "화면 밝기", pct + "%", Math.round(activeBrightness * 1000f), true);
                } else if (gestureMode == GESTURE_VOLUME) {
                    float normDelta = (-dy / (h * 0.68f)) * verticalSensitivity;
                    float targetFrac = Math.max(0.0f, Math.min(1.0f, dragStartVolumeFraction + normDelta));
                    if (audioManager != null) {
                        int maxVol = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                        int targetVol = Math.round(targetFrac * maxVol);
                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0);
                    }
                    int pct = Math.round(targetFrac * 100f);
                    showCenterHud(
                        pct == 0 ? R.drawable.ic_player_volume_off : R.drawable.ic_player_volume,
                        pct == 0 ? "음소거" : "미디어 음량",
                        pct + "%",
                        Math.round(targetFrac * 1000f),
                        true
                    );
                }
                break;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                stopLongPressSpeedIfActive();
                if (gestureMode == GESTURE_SEEK) {
                    KoraMediaPlaybackService.seekTo(seekDragTargetPosMs, false);
                    syncProgressAndSubtitles();
                }
                if (gestureMode != GESTURE_NONE || isPinching) {
                    uiHandler.removeCallbacks(hideCenterHudRunnable);
                    uiHandler.postDelayed(hideCenterHudRunnable, 650L);
                }
                gestureMode = GESTURE_NONE;
                isPinching = false;
                break;
            }
            default:
                break;
        }
        return true;
    }

    private void handleCumulativeDoubleTap(boolean backward) {
        long now = System.currentTimeMillis();
        if (backward) {
            if (now - lastLeftTapAt <= DOUBLE_TAP_ACCUM_WINDOW_MS) {
                cumulativeLeftTapSec += doubleTapSeekSec;
            } else {
                cumulativeLeftTapSec = doubleTapSeekSec;
            }
            lastLeftTapAt = now;
            KoraMediaPlaybackService.seekDelta(-doubleTapSeekSec * 1000L);
            leftRippleBadge.setText("-" + cumulativeLeftTapSec + "초");
            leftRippleBadge.setVisibility(View.VISIBLE);
            uiHandler.removeCallbacks(hideLeftRippleRunnable);
            uiHandler.postDelayed(hideLeftRippleRunnable, DOUBLE_TAP_ACCUM_WINDOW_MS);
        } else {
            if (now - lastRightTapAt <= DOUBLE_TAP_ACCUM_WINDOW_MS) {
                cumulativeRightTapSec += doubleTapSeekSec;
            } else {
                cumulativeRightTapSec = doubleTapSeekSec;
            }
            lastRightTapAt = now;
            KoraMediaPlaybackService.seekDelta(doubleTapSeekSec * 1000L);
            rightRippleBadge.setText("+" + cumulativeRightTapSec + "초");
            rightRippleBadge.setVisibility(View.VISIBLE);
            uiHandler.removeCallbacks(hideRightRippleRunnable);
            uiHandler.postDelayed(hideRightRippleRunnable, DOUBLE_TAP_ACCUM_WINDOW_MS);
        }
        syncProgressAndSubtitles();
    }

    private void stopLongPressSpeedIfActive() {
        if (!isLongPressSpeedActive) return;
        isLongPressSpeedActive = false;
        speedHoldBadge.setVisibility(View.GONE);
        MediaPlayer mp = KoraMediaPlaybackService.getMediaPlayer();
        if (mp != null && !mp.isReleased()) {
            mp.setRate(KoraMediaPlaybackService.getUserPlaybackRate());
        }
    }

    private float resolveCurrentBrightness() {
        if (activeBrightness >= 0.01f && activeBrightness <= 1.0f) {
            return activeBrightness;
        }
        float winVal = getWindow().getAttributes().screenBrightness;
        if (winVal >= 0.01f && winVal <= 1.0f) {
            return winVal;
        }
        try {
            int sys = Settings.System.getInt(getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, 128);
            return Math.max(0.05f, Math.min(1.0f, sys / 255.0f));
        } catch (Throwable ignored) {
            return 0.5f;
        }
    }

    private float resolveCurrentVolumeFraction() {
        if (audioManager == null) return 0.5f;
        int max = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
        return Math.max(0f, Math.min(1f, (float) cur / (float) max));
    }

    private void showCenterHud(String title, String value, int progressPermille, boolean showBar) {
        showCenterHud(0, title, value, progressPermille, showBar);
    }

    private void showCenterHud(int iconRes, String title, String value, int progressPermille, boolean showBar) {
        if (centerHudIcon != null) {
            if (iconRes != 0) {
                centerHudIcon.setImageResource(iconRes);
                centerHudIcon.setImageTintList(ColorStateList.valueOf(COLOR_ICON_ACCENT));
                centerHudIcon.setVisibility(View.VISIBLE);
            } else {
                centerHudIcon.setVisibility(View.GONE);
            }
        }
        centerHudTitle.setText(title);
        centerHudValue.setText(value);
        centerHudBar.setVisibility(showBar ? View.VISIBLE : View.GONE);
        if (showBar) {
            centerHudBar.setProgress(Math.max(0, Math.min(1000, progressPermille)));
        }
        if (centerPlayOverlay != null) {
            centerPlayOverlay.setVisibility(View.GONE);
        }
        if (isAudioMode && audioStageCard != null) {
            audioStageCard.setAlpha(0.20f);
        }
        centerHudCard.setVisibility(View.VISIBLE);
    }

    // ==================== Controls & Dialogs ====================

    private void setControlsVisible(boolean visible) {
        controlsVisible = visible;
        topChromeBar.setVisibility(visible ? View.VISIBLE : View.GONE);
        bottomChromeBar.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (centerPlayOverlay != null) {
            boolean showCenter = !isAudioMode && visible && !touchLocked && (centerHudCard == null || centerHudCard.getVisibility() != View.VISIBLE);
            centerPlayOverlay.setVisibility(showCenter ? View.VISIBLE : View.GONE);
        }
        if (audioControlsRow != null && isAudioMode) {
            audioControlsRow.setVisibility(touchLocked ? View.INVISIBLE : View.VISIBLE);
        }
        if (visible) {
            scheduleAutoHideControls();
        } else {
            uiHandler.removeCallbacks(hideControlsRunnable);
            applyImmersiveFullscreen();
        }
    }

    private void scheduleAutoHideControls() {
        uiHandler.removeCallbacks(hideControlsRunnable);
        uiHandler.postDelayed(hideControlsRunnable, AUTO_HIDE_CONTROLS_MS);
    }

    private void revealUnlockPillTemporarily() {
        lockUnlockFloatingBtn.setVisibility(View.VISIBLE);
        uiHandler.removeCallbacks(hideUnlockPillRunnable);
        uiHandler.postDelayed(hideUnlockPillRunnable, 2500L);
    }

    private void toggleKoreanSubtitles() {
        boolean hasStaticSrt = KoraMediaPlaybackService.hasActiveStaticSrt();
        boolean next = KoraMediaPlaybackService.toggleSubtitles();
        if (!hasStaticSrt) {
            try {
                KoraMediaVaultManager.saveSettingsPatch(this, new JSONObject().put("koSubtitleEnabled", next));
            } catch (Exception ignored) {}
        }
        if (!next) {
            koSubtitleView.setVisibility(View.GONE);
        } else {
            syncProgressAndSubtitles();
        }
        syncControlChips();
        scheduleAutoHideControls();
    }

    private void handleStaticSrtTranslateClick() {
        if (KoraMediaPlaybackService.isStaticSrtTranslating()) {
            KoraMediaPlaybackService.cancelStaticSrtTranslation();
        } else {
            KoraMediaPlaybackService.startStaticSrtKoreanTranslation(this);
        }
        syncControlChips();
        scheduleAutoHideControls();
    }

    private void toggleBackgroundPlay() {
        boolean next = !KoraMediaPlaybackService.isBackgroundPlayEnabled();
        KoraMediaPlaybackService.setBackgroundPlayEnabled(this, next);
        syncControlChips();
        Toast.makeText(
            this,
            next ? "백그라운드 재생 활성화 (상단 알림 컨트롤 표시)" : "백그라운드 재생 해제",
            Toast.LENGTH_SHORT
        ).show();
        scheduleAutoHideControls();
    }

    private void cycleAspectRatioMode() {
        currentScaleModeIdx = (currentScaleModeIdx + 1) % SCALE_MODES.length;
        currentPinchZoom = 1.0f;
        videoZoomContainer.setScaleX(1.0f);
        videoZoomContainer.setScaleY(1.0f);
        MediaPlayer mp = KoraMediaPlaybackService.getMediaPlayer();
        if (mp != null && !mp.isReleased()) {
            mp.setVideoScale(SCALE_MODES[currentScaleModeIdx]);
        }
        aspectChip.setText(SCALE_LABELS[currentScaleModeIdx]);
        showCenterHud(R.drawable.ic_player_aspect, "화면 비율", SCALE_LABELS[currentScaleModeIdx], 0, false);
        uiHandler.removeCallbacks(hideCenterHudRunnable);
        uiHandler.postDelayed(hideCenterHudRunnable, 700L);
        scheduleAutoHideControls();
    }

    private void cyclePlaybackSpeed() {
        float cur = KoraMediaPlaybackService.getUserPlaybackRate();
        int nextIdx = 0;
        for (int i = 0; i < SPEED_PRESETS.length; i++) {
            if (Math.abs(SPEED_PRESETS[i] - cur) < 0.05f) {
                nextIdx = (i + 1) % SPEED_PRESETS.length;
                break;
            }
        }
        float next = SPEED_PRESETS[nextIdx];
        KoraMediaPlaybackService.setUserPlaybackRate(next);
        speedChip.setText(formatSpeedLabel(next));
        showCenterHud(R.drawable.ic_player_speed, "재생 배속", formatSpeedLabel(next), 0, false);
        uiHandler.removeCallbacks(hideCenterHudRunnable);
        uiHandler.postDelayed(hideCenterHudRunnable, 700L);
        scheduleAutoHideControls();
    }

    private void showQueuePickerDialog() {
        List<KoraMediaPlaybackService.QueueTrack> q = KoraMediaPlaybackService.getQueueSnapshot();
        if (q.size() <= 1) {
            Toast.makeText(this, "현재 재생 대기열에 1개의 트랙이 있습니다.", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] labels = new String[q.size()];
        for (int i = 0; i < q.size(); i++) {
            KoraMediaPlaybackService.QueueTrack t = q.get(i);
            labels[i] = (i + 1) + ". " + t.title + (t.isAudio ? " [오디오]" : "");
        }
        new AlertDialog.Builder(this)
            .setTitle("재생 트랙 선택 (" + q.size() + "개)")
            .setSingleChoiceItems(labels, KoraMediaPlaybackService.getCurrentIndex(), (dialog, which) -> {
                dialog.dismiss();
                KoraMediaPlaybackService.playTrackAtIndex(this, which, -1L);
            })
            .setNegativeButton("닫기", null)
            .show();
    }

    private void showAudioSpuTrackDialog() {
        MediaPlayer mp = KoraMediaPlaybackService.getMediaPlayer();
        if (mp == null || mp.isReleased()) return;
        MediaPlayer.TrackDescription[] audioTracks = mp.getAudioTracks();
        MediaPlayer.TrackDescription[] spuTracks = mp.getSpuTracks();

        List<String> items = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();

        if (audioTracks != null) {
            int curAud = mp.getAudioTrack();
            for (MediaPlayer.TrackDescription td : audioTracks) {
                final int trackId = td.id;
                String label = "[음성] " + td.name + (trackId == curAud ? " (현재)" : "");
                items.add(label);
                actions.add(() -> mp.setAudioTrack(trackId));
            }
        }
        if (spuTracks != null) {
            int curSpu = mp.getSpuTrack();
            for (MediaPlayer.TrackDescription td : spuTracks) {
                final int trackId = td.id;
                String label = "[내장자막] " + td.name + (trackId == curSpu ? " (현재)" : "");
                items.add(label);
                actions.add(() -> mp.setSpuTrack(trackId));
            }
        }

        if (items.isEmpty()) {
            Toast.makeText(this, "선택 가능한 다중 오디오/내장 자막 트랙이 없습니다.", Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(this)
            .setTitle("음성 및 내장 자막 트랙")
            .setItems(items.toArray(new String[0]), (d, which) -> {
                if (which >= 0 && which < actions.size()) {
                    actions.get(which).run();
                }
            })
            .setNegativeButton("닫기", null)
            .show();
    }

    private void openCurrentInExternalPlayer() {
        KoraMediaPlaybackService.QueueTrack cur = KoraMediaPlaybackService.getCurrentTrack();
        if (cur == null || cur.file == null) return;
        try {
            MediaPlayer mp = KoraMediaPlaybackService.getMediaPlayer();
            if (mp != null && !mp.isReleased() && mp.isPlaying()) {
                mp.pause();
            }
            KoraMediaVaultManager.launchExternalPlayer(this, cur.file);
        } catch (Exception e) {
            Toast.makeText(this, "외부 플레이어 실행 실패: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void syncControlChips() {
        boolean hasStaticSrt = KoraMediaPlaybackService.hasActiveStaticSrt();
        boolean subOn = KoraMediaPlaybackService.isEffectiveSubtitleEnabled();
        String staticSubName = KoraMediaPlaybackService.getActiveStaticSrtName().toLowerCase(Locale.ROOT);
        boolean isLrcStatic = hasStaticSrt && staticSubName.endsWith(".lrc");
        subToggleChip.setText(hasStaticSrt
            ? (isLrcStatic ? (subOn ? "가사·대사 ON" : "가사·대사 OFF") : (subOn ? "자막 ON" : "자막 OFF"))
            : (subOn ? "한글자막 ON" : "한글자막 OFF"));
        setTextViewStartIcon(subToggleChip, R.drawable.ic_player_subtitles, 16, subOn ? COLOR_ICON_ACTIVE_BLUE : COLOR_ICON_DEFAULT);
        subToggleChip.setBackground(makeRoundedBg(
            subOn ? Color.parseColor("#E60284C7") : Color.parseColor("#991E293B"),
            dp(999),
            subOn ? Color.parseColor("#667DD3FC") : Color.parseColor("#33FFFFFF"),
            dp(1)
        ));

        boolean srtTranslating = KoraMediaPlaybackService.isStaticSrtTranslating();
        boolean canTranslateSrt = KoraMediaPlaybackService.canTranslateActiveStaticSrt();
        if (srtTranslateChip != null) {
            int nextVis = (srtTranslating || canTranslateSrt) ? View.VISIBLE : View.GONE;
            boolean visChanged = srtTranslateChip.getVisibility() != nextVis;
            srtTranslateChip.setVisibility(nextVis);
            if (srtTranslating) {
                int pct = KoraMediaPlaybackService.getStaticSrtTranslatePercent();
                srtTranslateChip.setText(pct > 0 ? ("번역 중지 " + pct + "%") : "번역 중지");
                setTextViewStartIcon(srtTranslateChip, R.drawable.ic_player_close, 15, Color.parseColor("#FECDD3"));
                srtTranslateChip.setBackground(makeRoundedBg(
                    Color.parseColor("#D9BE123C"),
                    dp(999),
                    Color.parseColor("#66FDA4AF"),
                    dp(1)
                ));
            } else if (canTranslateSrt) {
                srtTranslateChip.setText("한국어 번역");
                setTextViewStartIcon(srtTranslateChip, R.drawable.ic_player_subtitles, 16, COLOR_ICON_ACCENT);
                srtTranslateChip.setBackground(makeRoundedBg(
                    Color.parseColor("#CC0F172A"),
                    dp(999),
                    Color.parseColor("#8838BDF8"),
                    dp(1)
                ));
            }
            if (visChanged && bottomPrimaryRow != null) {
                bottomPrimaryRow.resetStyleCache();
            }
        }
        if (subtitleStatusStopBtn != null) {
            subtitleStatusStopBtn.setVisibility(srtTranslating ? View.VISIBLE : View.GONE);
        }

        boolean bgOn = KoraMediaPlaybackService.isBackgroundPlayEnabled();
        bgToggleChip.setText(bgOn ? "백그라운드 ON" : "백그라운드");
        setTextViewStartIcon(bgToggleChip, R.drawable.ic_player_headphones, isAudioMode ? 14 : 15, bgOn ? COLOR_ICON_ACTIVE_GREEN : COLOR_ICON_DEFAULT);
        bgToggleChip.setBackground(makeRoundedBg(
            bgOn ? Color.parseColor("#D9059669") : Color.parseColor("#991E293B"),
            dp(999),
            bgOn ? Color.parseColor("#666EE7B7") : Color.parseColor("#33FFFFFF"),
            dp(1)
        ));

        float rate = KoraMediaPlaybackService.getUserPlaybackRate();
        speedChip.setText(formatSpeedLabel(rate));
        boolean customSpeed = Math.abs(rate - 1.0f) >= 0.05f;
        setTextViewStartIcon(speedChip, R.drawable.ic_player_speed, 16, customSpeed ? COLOR_ICON_ACTIVE_BLUE : COLOR_ICON_DEFAULT);
        syncRotateChip();
        syncPlayPauseButton();
    }

    private void cycleOrientationMode() {
        int next = (orientationMode + 1) % 3;
        applyOrientationMode(next, true);
        scheduleAutoHideControls();
    }

    private void applyOrientationMode(int mode, boolean showFeedback) {
        orientationMode = mode;
        int requested;
        String label;
        if (mode == ORIENTATION_LANDSCAPE) {
            requested = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
            label = "가로고정";
        } else if (mode == ORIENTATION_PORTRAIT) {
            requested = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT;
            label = "세로고정";
        } else {
            requested = ActivityInfo.SCREEN_ORIENTATION_FULL_USER;
            label = "자동회전";
        }
        setRequestedOrientation(requested);
        syncRotateChip();
        if (showFeedback) {
            showCenterHud(R.drawable.ic_player_rotate, "화면 회전", label, 0, false);
            uiHandler.removeCallbacks(hideCenterHudRunnable);
            uiHandler.postDelayed(hideCenterHudRunnable, 700L);
        }
    }

    private void syncRotateChip() {
        if (rotateChip == null) return;
        boolean locked = orientationMode != ORIENTATION_AUTO;
        String label = orientationMode == ORIENTATION_LANDSCAPE
            ? "가로고정"
            : (orientationMode == ORIENTATION_PORTRAIT ? "세로고정" : "자동회전");
        rotateChip.setText(label);
        setTextViewStartIcon(rotateChip, R.drawable.ic_player_rotate, 16, locked ? COLOR_ICON_ACTIVE_BLUE : COLOR_ICON_DEFAULT);
        rotateChip.setBackground(makeRoundedBg(
            locked ? Color.parseColor("#E60284C7") : Color.parseColor("#991E293B"),
            dp(999),
            locked ? Color.parseColor("#667DD3FC") : Color.parseColor("#33FFFFFF"),
            dp(1)
        ));
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyImmersiveFullscreen();
        applySafeChromeInsets();
        syncTopChromeLayout();
        syncBottomControlsLayout();
        if (rootContainer != null) {
            ViewCompat.requestApplyInsets(rootContainer);
        }
        if (audioStageCard != null) {
            ViewGroup.LayoutParams lp = audioStageCard.getLayoutParams();
            if (lp != null) {
                lp.width = Math.min(dp(340), Math.max(dp(260), getResources().getDisplayMetrics().widthPixels - dp(40)));
                audioStageCard.setLayoutParams(lp);
            }
        }
        if (vlcVideoLayout != null) {
            MediaPlayer mp = KoraMediaPlaybackService.getMediaPlayer();
            if (mp != null && !mp.isReleased()) {
                mp.setVideoScale(SCALE_MODES[currentScaleModeIdx]);
            }
            vlcVideoLayout.requestLayout();
        }
    }

    private void syncPlayPauseButton() {
        boolean playing = isCurrentlyPlaying();
        int iconRes = playing ? R.drawable.ic_player_pause : R.drawable.ic_player_play;
        String desc = playing ? "일시정지" : "재생";
        if (playPauseBtn != null) {
            setSizedImageButtonVector(playPauseBtn, iconRes, 34, COLOR_ICON_DEFAULT);
            playPauseBtn.setContentDescription(desc);
        }
        if (audioPlayPauseBtn != null) {
            setSizedImageButtonVector(audioPlayPauseBtn, iconRes, 34, COLOR_ICON_DEFAULT);
            audioPlayPauseBtn.setContentDescription(desc);
        }
    }

    private boolean isCurrentlyPlaying() {
        MediaPlayer mp = KoraMediaPlaybackService.getMediaPlayer();
        return mp != null && !mp.isReleased() && mp.isPlaying();
    }

    private void updateUiForTrack(KoraMediaPlaybackService.QueueTrack track, int idx, int total) {
        if (track == null) return;
        isAudioMode = track.isAudio;
        titleText.setText(track.title);
        trackCountBadge.setText("목록 " + (idx + 1) + "/" + Math.max(1, total));
        boolean hasMultipleTracks = total > 1;
        int navVis = hasMultipleTracks ? View.VISIBLE : View.GONE;
        if (centerPrevBtn != null) centerPrevBtn.setVisibility(navVis);
        if (centerNextBtn != null) centerNextBtn.setVisibility(navVis);
        if (audioPrevBtn != null) audioPrevBtn.setVisibility(navVis);
        if (audioNextBtn != null) audioNextBtn.setVisibility(navVis);

        if (isAudioMode) {
            if (audioStageBadgeLabel != null) {
                audioStageBadgeLabel.setText(hasMultipleTracks ? "보이스팩" : "오디오");
            }
            audioStageTitle.setText(track.title);
            audioStageSubtitle.setText(track.packTitle + " · 트랙 " + (idx + 1) + " / " + Math.max(1, total));
            audioStageCard.setVisibility(View.VISIBLE);
            audioStageCard.setAlpha(1.0f);
            if (audioControlsRow != null) {
                audioControlsRow.setVisibility(touchLocked ? View.INVISIBLE : View.VISIBLE);
            }
            if (centerPlayOverlay != null) {
                centerPlayOverlay.setVisibility(View.GONE);
            }
        } else {
            audioStageCard.setVisibility(View.GONE);
            if (centerPlayOverlay != null) {
                boolean showCenter = controlsVisible && !touchLocked && (centerHudCard == null || centerHudCard.getVisibility() != View.VISIBLE);
                centerPlayOverlay.setVisibility(showCenter ? View.VISIBLE : View.GONE);
            }
        }
        applySafeChromeInsets();
        syncTopChromeLayout();
        syncBottomControlsLayout();
        syncPlayPauseButton();
    }

    private void syncProgressAndSubtitles() {
        MediaPlayer mp = KoraMediaPlaybackService.getMediaPlayer();
        if (mp == null || mp.isReleased()) return;
        long pos = Math.max(0L, mp.getTime());
        long dur = Math.max(0L, mp.getLength());

        if (!userScrubbingSeekBar && gestureMode != GESTURE_SEEK) {
            elapsedTimeText.setText(formatClock(pos));
            totalTimeText.setText(formatClock(dur));
            if (dur > 0L) {
                timelineSeekBar.setProgress((int) ((pos * 1000L) / dur));
            } else {
                timelineSeekBar.setProgress(0);
            }
        }

        KoraMediaSubtitleEngine sub = KoraMediaPlaybackService.getSubtitleEngine();
        if (KoraMediaPlaybackService.hasActiveStaticSrt()) {
            String cueText = KoraMediaPlaybackService.findActiveSubtitleTextAt(pos);
            if (cueText != null && !cueText.isEmpty()) {
                koSubtitleView.setText(cueText);
                if (koSubtitleView.getVisibility() != View.VISIBLE) {
                    koSubtitleView.setVisibility(View.VISIBLE);
                }
            } else if (koSubtitleView.getVisibility() == View.VISIBLE) {
                koSubtitleView.setVisibility(View.GONE);
            }
        } else if (sub != null && sub.isEnabled()) {
            sub.updatePlaybackPosition(pos);
            if (dur > 0L) sub.updateDurationMs(dur);
            String cueText = sub.findSubtitleTextAt(pos);
            if (cueText != null && !cueText.isEmpty()) {
                koSubtitleView.setText(cueText);
                if (koSubtitleView.getVisibility() != View.VISIBLE) {
                    koSubtitleView.setVisibility(View.VISIBLE);
                }
            } else if (koSubtitleView.getVisibility() == View.VISIBLE) {
                koSubtitleView.setVisibility(View.GONE);
            }
        } else if (koSubtitleView.getVisibility() == View.VISIBLE) {
            koSubtitleView.setVisibility(View.GONE);
        }
    }

    // ==================== SessionObserver Callbacks ====================

    @Override
    public void onTrackChanged(KoraMediaPlaybackService.QueueTrack track, int index, int total) {
        runOnUiThread(() -> {
            updateUiForTrack(track, index, total);
            syncControlChips();
        });
    }

    @Override
    public void onPlaybackEvent(int eventType) {
        if (eventType == MediaPlayer.Event.Playing
            || eventType == MediaPlayer.Event.Paused
            || eventType == MediaPlayer.Event.Stopped) {
            runOnUiThread(this::syncPlayPauseButton);
        }
    }

    @Override
    public void onCodecError(KoraMediaPlaybackService.QueueTrack track) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            new AlertDialog.Builder(this)
                .setTitle("코덱 재생 제한 감지")
                .setMessage("내장 플레이어에서 이 미디어 스트림을 디코딩하지 못했습니다. FileProvider를 통해 외부 미디어 플레이어로 여시겠습니까?")
                .setPositiveButton("외부 플레이어로 열기", (d, w) -> openCurrentInExternalPlayer())
                .setNegativeButton("닫기", null)
                .show();
        });
    }

    @Override
    public void onSubtitleStatus(String statusText, boolean busy, boolean error) {
        if (statusText == null || statusText.isEmpty()) return;
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed() || subtitleStatusBadge == null || subtitleStatusText == null) return;
            if (busy) {
                if (subtitleStatusSpinner != null) subtitleStatusSpinner.setVisibility(View.VISIBLE);
                if (subtitleStatusIcon != null) subtitleStatusIcon.setVisibility(View.GONE);
            } else {
                if (subtitleStatusSpinner != null) subtitleStatusSpinner.setVisibility(View.GONE);
                if (subtitleStatusIcon != null) {
                    subtitleStatusIcon.setImageResource(error ? R.drawable.ic_player_warning : R.drawable.ic_player_check);
                    subtitleStatusIcon.setImageTintList(ColorStateList.valueOf(error ? COLOR_ICON_WARN : COLOR_ICON_SUCCESS));
                    subtitleStatusIcon.setVisibility(View.VISIBLE);
                }
            }
            subtitleStatusText.setText(statusText);
            if (subtitleStatusStopBtn != null) {
                subtitleStatusStopBtn.setVisibility(
                    KoraMediaPlaybackService.isStaticSrtTranslating() ? View.VISIBLE : View.GONE
                );
            }
            subtitleStatusBadge.setVisibility(View.VISIBLE);
            syncControlChips();
            uiHandler.removeCallbacks(hideSubStatusRunnable);
            if (!busy) {
                uiHandler.postDelayed(hideSubStatusRunnable, error ? 6000L : 3200L);
            }
        });
    }

    @Override
    public void onSubtitleCueChanged() {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            syncProgressAndSubtitles();
            syncControlChips();
        });
    }

    @Override
    public void onSessionStopped() {
        runOnUiThread(() -> {
            if (!isFinishing() && !isDestroyed()) {
                finish();
            }
        });
    }

    // ==================== Formatting Helpers ====================

    private static String formatSpeedLabel(float rate) {
        if (Math.abs(rate - Math.round(rate * 10f) / 10f) < 0.01f) {
            return String.format(Locale.US, "%.1fx", rate);
        }
        return String.format(Locale.US, "%.2fx", rate);
    }

    private static String formatClock(long ms) {
        long totalSec = Math.max(0L, ms / 1000L);
        long sec = totalSec % 60L;
        long min = (totalSec / 60L) % 60L;
        long hr = totalSec / 3600L;
        if (hr > 0L) {
            return String.format(Locale.US, "%02d:%02d:%02d", hr, min, sec);
        }
        return String.format(Locale.US, "%02d:%02d", min, sec);
    }

    private int getScreenWidthDp() {
        float density = Math.max(1f, getResources().getDisplayMetrics().density);
        return Math.round(getResources().getDisplayMetrics().widthPixels / density);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
