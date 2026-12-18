package com.korastudio.app;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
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
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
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
    private TextView audioStageTitle;
    private TextView audioStageSubtitle;

    private TextView koSubtitleView;
    private LinearLayout topBadgesCol;
    private TextView subtitleStatusBadge;
    private TextView speedHoldBadge;

    // Center & Side Gesture HUDs
    private LinearLayout centerPlayOverlay;
    private TextView centerPrevBtn;
    private TextView centerNextBtn;
    private LinearLayout centerHudCard;
    private TextView centerHudTitle;
    private TextView centerHudValue;
    private ProgressBar centerHudBar;
    private TextView leftRippleBadge;
    private TextView rightRippleBadge;

    // Chrome controls
    private LinearLayout topChromeBar;
    private TextView titleText;
    private TextView trackCountBadge;
    private TextView rotateChip;
    private TextView subToggleChip;
    private TextView bgToggleChip;
    private TextView aspectChip;
    private TextView speedChip;

    private LinearLayout bottomChromeBar;
    private TextView elapsedTimeText;
    private TextView totalTimeText;
    private SeekBar timelineSeekBar;
    private TextView playPauseBtn;
    private TextView lockUnlockFloatingBtn;

    // Runtime UI & gesture state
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
        if (centerPlayOverlay != null && controlsVisible && !touchLocked) {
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
                                queue.add(new KoraMediaPlaybackService.QueueTrack(
                                    refItemId,
                                    refTrackIdx,
                                    tTitle,
                                    plName,
                                    f,
                                    KoraMediaVaultManager.isAudioExtension(f.getName()),
                                    0L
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
                    for (int i = 0; i < files.size(); i++) {
                        File f = files.get(i);
                        JSONObject tJson = (tracksArr != null && i < tracksArr.length()) ? tracksArr.optJSONObject(i) : null;
                        long resumeMs = tJson != null ? tJson.optLong("resumePositionMs", 0L) : 0L;
                        String trackTitle = files.size() == 1 ? packTitle : KoraMediaVaultManager.stripExtension(f.getName());
                        queue.add(new KoraMediaPlaybackService.QueueTrack(
                            itemId,
                            i,
                            trackTitle,
                            packTitle,
                            f,
                            KoraMediaVaultManager.isAudioExtension(f.getName()),
                            resumeMs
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

        // 2. Audio / Voice-pack center glass stage
        audioStageCard = new LinearLayout(this);
        audioStageCard.setOrientation(LinearLayout.VERTICAL);
        audioStageCard.setGravity(Gravity.CENTER);
        audioStageCard.setPadding(dp(28), dp(24), dp(28), dp(24));
        audioStageCard.setBackground(makeRoundedBg(Color.parseColor("#CC141720"), dp(22), Color.parseColor("#33FFFFFF"), dp(1)));
        audioStageCard.setVisibility(View.GONE);

        TextView audioIconBadge = new TextView(this);
        audioIconBadge.setText("🎧 AUDIO / VOICE PACK");
        audioIconBadge.setTextColor(Color.parseColor("#38BDF8"));
        audioIconBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        audioIconBadge.setTypeface(Typeface.DEFAULT_BOLD);
        audioStageCard.addView(audioIconBadge);

        audioStageTitle = new TextView(this);
        audioStageTitle.setTextColor(Color.WHITE);
        audioStageTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        audioStageTitle.setTypeface(Typeface.DEFAULT_BOLD);
        audioStageTitle.setGravity(Gravity.CENTER);
        audioStageTitle.setPadding(0, dp(10), 0, dp(6));
        audioStageCard.addView(audioStageTitle);

        audioStageSubtitle = new TextView(this);
        audioStageSubtitle.setTextColor(Color.parseColor("#B0B8C8"));
        audioStageSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        audioStageSubtitle.setGravity(Gravity.CENTER);
        audioStageCard.addView(audioStageSubtitle);

        int audioStageWidth = Math.min(dp(340), Math.max(dp(240), getResources().getDisplayMetrics().widthPixels - dp(40)));
        FrameLayout.LayoutParams audioCardLp = new FrameLayout.LayoutParams(
            audioStageWidth,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        );
        rootContainer.addView(audioStageCard, audioCardLp);

        // 3. Touch gesture capture layer (sits between video surface and HUD buttons)
        View gestureOverlay = new View(this);
        gestureOverlay.setOnTouchListener(this::handleStageTouch);
        rootContainer.addView(gestureOverlay, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ));

        // 4. Real-time Korean Subtitle (.ko.srt) Overlay
        koSubtitleView = new TextView(this);
        koSubtitleView.setTextColor(Color.WHITE);
        koSubtitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, subtitleFontSizeSp);
        koSubtitleView.setTypeface(Typeface.DEFAULT_BOLD);
        koSubtitleView.setGravity(Gravity.CENTER);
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

        // 5. Top Floating Badges (2.0x Long-Press Speed & Subtitle Pipeline Status)
        topBadgesCol = new LinearLayout(this);
        topBadgesCol.setOrientation(LinearLayout.VERTICAL);
        topBadgesCol.setGravity(Gravity.CENTER_HORIZONTAL);

        speedHoldBadge = new TextView(this);
        speedHoldBadge.setTextColor(Color.WHITE);
        speedHoldBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        speedHoldBadge.setTypeface(Typeface.DEFAULT_BOLD);
        speedHoldBadge.setPadding(dp(16), dp(7), dp(16), dp(7));
        speedHoldBadge.setBackground(makeRoundedBg(Color.parseColor("#D90284C7"), dp(999), Color.parseColor("#55FFFFFF"), dp(1)));
        speedHoldBadge.setVisibility(View.GONE);
        topBadgesCol.addView(speedHoldBadge);

        subtitleStatusBadge = new TextView(this);
        subtitleStatusBadge.setTextColor(Color.parseColor("#E2E8F0"));
        subtitleStatusBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        subtitleStatusBadge.setPadding(dp(14), dp(6), dp(14), dp(6));
        subtitleStatusBadge.setBackground(makeRoundedBg(Color.parseColor("#CC111827"), dp(999), Color.parseColor("#3338BDF8"), dp(1)));
        subtitleStatusBadge.setVisibility(View.GONE);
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
        badgesLp.topMargin = dp(64);
        rootContainer.addView(topBadgesCol, badgesLp);

        // 6. Double-Tap Left / Right Cumulative Seek Pills
        leftRippleBadge = makeDoubleTapPill();
        FrameLayout.LayoutParams leftLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_VERTICAL | Gravity.START
        );
        leftLp.leftMargin = dp(42);
        rootContainer.addView(leftRippleBadge, leftLp);

        rightRippleBadge = makeDoubleTapPill();
        FrameLayout.LayoutParams rightLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_VERTICAL | Gravity.END
        );
        rightLp.rightMargin = dp(42);
        rootContainer.addView(rightRippleBadge, rightLp);

        // 7. Center Play/Pause Overlay & Center Gesture HUD
        buildCenterPlayOverlay();

        centerHudCard = new LinearLayout(this);
        centerHudCard.setOrientation(LinearLayout.VERTICAL);
        centerHudCard.setGravity(Gravity.CENTER);
        centerHudCard.setPadding(dp(22), dp(14), dp(22), dp(14));
        centerHudCard.setBackground(makeRoundedBg(Color.parseColor("#D90F131C"), dp(16), Color.parseColor("#33FFFFFF"), dp(1)));
        centerHudCard.setVisibility(View.GONE);

        centerHudTitle = new TextView(this);
        centerHudTitle.setTextColor(Color.parseColor("#94A3B8"));
        centerHudTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        centerHudTitle.setTypeface(Typeface.DEFAULT_BOLD);
        centerHudCard.addView(centerHudTitle);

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
        lockUnlockFloatingBtn = makeChipButton("🔒 터치 잠금 해제", true);
        lockUnlockFloatingBtn.setPadding(dp(18), dp(12), dp(18), dp(12));
        lockUnlockFloatingBtn.setVisibility(View.GONE);
        lockUnlockFloatingBtn.setOnClickListener(v -> {
            touchLocked = false;
            lockUnlockFloatingBtn.setVisibility(View.GONE);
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
            Insets visibleInsets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout()
                    | WindowInsetsCompat.Type.systemGestures()
            );
            Insets persistentInsets = windowInsets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout()
            );
            safeInsetLeft = Math.max(visibleInsets.left, persistentInsets.left);
            safeInsetTop = Math.max(visibleInsets.top, persistentInsets.top);
            safeInsetRight = Math.max(visibleInsets.right, persistentInsets.right);
            safeInsetBottom = Math.max(visibleInsets.bottom, persistentInsets.bottom);
            applySafeChromeInsets();
            return windowInsets;
        });
        applySafeChromeInsets();
        ViewCompat.requestApplyInsets(rootContainer);
    }

    private void applySafeChromeInsets() {
        boolean isPortrait = getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT;
        int topPad = Math.max(safeInsetTop, dp(isPortrait ? 32 : 12)) + dp(isPortrait ? 20 : 10);
        int bottomPad = Math.max(safeInsetBottom, dp(isPortrait ? 40 : 14)) + dp(isPortrait ? 24 : 12);
        int leftPad = Math.max(safeInsetLeft, dp(isPortrait ? 16 : 20)) + dp(8);
        int rightPad = Math.max(safeInsetRight, dp(isPortrait ? 16 : 20)) + dp(8);

        topEdgeGuardPx = topPad + dp(8);
        bottomEdgeGuardPx = bottomPad + dp(12);
        sideEdgeGuardPx = Math.max(dp(24), Math.max(safeInsetLeft, safeInsetRight) + dp(8));

        if (topChromeBar != null) {
            topChromeBar.setPadding(leftPad, topPad, rightPad, dp(14));
        }
        if (bottomChromeBar != null) {
            bottomChromeBar.setPadding(leftPad, dp(14), rightPad, bottomPad);
        }
        if (topBadgesCol != null && topBadgesCol.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) topBadgesCol.getLayoutParams();
            lp.topMargin = topPad + dp(56);
            topBadgesCol.setLayoutParams(lp);
        }
        if (koSubtitleView != null && koSubtitleView.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) koSubtitleView.getLayoutParams();
            lp.setMargins(leftPad + dp(12), 0, rightPad + dp(12), dp(subtitleBottomMarginDp) + bottomPad + dp(40));
            koSubtitleView.setLayoutParams(lp);
        }
        if (lockUnlockFloatingBtn != null && lockUnlockFloatingBtn.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) lockUnlockFloatingBtn.getLayoutParams();
            lp.leftMargin = leftPad + dp(4);
            lockUnlockFloatingBtn.setLayoutParams(lp);
        }
    }

    private void buildCenterPlayOverlay() {
        centerPlayOverlay = new LinearLayout(this);
        centerPlayOverlay.setOrientation(LinearLayout.HORIZONTAL);
        centerPlayOverlay.setGravity(Gravity.CENTER);

        centerPrevBtn = new TextView(this);
        centerPrevBtn.setText("⏮");
        centerPrevBtn.setContentDescription("이전 트랙");
        centerPrevBtn.setTextColor(Color.WHITE);
        centerPrevBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        centerPrevBtn.setGravity(Gravity.CENTER);
        centerPrevBtn.setMinWidth(dp(54));
        centerPrevBtn.setMinHeight(dp(54));
        centerPrevBtn.setBackground(makeRoundedBg(Color.parseColor("#A60F172A"), dp(999), Color.parseColor("#4DFFFFFF"), dp(1)));
        centerPrevBtn.setVisibility(View.GONE);
        centerPrevBtn.setOnClickListener(v -> {
            KoraMediaPlaybackService.playPreviousOrRewind(this);
            scheduleAutoHideControls();
        });
        LinearLayout.LayoutParams prevLp = new LinearLayout.LayoutParams(dp(54), dp(54));
        prevLp.rightMargin = dp(24);
        centerPlayOverlay.addView(centerPrevBtn, prevLp);

        playPauseBtn = new TextView(this);
        playPauseBtn.setText("⏸");
        playPauseBtn.setContentDescription("재생 또는 일시정지");
        playPauseBtn.setTextColor(Color.WHITE);
        playPauseBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        playPauseBtn.setTypeface(Typeface.DEFAULT_BOLD);
        playPauseBtn.setGravity(Gravity.CENTER);
        playPauseBtn.setMinWidth(dp(72));
        playPauseBtn.setMinHeight(dp(72));
        playPauseBtn.setBackground(makeRoundedBg(Color.parseColor("#CC0F172A"), dp(999), Color.parseColor("#66FFFFFF"), dp(2)));
        playPauseBtn.setOnClickListener(v -> {
            KoraMediaPlaybackService.togglePlayPause();
            syncPlayPauseButton();
            scheduleAutoHideControls();
        });
        centerPlayOverlay.addView(playPauseBtn, new LinearLayout.LayoutParams(dp(72), dp(72)));

        centerNextBtn = new TextView(this);
        centerNextBtn.setText("⏭");
        centerNextBtn.setContentDescription("다음 트랙");
        centerNextBtn.setTextColor(Color.WHITE);
        centerNextBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        centerNextBtn.setGravity(Gravity.CENTER);
        centerNextBtn.setMinWidth(dp(54));
        centerNextBtn.setMinHeight(dp(54));
        centerNextBtn.setBackground(makeRoundedBg(Color.parseColor("#A60F172A"), dp(999), Color.parseColor("#4DFFFFFF"), dp(1)));
        centerNextBtn.setVisibility(View.GONE);
        centerNextBtn.setOnClickListener(v -> {
            KoraMediaPlaybackService.playNext(this);
            scheduleAutoHideControls();
        });
        LinearLayout.LayoutParams nextLp = new LinearLayout.LayoutParams(dp(54), dp(54));
        nextLp.leftMargin = dp(24);
        centerPlayOverlay.addView(centerNextBtn, nextLp);

        rootContainer.addView(centerPlayOverlay, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ));
    }

    private void buildTopChromeBar() {
        topChromeBar = new LinearLayout(this);
        topChromeBar.setOrientation(LinearLayout.HORIZONTAL);
        topChromeBar.setGravity(Gravity.CENTER_VERTICAL);
        topChromeBar.setPadding(dp(20), dp(24), dp(20), dp(14));
        topChromeBar.setBackground(new GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            new int[] { Color.parseColor("#E007090E"), Color.TRANSPARENT }
        ));

        TextView backBtn = makeChipButton("← 닫기", false);
        backBtn.setOnClickListener(v -> exitPlayerCleanly());
        topChromeBar.addView(backBtn);

        titleText = new TextView(this);
        titleText.setTextColor(Color.WHITE);
        titleText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        titleText.setTypeface(Typeface.DEFAULT_BOLD);
        titleText.setSingleLine(true);
        titleText.setEllipsize(TextUtils.TruncateAt.END);
        titleText.setPadding(dp(12), 0, dp(10), 0);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        topChromeBar.addView(titleText, titleLp);

        HorizontalScrollView actionsScroll = new HorizontalScrollView(this);
        actionsScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout actionsRow = new LinearLayout(this);
        actionsRow.setOrientation(LinearLayout.HORIZONTAL);
        actionsRow.setGravity(Gravity.CENTER_VERTICAL);

        trackCountBadge = makeChipButton("목록 1/1", false);
        trackCountBadge.setOnClickListener(v -> showQueuePickerDialog());
        addChipWithGap(actionsRow, trackCountBadge);

        bgToggleChip = makeChipButton("🎧 백그라운드", false);
        bgToggleChip.setOnClickListener(v -> toggleBackgroundPlay());
        addChipWithGap(actionsRow, bgToggleChip);

        TextView tracksBtn = makeChipButton("트랙", false);
        tracksBtn.setOnClickListener(v -> showAudioSpuTrackDialog());
        addChipWithGap(actionsRow, tracksBtn);

        TextView extPlayerBtn = makeChipButton("외부 재생", false);
        extPlayerBtn.setOnClickListener(v -> openCurrentInExternalPlayer());
        addChipWithGap(actionsRow, extPlayerBtn);

        actionsScroll.addView(actionsRow);
        topChromeBar.addView(actionsScroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        rootContainer.addView(topChromeBar, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        ));
    }

    private void buildBottomChromeBar() {
        bottomChromeBar = new LinearLayout(this);
        bottomChromeBar.setOrientation(LinearLayout.VERTICAL);
        bottomChromeBar.setPadding(dp(20), dp(14), dp(20), dp(36));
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

        // Row 2: Streamlined Core Auxiliary Controls (Lock / Subtitle / Speed / Aspect / Rotate)
        HorizontalScrollView controlsScroll = new HorizontalScrollView(this);
        controlsScroll.setHorizontalScrollBarEnabled(false);
        controlsScroll.setFillViewport(true);
        LinearLayout controlsRow = new LinearLayout(this);
        controlsRow.setOrientation(LinearLayout.HORIZONTAL);
        controlsRow.setGravity(Gravity.CENTER);
        controlsRow.setPadding(0, dp(8), 0, 0);

        TextView lockBtn = makeChipButton("🔒 잠금", false);
        lockBtn.setOnClickListener(v -> {
            touchLocked = true;
            setControlsVisible(false);
            revealUnlockPillTemporarily();
        });
        addChipWithGap(controlsRow, lockBtn);

        subToggleChip = makeChipButton("한글자막 OFF", false);
        subToggleChip.setOnClickListener(v -> toggleKoreanSubtitles());
        addChipWithGap(controlsRow, subToggleChip);

        speedChip = makeChipButton("1.0x", false);
        speedChip.setOnClickListener(v -> cyclePlaybackSpeed());
        addChipWithGap(controlsRow, speedChip);

        aspectChip = makeChipButton(SCALE_LABELS[0], false);
        aspectChip.setOnClickListener(v -> cycleAspectRatioMode());
        addChipWithGap(controlsRow, aspectChip);

        rotateChip = makeChipButton("🔄 자동회전", false);
        rotateChip.setOnClickListener(v -> cycleOrientationMode());
        addChipWithGap(controlsRow, rotateChip);

        controlsScroll.addView(controlsRow, new HorizontalScrollView.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        bottomChromeBar.addView(controlsScroll);

        rootContainer.addView(bottomChromeBar, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ));
    }

    private TextView makeChipButton(String label, boolean accent) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setMinWidth(dp(48));
        tv.setMinHeight(dp(48));
        tv.setPadding(dp(14), dp(10), dp(14), dp(10));
        tv.setBackground(makeRoundedBg(
            accent ? Color.parseColor("#E60284C7") : Color.parseColor("#B31E293B"),
            dp(999),
            accent ? Color.parseColor("#667DD3FC") : Color.parseColor("#3DFFFFFF"),
            dp(1)
        ));
        return tv;
    }

    private TextView makeDoubleTapPill() {
        TextView tv = new TextView(this);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(20), dp(14), dp(20), dp(14));
        tv.setBackground(makeRoundedBg(Color.parseColor("#CC0F172A"), dp(999), Color.parseColor("#5538BDF8"), dp(1)));
        tv.setVisibility(View.GONE);
        return tv;
    }

    private static void addChipWithGap(LinearLayout parent, View child) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        );
        if (parent.getChildCount() > 0) {
            lp.leftMargin = (int) (parent.getResources().getDisplayMetrics().density * 8f);
        }
        parent.addView(child, lp);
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
                    showCenterHud(
                        "재생 제어",
                        isCurrentlyPlaying() ? "▶ 재생" : "⏸ 일시정지",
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
                speedHoldBadge.setText(String.format(Locale.US, "⏩ %.1fx 배속 재생 중", longPressSpeed));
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
                    showCenterHud("☀ 화면 밝기", pct + "%", Math.round(activeBrightness * 1000f), true);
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
                        pct == 0 ? "🔇 음소거" : "🔊 미디어 음량",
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
            leftRippleBadge.setText("⏪ -" + cumulativeLeftTapSec + "초");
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
            rightRippleBadge.setText("+" + cumulativeRightTapSec + "초 ⏩");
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
        centerHudTitle.setText(title);
        centerHudValue.setText(value);
        centerHudBar.setVisibility(showBar ? View.VISIBLE : View.GONE);
        if (showBar) {
            centerHudBar.setProgress(Math.max(0, Math.min(1000, progressPermille)));
        }
        if (centerPlayOverlay != null) {
            centerPlayOverlay.setVisibility(View.GONE);
        }
        centerHudCard.setVisibility(View.VISIBLE);
    }

    // ==================== Controls & Dialogs ====================

    private void setControlsVisible(boolean visible) {
        controlsVisible = visible;
        topChromeBar.setVisibility(visible ? View.VISIBLE : View.GONE);
        bottomChromeBar.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (centerPlayOverlay != null) {
            boolean showCenter = visible && !touchLocked && (centerHudCard == null || centerHudCard.getVisibility() != View.VISIBLE);
            centerPlayOverlay.setVisibility(showCenter ? View.VISIBLE : View.GONE);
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
        KoraMediaSubtitleEngine sub = KoraMediaPlaybackService.getSubtitleEngine();
        if (sub == null) return;
        boolean next = !sub.isEnabled();
        sub.setEnabled(next);
        try {
            KoraMediaVaultManager.saveSettingsPatch(this, new JSONObject().put("koSubtitleEnabled", next));
        } catch (Exception ignored) {}
        if (!next) {
            koSubtitleView.setVisibility(View.GONE);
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
        showCenterHud("화면 비율", SCALE_LABELS[currentScaleModeIdx], 0, false);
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
        showCenterHud("재생 배속", formatSpeedLabel(next), 0, false);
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
                String prefix = (trackId == curAud) ? "✓ [음성] " : "   [음성] ";
                items.add(prefix + td.name);
                actions.add(() -> mp.setAudioTrack(trackId));
            }
        }
        if (spuTracks != null) {
            int curSpu = mp.getSpuTrack();
            for (MediaPlayer.TrackDescription td : spuTracks) {
                final int trackId = td.id;
                String prefix = (trackId == curSpu) ? "✓ [내장자막] " : "   [내장자막] ";
                items.add(prefix + td.name);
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
        KoraMediaSubtitleEngine sub = KoraMediaPlaybackService.getSubtitleEngine();
        boolean subOn = sub != null && sub.isEnabled();
        subToggleChip.setText(subOn ? "한글자막 ON" : "한글자막 OFF");
        subToggleChip.setBackground(makeRoundedBg(
            subOn ? Color.parseColor("#E60284C7") : Color.parseColor("#991E293B"),
            dp(999),
            subOn ? Color.parseColor("#667DD3FC") : Color.parseColor("#33FFFFFF"),
            dp(1)
        ));

        boolean bgOn = KoraMediaPlaybackService.isBackgroundPlayEnabled();
        bgToggleChip.setText(bgOn ? "🎧 백그라운드 ON" : "🎧 백그라운드");
        bgToggleChip.setBackground(makeRoundedBg(
            bgOn ? Color.parseColor("#D9059669") : Color.parseColor("#991E293B"),
            dp(999),
            bgOn ? Color.parseColor("#666EE7B7") : Color.parseColor("#33FFFFFF"),
            dp(1)
        ));

        speedChip.setText(formatSpeedLabel(KoraMediaPlaybackService.getUserPlaybackRate()));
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
            label = "🔄 가로고정";
        } else if (mode == ORIENTATION_PORTRAIT) {
            requested = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT;
            label = "🔄 세로고정";
        } else {
            requested = ActivityInfo.SCREEN_ORIENTATION_FULL_USER;
            label = "🔄 자동회전";
        }
        setRequestedOrientation(requested);
        syncRotateChip();
        if (showFeedback) {
            showCenterHud("화면 회전", label, 0, false);
            uiHandler.removeCallbacks(hideCenterHudRunnable);
            uiHandler.postDelayed(hideCenterHudRunnable, 700L);
        }
    }

    private void syncRotateChip() {
        if (rotateChip == null) return;
        boolean locked = orientationMode != ORIENTATION_AUTO;
        String label = orientationMode == ORIENTATION_LANDSCAPE
            ? "🔄 가로고정"
            : (orientationMode == ORIENTATION_PORTRAIT ? "🔄 세로고정" : "🔄 자동회전");
        rotateChip.setText(label);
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
        if (rootContainer != null) {
            ViewCompat.requestApplyInsets(rootContainer);
        }
        if (audioStageCard != null) {
            ViewGroup.LayoutParams lp = audioStageCard.getLayoutParams();
            if (lp != null) {
                lp.width = Math.min(dp(340), Math.max(dp(240), getResources().getDisplayMetrics().widthPixels - dp(40)));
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
        if (playPauseBtn == null) return;
        boolean playing = isCurrentlyPlaying();
        playPauseBtn.setText(playing ? "⏸" : "▶");
        playPauseBtn.setContentDescription(playing ? "일시정지" : "재생");
    }

    private boolean isCurrentlyPlaying() {
        MediaPlayer mp = KoraMediaPlaybackService.getMediaPlayer();
        return mp != null && !mp.isReleased() && mp.isPlaying();
    }

    private void updateUiForTrack(KoraMediaPlaybackService.QueueTrack track, int idx, int total) {
        if (track == null) return;
        titleText.setText(track.title);
        trackCountBadge.setText("목록 " + (idx + 1) + "/" + Math.max(1, total));
        boolean hasMultipleTracks = total > 1;
        if (centerPrevBtn != null) {
            centerPrevBtn.setVisibility(hasMultipleTracks ? View.VISIBLE : View.GONE);
        }
        if (centerNextBtn != null) {
            centerNextBtn.setVisibility(hasMultipleTracks ? View.VISIBLE : View.GONE);
        }
        if (track.isAudio) {
            audioStageTitle.setText(track.title);
            audioStageSubtitle.setText(track.packTitle + " · 트랙 " + (idx + 1) + " / " + Math.max(1, total));
            audioStageCard.setVisibility(View.VISIBLE);
        } else {
            audioStageCard.setVisibility(View.GONE);
        }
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
        if (sub != null && sub.isEnabled()) {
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
            if (isFinishing() || isDestroyed() || subtitleStatusBadge == null) return;
            subtitleStatusBadge.setText((busy ? "⏳ " : (error ? "⚠ " : "✓ ")) + statusText);
            subtitleStatusBadge.setVisibility(View.VISIBLE);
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

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
