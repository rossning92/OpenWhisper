package com.ross.speechtotext;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.provider.Settings;
import androidx.preference.PreferenceManager;
import android.content.res.Configuration;
import android.content.res.ColorStateList;

import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.view.ContextThemeWrapper;

import com.google.android.material.floatingactionbutton.FloatingActionButton;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.shape.RelativeCornerSize;

import java.util.List;
import java.util.ArrayList;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class FloatingService extends Service {
    static boolean isFeatureEnabled(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context)
                .getBoolean(MainActivity.KEY_FEATURE_ENABLED, true);
    }

    static void startIfReady(Context context) {
        boolean canShowOverlay = Settings.canDrawOverlays(context)
                || TypeAccessibilityService.getInstance() != null;
        if (isFeatureEnabled(context) && canShowOverlay) {
            context.startForegroundService(new Intent(context, FloatingService.class));
        }
    }

    static void stop(Context context) {
        context.stopService(new Intent(context, FloatingService.class));
    }

    private static FloatingService instance;

    static FloatingService getInstance() {
        return instance;
    }

    private WindowManager windowManager;
    private boolean overlayAttached;
    private LinearLayout container;
    private WindowManager.LayoutParams params;

    private FloatingActionButton floatingView;
    private FloatingActionButton cancelView;
    private final List<FloatingActionButton> termuxButtons = new ArrayList<>();
    private View.OnTouchListener dragTouchListener;
    private WaveformView waveformView;
    private android.widget.HorizontalScrollView termuxScroll;
    private LinearLayout termuxRow;
    private boolean onLeft = true;
    private int waveW, waveH;
    private String controlSize;
    private boolean isDictating = false;
    private boolean isTranscribing = false;
    private ObjectAnimator spinAnimator;
    private AlertDialog transcriptionErrorDialog;
    private Transcriber failedTranscriber;

    private volatile Transcriber transcriber;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static final String CHANNEL_ID = "FloatingServiceChannel";
    private static final String TERMUX_BASH_PATH =
            "/data/data/com.termux/files/usr/bin/bash";
    private static final String TERMUX_HOME = "/data/data/com.termux/files/home";
    private Context themedContext;
    private Notification notification;
    private final BroadcastReceiver screenOffReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                mainHandler.post(() -> {
                    if (isDictating) cancelDictation();
                });
            }
        }
    };

    private String getPrefSuffix() {
        return getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE
                ? "_landscape"
                : "_portrait";
    }

    private void savePosition() {
        SharedPreferences prefs = getSharedPreferences("FloatingButtonPrefs", MODE_PRIVATE);
        String suffix = getPrefSuffix();
        prefs.edit()
                .putInt("x" + suffix, params.x)
                .putInt("y" + suffix, params.y)
                .apply();
    }

    private void updatePositionFromPrefs() {
        SharedPreferences prefs = getSharedPreferences("FloatingButtonPrefs", MODE_PRIVATE);
        String suffix = getPrefSuffix();
        boolean hasOrientationPosition = prefs.contains("x" + suffix)
                && prefs.contains("y" + suffix);
        String xKey = hasOrientationPosition ? "x" + suffix : "x";
        String yKey = hasOrientationPosition ? "y" + suffix : "y";
        boolean hasSavedPosition = prefs.contains(xKey) && prefs.contains(yKey);
        params.x = prefs.getInt(xKey, usableWidth());
        params.y = prefs.getInt(yKey, defaultCenterY());
        windowManager.updateViewLayout(container, params);
        // Re-dock once the container dimensions are available. The saved x must
        // be re-snapped to this orientation's usable width.
        container.post(() -> {
            if (!hasSavedPosition) {
                params.y = Math.max(0, defaultCenterY() - container.getHeight() / 2);
                windowManager.updateViewLayout(container, params);
            }
            savePositionToEdge();
        });
    }

    // Width available to the container, excluding system bars and display cutout.
    // The window is positioned relative to this inset content area, so pinning
    // the right edge must use this (not the full display width), or the WM clamps
    // the window and it no longer sits flush.
    private int usableWidth() {
        WindowMetrics metrics = windowManager.getCurrentWindowMetrics();
        Insets insets = metrics.getWindowInsets().getInsets(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        return metrics.getBounds().width() - insets.left - insets.right;
    }

    private int defaultCenterY() {
        WindowMetrics metrics = windowManager.getCurrentWindowMetrics();
        Insets insets = metrics.getWindowInsets().getInsets(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        int usableHeight = metrics.getBounds().height() - insets.top - insets.bottom;
        boolean landscape = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
        return Math.round(usableHeight * (landscape ? 0.5f : 0.4f));
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyChildOrder();
        updatePositionFromPrefs();
        repinToEdge();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        windowManager = getSystemService(WindowManager.class);
        instance = this;
        createNotificationChannel();

        notification = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(R.string.service_running))
                .setSmallIcon(R.drawable.ic_graphic_eq)
                .build();
        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        registerReceiver(screenOffReceiver, new IntentFilter(Intent.ACTION_SCREEN_OFF));

        themedContext = com.google.android.material.color.DynamicColors.wrapContextIfAvailable(
                new ContextThemeWrapper(this, com.google.android.material.R.style.Theme_Material3_DayNight_NoActionBar));

        controlSize = readControlSize();
        updateWaveformDimensions();

        floatingView = createFab(R.drawable.ic_graphic_eq);
        floatingView.setContentDescription(getString(R.string.start_dictation));
        floatingView.setHapticFeedbackEnabled(true);
        floatingView.setOnClickListener(v -> toggleDictation());

        cancelView = createFab(R.drawable.ic_close);
        cancelView.setContentDescription(getString(R.string.cancel_dictation));
        cancelView.setVisibility(View.GONE);
        cancelView.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            cancelDictation();
        });

        waveformView = new WaveformView(themedContext);
        waveformView.setScale(getControlScale());
        waveformView.setVisibility(View.GONE);

        termuxRow = new LinearLayout(themedContext);
        termuxRow.setOrientation(LinearLayout.HORIZONTAL);
        termuxScroll = new android.widget.HorizontalScrollView(themedContext);
        termuxScroll.setHorizontalScrollBarEnabled(true);
        termuxScroll.addView(termuxRow);

        container = new LinearLayout(themedContext);
        container.setOrientation(LinearLayout.HORIZONTAL);
        container.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable controlGap = new GradientDrawable();
        controlGap.setColor(android.graphics.Color.TRANSPARENT);
        controlGap.setSize(Math.round(4 * getResources().getDisplayMetrics().density), 1);
        container.setDividerDrawable(controlGap);
        container.setShowDividers(LinearLayout.SHOW_DIVIDER_MIDDLE);
        termuxRow.setDividerDrawable(controlGap);
        termuxRow.setShowDividers(LinearLayout.SHOW_DIVIDER_MIDDLE);

        dragTouchListener = new View.OnTouchListener() {
            private int initialX, initialY;
            private float initialTouchX, initialTouchY;
            private static final int CLICK_THRESHOLD = 10;
            private boolean isDragging = false;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        isDragging = false;
                        initialX = params.x;
                        initialY = params.y;
                        initialTouchX = event.getRawX();
                        initialTouchY = event.getRawY();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dX = Math.abs(event.getRawX() - initialTouchX);
                        float dY = Math.abs(event.getRawY() - initialTouchY);
                        if (dX > CLICK_THRESHOLD || dY > CLICK_THRESHOLD) {
                            isDragging = true;
                            params.x = initialX + (int) (event.getRawX() - initialTouchX);
                            params.y = initialY + (int) (event.getRawY() - initialTouchY);
                            windowManager.updateViewLayout(container, params);
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (isDragging) {
                            savePositionToEdge();
                        } else {
                            v.performClick();
                        }
                        return true;
                }
                return false;
            }
        };
        floatingView.setOnTouchListener(dragTouchListener);
        waveformView.setOnTouchListener(dragTouchListener);
        cancelView.setOnTouchListener(dragTouchListener);
        rebuildTermuxButtons();

        applyChildOrder();

        TypeAccessibilityService accessibilityService = TypeAccessibilityService.getInstance();
        if (accessibilityService != null) {
            attachOverlay(accessibilityService, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY);
        } else if (Settings.canDrawOverlays(this)) {
            attachOverlay(this, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY);
        }
    }

    private void attachOverlay(Context windowContext, int layoutType) {
        windowManager = (WindowManager) windowContext.getSystemService(WINDOW_SERVICE);
        params = createOverlayLayoutParams(layoutType, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        windowManager.addView(container, params);
        overlayAttached = true;
        updatePositionFromPrefs();
    }

    private void detachOverlay() {
        if (overlayAttached) windowManager.removeView(container);
        overlayAttached = false;
    }

    void onAccessibilityServiceConnected(TypeAccessibilityService service) {
        if (overlayAttached
                && params.type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) return;
        detachOverlay();
        attachOverlay(service, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY);
    }

    void onAccessibilityServiceDisconnected() {
        // AccessibilityService and FloatingService callbacks run on the main thread.
        if (!overlayAttached
                || params.type != WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) return;
        detachOverlay();
        if (Settings.canDrawOverlays(this)) {
            attachOverlay(this, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY);
        }
    }

    private LinearLayout.LayoutParams fabLayoutParams(FloatingActionButton button) {
        // Material adds touch-target padding during measurement; exclude it here.
        // Exact content dimensions also prevent the last FAB from being squeezed.
        return new LinearLayout.LayoutParams(button.getCustomSize(), button.getCustomSize());
    }

    // The FAB hugs the docked edge and the action buttons grow inward, so their
    // order reverses with the edge.
    private void applyChildOrder() {
        container.removeAllViews();
        termuxRow.removeAllViews();
        for (FloatingActionButton button : termuxButtons) {
            termuxRow.addView(button, fabLayoutParams(button));
        }
        int unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        termuxRow.measure(unspecified, unspecified);
        floatingView.measure(unspecified, unspecified);
        int buttonWidth = floatingView.getMeasuredWidth();
        int gap = container.getDividerDrawable().getIntrinsicWidth();
        int waveformWidth = Math.min(waveW, Math.max(0, usableWidth()
                - (termuxButtons.isEmpty() ? 2 : 3) * buttonWidth - 3 * gap));
        int available = Math.max(buttonWidth, usableWidth()
                - waveformWidth - 2 * buttonWidth - 3 * gap);
        termuxScroll.setLayoutParams(new LinearLayout.LayoutParams(
                Math.min(available, termuxRow.getMeasuredWidth()),
                LinearLayout.LayoutParams.WRAP_CONTENT));
        termuxScroll.setVisibility(isDictating && !termuxButtons.isEmpty() ? View.VISIBLE : View.GONE);
        if (onLeft) {
            container.addView(floatingView, fabLayoutParams(floatingView));
            container.addView(termuxScroll);
            container.addView(waveformView, new LinearLayout.LayoutParams(waveformWidth, waveH));
            container.addView(cancelView, fabLayoutParams(cancelView));
        } else {
            container.addView(cancelView, fabLayoutParams(cancelView));
            container.addView(waveformView, new LinearLayout.LayoutParams(waveformWidth, waveH));
            container.addView(termuxScroll);
            container.addView(floatingView, fabLayoutParams(floatingView));
        }
    }

    private FloatingActionButton createFab(int iconRes) {
        FloatingActionButton fab = new FloatingActionButton(themedContext);
        fab.setImageResource(iconRes);
        fab.setShapeAppearanceModel(fab.getShapeAppearanceModel().toBuilder()
                .setAllCornerSizes(new RelativeCornerSize(0.5f)).build());
        fab.setEnsureMinTouchTargetSize(true);
        applyFabSize(fab);
        fab.setUseCompatPadding(true);
        fab.setCompatElevation(0f);
        fab.setCompatHoveredFocusedTranslationZ(0f);
        fab.setCompatPressedTranslationZ(0f);
        applyFabColors(fab, false);
        return fab;
    }

    private void applyFabColors(FloatingActionButton fab, boolean active) {
        String color = PreferenceManager.getDefaultSharedPreferences(this).getString(
                MainActivity.KEY_FLOATING_BUTTON_COLOR, "primary");
        int[] colors = ButtonColors.resolve(fab.getContext(), color, active);
        fab.setBackgroundTintList(ColorStateList.valueOf(colors[0]));
        fab.setImageTintList(ColorStateList.valueOf(colors[1]));
    }

    public void updateControlColors() {
        applyFabColors(floatingView, isDictating);
        applyFabColors(cancelView, false);
        for (FloatingActionButton button : termuxButtons) applyFabColors(button, false);
    }

    private String readControlSize() {
        return PreferenceManager.getDefaultSharedPreferences(this).getString(
                MainActivity.KEY_FLOATING_BUTTON_SIZE,
                MainActivity.FLOATING_BUTTON_SIZE_NORMAL);
    }

    private float getControlScale() {
        if (MainActivity.FLOATING_BUTTON_SIZE_LARGE.equals(controlSize)) return 1.4f;
        return MainActivity.FLOATING_BUTTON_SIZE_SMALL.equals(controlSize) ? 1f : 1.2f;
    }

    private void applyFabSize(FloatingActionButton fab) {
        float density = getResources().getDisplayMetrics().density;
        float scale = getControlScale();
        fab.setCustomSize(Math.round(40 * scale * density));
        fab.setMaxImageSize(Math.round(20 * scale * density));
    }

    private void updateWaveformDimensions() {
        float density = getResources().getDisplayMetrics().density;
        float scale = getControlScale();
        waveW = (int) (72 * density * scale);
        waveH = (int) (40 * density * scale);
    }

    void updateControlSize() {
        controlSize = readControlSize();
        applyFabSize(floatingView);
        applyFabSize(cancelView);
        for (FloatingActionButton button : termuxButtons) applyFabSize(button);
        updateWaveformDimensions();
        waveformView.setScale(getControlScale());
        applyChildOrder();
        container.requestLayout();
        container.post(this::savePositionToEdge);
    }

    void updateTermuxButtonVisibility() {
        rebuildTermuxButtons();
        applyChildOrder();
        repinToEdge();
    }

    private void rebuildTermuxButtons() {
        termuxButtons.clear();
        List<String> paths = TermuxScripts.parse(PreferenceManager.getDefaultSharedPreferences(this)
                .getString("termux_script_path", ""));
        for (int i = 0; i < paths.size(); i++) {
            String path = paths.get(i);
            FloatingActionButton button = createFab(R.drawable.ic_terminal);
            if (paths.size() >= 2) {
                button.setImageDrawable(TermuxButtonIcon.numbered(getResources(), i + 1));
            }
            button.setContentDescription(getString(R.string.stop_and_send_to_termux_script, i + 1, path));
            button.setVisibility(isDictating ? View.VISIBLE : View.GONE);
            button.setOnClickListener(v -> {
                if (!isDictating || isTranscribing) return;
                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                finishDictation(path);
            });
            termuxButtons.add(button);
        }
    }

    private WindowManager.LayoutParams createOverlayLayoutParams(int layoutType, int flags) {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, layoutType, flags, PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        return lp;
    }

    private void toggleDictation() {
        if (isTranscribing || transcriptionErrorDialog != null) return;
        floatingView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        if (!isDictating) {
            PowerManager powerManager = getSystemService(PowerManager.class);
            if (powerManager == null || !powerManager.isInteractive()) return;
            OfflineModel model = OfflineModel.selected(this);
            if (!OfflineModel.selfHosted(this) && !model.ready(this)) {
                startActivity(new Intent(this, ModelDownloadActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return;
            }
            enterDictationMode();
        } else {
            finishDictation(null);
        }
    }

    // Invoked by the accessibility service on the hardware long-press hotkey.
    void onHotkey() {
        mainHandler.post(this::toggleDictation);
    }

    boolean isDictating() {
        return isDictating;
    }

    // Enter confirms the current dictation (stop, transcribe, type).
    void onConfirmKey() {
        mainHandler.post(() -> {
            if (isDictating && !isTranscribing) finishDictation(null);
        });
    }

    // Escape cancels the current dictation without transcribing.
    void onCancelKey() {
        mainHandler.post(() -> {
            if (isDictating) cancelDictation();
        });
    }

    private void enterDictationMode() {
        isDictating = true;
        applyFabColors(floatingView, true);
        floatingView.setImageResource(R.drawable.ic_send);
        floatingView.setContentDescription(getString(R.string.stop_and_transcribe));
        waveformView.clear();
        waveformView.setVisibility(View.VISIBLE);
        cancelView.setVisibility(View.VISIBLE);
        updateTermuxButtonVisibility();
        startTranscriber();
    }

    private void cancelDictation() {
        Transcriber current = transcriber;
        if (current != null) current.stop();
        restoreNonMicrophoneForegroundType();
        closeTranscriber(current);
        exitDictationMode();
    }

    private void finishDictation(String scriptPath) {
        Transcriber current = transcriber;
        if (current != null) current.stop();
        restoreNonMicrophoneForegroundType();
        exitDictationMode();
        if (current == null) {
            showTranscriptionError(new Exception(getString(R.string.transcription_did_not_start)), null);
            return;
        }
        finishTranscription(current, scriptPath);
    }

    private void finishTranscription(Transcriber current, String scriptPath) {
        enterTranscribingMode();
        String finishingMessage = current.getFinishingMessage();
        if (finishingMessage != null) {
            Toast.makeText(this, finishingMessage, Toast.LENGTH_LONG).show();
        }
        executor.execute(() -> {
            try {
                String text = current.finish();
                mainHandler.post(() -> {
                    exitTranscribingMode();
                    if (scriptPath != null) {
                        runTermuxScript(this, text, scriptPath);
                    } else {
                        deliverTranscription(text);
                    }
                    closeTranscriber(current);
                });
            } catch (Exception e) {
                mainHandler.post(() -> {
                    exitTranscribingMode();
                    if (!current.canRetry()) closeTranscriber(current);
                    showTranscriptionError(
                            e, current.canRetry() ? current : null, scriptPath);
                });
            }
        });
    }

    static void runTermuxScript(Context context, String text) {
        runTermuxScript(context, text, TermuxScripts.first(
                PreferenceManager.getDefaultSharedPreferences(context)
                        .getString("termux_script_path", "")));
    }

    static void runTermuxScript(Context context, String text, String scriptPath) {
        scriptPath = scriptPath.trim();
        if (scriptPath.startsWith("~/")) {
            scriptPath = TERMUX_HOME + scriptPath.substring(1);
        }
        if (!scriptPath.startsWith("/") || scriptPath.endsWith("/")) {
            Toast.makeText(context,
                    context.getString(R.string.invalid_termux_path),
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (context.checkSelfPermission(TermuxPermissionActivity.RUN_COMMAND_PERMISSION)
                != PackageManager.PERMISSION_GRANTED) {
            Intent permissionIntent = new Intent(context, TermuxPermissionActivity.class);
            permissionIntent.putExtra(TermuxPermissionActivity.EXTRA_TRANSCRIPTION, text);
            permissionIntent.putExtra(TermuxPermissionActivity.EXTRA_SCRIPT_PATH, scriptPath);
            permissionIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(permissionIntent);
            return;
        }
        Intent intent = new Intent("com.termux.RUN_COMMAND");
        intent.setClassName("com.termux", "com.termux.app.RunCommandService");
        intent.putExtra("com.termux.RUN_COMMAND_PATH", TERMUX_BASH_PATH);
        intent.putExtra("com.termux.RUN_COMMAND_ARGUMENTS",
                new String[] { "--", scriptPath, text });
        intent.putExtra("com.termux.RUN_COMMAND_WORKDIR", TERMUX_HOME);
        intent.putExtra("com.termux.RUN_COMMAND_BACKGROUND", false);
        // Open Termux and switch to the new session.
        intent.putExtra("com.termux.RUN_COMMAND_SESSION_ACTION", "0");
        try {
            if (context.startService(intent) == null) {
                Toast.makeText(context, R.string.termux_start_failed, Toast.LENGTH_LONG).show();
            }
        } catch (Exception e) {
            Toast.makeText(context, context.getString(R.string.termux_run_failed, e.getMessage()),
                    Toast.LENGTH_LONG).show();
        }
    }

    private void showTranscriptionError(Exception error, Transcriber retryableTranscriber) {
        showTranscriptionError(error, retryableTranscriber, null);
    }

    private void showTranscriptionError(Exception error, Transcriber retryableTranscriber,
            String scriptPath) {
        failedTranscriber = retryableTranscriber;

        TextView messageView = new TextView(themedContext);
        int padding = (int) (24 * getResources().getDisplayMetrics().density);
        messageView.setPadding(padding, 0, padding, 0);
        String message = error.getMessage();
        messageView.setText(message == null || message.isEmpty() ? error.toString() : message);
        messageView.setTextIsSelectable(true);

        ScrollView scrollView = new ScrollView(themedContext);
        scrollView.addView(messageView);

        AlertDialog.Builder builder = new AlertDialog.Builder(themedContext)
                .setTitle(R.string.transcription_failed)
                .setView(scrollView)
                .setNegativeButton(R.string.close, (d, which) -> closeFailedTranscriber())
                .setOnCancelListener(d -> closeFailedTranscriber());
        if (retryableTranscriber != null) {
            builder.setPositiveButton(R.string.retry, (d, which) -> {
                transcriptionErrorDialog = null;
                failedTranscriber = null;
                finishTranscription(retryableTranscriber, scriptPath);
            });
        }
        AlertDialog dialog = builder.create();
        dialog.getWindow().setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY);
        dialog.setOnDismissListener(d -> {
            if (transcriptionErrorDialog == dialog) {
                transcriptionErrorDialog = null;
            }
        });
        transcriptionErrorDialog = dialog;
        dialog.show();
    }

    private void closeFailedTranscriber() {
        if (failedTranscriber != null) {
            closeTranscriber(failedTranscriber);
            failedTranscriber = null;
        }
    }

    private void enterTranscribingMode() {
        isTranscribing = true;
        floatingView.setImageResource(android.R.drawable.ic_popup_sync);
        floatingView.setContentDescription(getString(R.string.transcribing));
        spinAnimator = ObjectAnimator.ofFloat(floatingView, "alpha", 1f, 0.3f);
        spinAnimator.setDuration(600);
        spinAnimator.setRepeatCount(ValueAnimator.INFINITE);
        spinAnimator.setRepeatMode(ValueAnimator.REVERSE);
        spinAnimator.start();
    }

    private void exitTranscribingMode() {
        isTranscribing = false;
        if (spinAnimator != null) {
            spinAnimator.cancel();
            spinAnimator = null;
        }
        floatingView.setAlpha(1f);
        resetFabToDefault();
    }

    private void resetFabToDefault() {
        floatingView.setImageResource(R.drawable.ic_graphic_eq);
        floatingView.setContentDescription(getString(R.string.start_dictation));
        applyFabColors(floatingView, false);
    }

    private void exitDictationMode() {
        waveformView.setVisibility(View.GONE);
        isDictating = false;
        resetFabToDefault();
        cancelView.setVisibility(View.GONE);
        termuxScroll.setVisibility(View.GONE);
        repinToEdge();
    }

    private void startTranscriber() {
        try {
            startForeground(1, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                            | ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            Transcriber current = createTranscriber();
            synchronized (this) {
                transcriber = current;
            }
            current.start();
        } catch (Exception e) {
            Toast.makeText(this, getString(R.string.recording_failed, e.getMessage()), Toast.LENGTH_SHORT).show();
            closeTranscriber(transcriber);
            exitDictationMode();
        }
    }

    private Transcriber createTranscriber() {
        Transcriber[] session = new Transcriber[1];
        Transcriber.Listener listener = new Transcriber.Listener() {
            @Override
            public void onAmplitude(float amplitude) {
                mainHandler.post(() -> {
                    if (isDictating && transcriber == session[0]) {
                        waveformView.addAmplitude(amplitude);
                    }
                });
            }

            @Override
            public void onSpeechEnded() {
                mainHandler.post(() -> {
                    if (isDictating && !isTranscribing && transcriber == session[0]) {
                        finishDictation(null);
                    }
                });
            }

            @Override
            public void onFailure(String message) {
                mainHandler.post(() -> {
                    if (transcriber == session[0]) handleTranscriberFailure(message);
                });
            }
        };
        session[0] = new LocalTranscriber(this, listener);
        return session[0];
    }

    private void restoreNonMicrophoneForegroundType() {
        try {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } catch (Exception ignored) {
        }
    }

    private void deliverTranscription(String text) {
        boolean typed = typeViaAccessibility(text);
        if (!typed) {
            String action = PreferenceManager.getDefaultSharedPreferences(this)
                    .getString("no_input_action", "clipboard");
            if ("termux".equals(action)) {
                runTermuxScript(this, text);
                return;
            }
            ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            clipboard.setPrimaryClip(ClipData.newPlainText("transcription", text));
            Toast.makeText(this, R.string.copied_to_clipboard, Toast.LENGTH_SHORT).show();
        }
    }

    private void handleTranscriberFailure(String message) {
        if (!isDictating) return;
        Transcriber current = transcriber;
        if (current != null) current.stop();
        restoreNonMicrophoneForegroundType();
        exitDictationMode();
        closeTranscriber(current);
        showTranscriptionError(new Exception(message), null);
    }

    private void closeTranscriber(Transcriber current) {
        synchronized (this) {
            if (transcriber == current) transcriber = null;
        }
        if (current != null) current.close();
        restoreNonMicrophoneForegroundType();
    }

    private boolean typeViaAccessibility(String text) {
        TypeAccessibilityService service = TypeAccessibilityService.getInstance();
        return service != null && service.typeText(text);
    }

    private int edgeTargetX() {
        return onLeft ? 0 : usableWidth() - container.getWidth();
    }

    // Re-pin the docked edge after the container's width changes (entering or
    // leaving dictation grows/shrinks it). Posted so the new width is measured.
    private void repinToEdge() {
        container.post(() -> {
            params.x = edgeTargetX();
            windowManager.updateViewLayout(container, params);
        });
    }

    private void savePositionToEdge() {
        boolean left = params.x + container.getWidth() / 2 < usableWidth() / 2;
        if (left != onLeft) {
            onLeft = left;
            applyChildOrder();
        }
        container.post(() -> {
            ValueAnimator animator = ValueAnimator.ofInt(params.x, edgeTargetX());
            animator.setDuration(200);
            animator.addUpdateListener(animation -> {
                params.x = (int) animation.getAnimatedValue();
                windowManager.updateViewLayout(container, params);
            });
            animator.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animation) {
                    savePosition();
                }
            });
            animator.start();
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    private void createNotificationChannel() {
        NotificationChannel serviceChannel = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.floating_service_channel),
                NotificationManager.IMPORTANCE_LOW);
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(serviceChannel);
    }

    @Override
    public void onDestroy() {
        unregisterReceiver(screenOffReceiver);
        super.onDestroy();
        instance = null;
        if (transcriptionErrorDialog != null) {
            transcriptionErrorDialog.dismiss();
            transcriptionErrorDialog = null;
        }
        closeFailedTranscriber();
        if (spinAnimator != null) spinAnimator.cancel();
        Transcriber current = transcriber;
        if (current != null) current.stop();
        closeTranscriber(current);
        executor.shutdownNow();
        OfflineEngine.releaseAsync();
        if (container != null) detachOverlay();
    }
}
