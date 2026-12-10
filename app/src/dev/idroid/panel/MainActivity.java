// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.PerformanceHintManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
import android.util.Log;
import android.view.Choreographer;
import android.view.KeyEvent;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Toast;
import android.window.BackEvent;
import android.window.OnBackAnimationCallback;
import android.window.OnBackInvokedDispatcher;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * The iPhone that runs on this device: boots it (Kernel) and shows its screen, on the whole
 * of this one's, with its sound. The Android volume keys are the phone's volume keys; there
 * is no side button (iOS is set not to lock: tools/fwprep/data.go).
 */
public final class MainActivity extends Activity {
    private static final String PREFS = "idroid_prefs";
    private static final String PREF_GESTURE_LOCK = "gesture_lock";
    private static final String SECURE_DISABLE_GESTURES = "disable_gestures";
    private static final String SECURE_HIDE_GESTURE_BAR = "hide_gesture_bar_enable";
    private static final long VOL_TRIPLE_GAP_MS = 380;
    private static final long ADPF_TARGET_NS = 8_333_333L;  // 120 Hz

    private PanelLink link;
    private AudioLink sound;
    private PanelView panel;
    private HomeReady homeReady;

    // Exclusive full-screen gesture lock (ColorOS/OEM disable_gestures via WRITE_SECURE_SETTINGS).
    // Triple-pressing either volume key toggles unlocked mode while staying on the current screen.
    private boolean gestureLockActive;
    private int savedHideGestureBar = -1;
    private boolean manuallyUnlocked;
    private int lastVolKeyCode;
    private int volTapCount;
    private long lastVolTapMs;
    private int swallowVolUpCode;
    private Toast gestureToast;

    // Android Performance Hint Manager (ADPF, API 31+): reports 120 Hz frame pacing for the UI
    // and libgpuhost.so threads so OEM governors lift conservative big-core frequency caps.
    private PerformanceHintManager.Session adpfSession;
    private int adpfBoundGpuPid = -1;
    private int adpfTidCount;
    private long adpfLastFrames;
    private long adpfLastFrameNs;
    private boolean adpfChoreographerActive;
    private final Choreographer.FrameCallback adpfTick = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            if (!adpfChoreographerActive) return;
            reportAdpfFrame(frameTimeNanos);
            Choreographer.getInstance().postFrameCallback(this);
        }
    };
    private final BroadcastReceiver screenOffReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            releaseGestureLock();
        }
    };
    private boolean screenOffRegistered;

    static boolean isGestureLockEnabled(Context c) {
        return c.getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(PREF_GESTURE_LOCK, true);
    }

    static void setGestureLockEnabled(Context c, boolean enabled) {
        c.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(PREF_GESTURE_LOCK, enabled).apply();
    }

    static boolean hasSecureSettingsPermission(Context c) {
        return c.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED;
    }

    private void applyGestureLock() {
        if (gestureLockActive || manuallyUnlocked || !hasWindowFocus()) return;
        if (!isGestureLockEnabled(this) || !hasSecureSettingsPermission(this)) return;
        try {
            if (Settings.Secure.putInt(getContentResolver(), SECURE_DISABLE_GESTURES, 1)) {
                gestureLockActive = true;
                savedHideGestureBar = Settings.Secure.getInt(getContentResolver(), SECURE_HIDE_GESTURE_BAR, -1);
                if (savedHideGestureBar == 0) {
                    Settings.Secure.putInt(getContentResolver(), SECURE_HIDE_GESTURE_BAR, 1);
                }
            }
        } catch (RuntimeException ignored) { }
    }

    private void releaseGestureLock() {
        if (!gestureLockActive) return;
        gestureLockActive = false;
        try {
            Settings.Secure.putInt(getContentResolver(), SECURE_DISABLE_GESTURES, 0);
            if (savedHideGestureBar == 0) {
                Settings.Secure.putInt(getContentResolver(), SECURE_HIDE_GESTURE_BAR, 0);
            }
            savedHideGestureBar = -1;
        } catch (RuntimeException ignored) { }
    }

    private int[] collectAdpfTids(int gpuPid) {
        List<Integer> list = new ArrayList<>();
        list.add(android.os.Process.myTid());
        if (gpuPid > 0) {
            File[] tasks = new File("/proc/" + gpuPid + "/task").listFiles();
            if (tasks != null) {
                for (File f : tasks) {
                    try {
                        int tid = Integer.parseInt(f.getName());
                        if (tid > 0 && !list.contains(tid)) list.add(tid);
                        if (list.size() >= 24) break;
                    } catch (NumberFormatException ignored) { }
                }
            }
        }
        int[] out = new int[list.size()];
        for (int i = 0; i < out.length; ++i) out[i] = list.get(i);
        return out;
    }

    private void startAdpf() {
        if (Build.VERSION.SDK_INT < 31) return;
        ensureAdpfSession();
        if (!adpfChoreographerActive) {
            adpfChoreographerActive = true;
            adpfLastFrames = DisplayLink.frames();
            adpfLastFrameNs = 0;
            Choreographer.getInstance().postFrameCallback(adpfTick);
        }
    }

    private void stopAdpf() {
        adpfChoreographerActive = false;
        if (Build.VERSION.SDK_INT >= 31 && adpfSession != null) {
            try { adpfSession.close(); } catch (RuntimeException ignored) { }
            adpfSession = null;
            adpfBoundGpuPid = -1;
            adpfTidCount = 0;
        }
    }

    private void ensureAdpfSession() {
        if (Build.VERSION.SDK_INT < 31) return;
        int gpuPid = Gpu.hostPid;
        if (adpfSession != null && gpuPid == adpfBoundGpuPid) return;
        PerformanceHintManager mgr = getSystemService(PerformanceHintManager.class);
        if (mgr == null) return;
        int[] tids = collectAdpfTids(gpuPid);
        if (tids.length == 0) return;
        if (adpfSession != null && Build.VERSION.SDK_INT >= 34) {
            try {
                adpfSession.setThreads(tids);
                adpfBoundGpuPid = gpuPid;
                adpfTidCount = tids.length;
                Log.i("iDroid", "ADPF 120 Hz hint updated (" + tids.length + " threads, gpuPid=" + gpuPid + ")");
                return;
            } catch (RuntimeException ignored) { }
        }
        if (adpfSession != null) {
            try { adpfSession.close(); } catch (RuntimeException ignored) { }
            adpfSession = null;
        }
        try {
            adpfSession = mgr.createHintSession(tids, ADPF_TARGET_NS);
            if (adpfSession != null) {
                adpfBoundGpuPid = gpuPid;
                adpfTidCount = tids.length;
                Log.i("iDroid", "ADPF 120 Hz hint active (" + tids.length + " threads, gpuPid=" + gpuPid + ")");
            }
        } catch (RuntimeException e) {
            // Fall back to UI thread alone if OEM blocks cross-process TIDs in one session.
            if (tids.length > 1) {
                try {
                    adpfSession = mgr.createHintSession(new int[]{android.os.Process.myTid()}, ADPF_TARGET_NS);
                    if (adpfSession != null) {
                        adpfBoundGpuPid = gpuPid;
                        adpfTidCount = 1;
                        Log.i("iDroid", "ADPF 120 Hz hint active (1 ui thread)");
                    }
                } catch (RuntimeException ignored) { }
            }
        }
    }

    private void reportAdpfFrame(long frameTimeNanos) {
        if (Build.VERSION.SDK_INT < 31) return;
        if (adpfSession == null || (Gpu.hostPid > 0 && adpfBoundGpuPid != Gpu.hostPid)) {
            ensureAdpfSession();
        }
        if (adpfSession == null || !DisplayLink.LOADED) return;
        long frames = DisplayLink.frames();
        if (frames != adpfLastFrames) {
            adpfLastFrames = frames;
            if (adpfLastFrameNs > 0) {
                long dt = frameTimeNanos - adpfLastFrameNs;
                if (dt >= 500_000L && dt <= 50_000_000L) {
                    try { adpfSession.reportActualWorkDuration(dt); } catch (RuntimeException ignored) { }
                }
            }
            adpfLastFrameNs = frameTimeNanos;
        } else {
            adpfLastFrameNs = 0;
        }
    }

    private void vibrateBrief(long ms) {
        Vibrator v = getSystemService(Vibrator.class);
        if (v != null && v.hasVibrator())
            v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
    }

    private void showGestureToast(int resId) {
        if (gestureToast != null) gestureToast.cancel();
        gestureToast = Toast.makeText(this, resId, Toast.LENGTH_SHORT);
        gestureToast.show();
    }

    private void toggleGestureLock() {
        if (!isGestureLockEnabled(this) || !hasSecureSettingsPermission(this)) return;
        manuallyUnlocked = !manuallyUnlocked;
        if (manuallyUnlocked) {
            releaseGestureLock();
            vibrateBrief(35);
            showGestureToast(R.string.gesture_unlocked_toast);
        } else {
            applyGestureLock();
            vibrateBrief(25);
            showGestureToast(R.string.gesture_locked_toast);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Setup.needed(this)) {  // a device not set up yet: the guide first
            startActivity(new android.content.Intent(this, SetupActivity.class));
            finish();
            return;
        }
        BatteryLink.start(this);  // the phone's battery, for the iOS running here
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // The whole screen, under the system bars (hidden, onWindowFocusChanged) and around
        // a camera cutout, as the phone's own panel goes around its.
        WindowManager.LayoutParams attrs = getWindow().getAttributes();
        attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        getWindow().setAttributes(attrs);
        if (android.os.Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);

        panel = new PanelView(this);
        link = new PanelLink(panel);
        panel.setLink(link);
        homeReady = new HomeReady(this, panel);
        setContentView(panel);
        if (android.os.Build.VERSION.SDK_INT >= 34) followBackGestures();
        else if (android.os.Build.VERSION.SDK_INT >= 33) takeBack();
        if (savedInstanceState == null) Installer.handle(this, getIntent());  // IPA files (InstallActivity)
        UpdateCheck.onLaunch(this);  // a newer release on GitHub: offered in a dialog

        // Fail-safe: always restore Android system gestures on screen off or uncaught crash.
        IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(screenOffReceiver, filter);
        screenOffRegistered = true;
        final Thread.UncaughtExceptionHandler prevHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, ex) -> {
            releaseGestureLock();
            if (prevHandler != null) prevHandler.uncaughtException(t, ex);
        });
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        Installer.handle(this, intent);
    }

    /** A back with no gesture to follow: nothing on iOS; with no iOS on the panel, out of the app. */
    private void backWithoutGesture() {
        if (!panel.showsIos()) moveTaskToBack(true);
    }

    /**
     * Android's back gesture from the left edge is iOS's, as it happens: the system tells how
     * the finger moves from the moment it takes the gesture, and the panel's finger moves with
     * it (PanelView.backStart). One from the right edge (iOS has none there) and a back with
     * no gesture (the button, which gets onBackInvoked alone) are backWithoutGesture: nothing,
     * or with no iOS on the panel, out of the app.
     */
    @android.annotation.TargetApi(34)
    private void followBackGestures() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                new OnBackAnimationCallback() {
                    private boolean following;  // a gesture under way, which iOS takes

                    @Override
                    public void onBackStarted(BackEvent e) {
                        // iOS has no back from the right edge: that one ends in backWithoutGesture.
                        following = e.getSwipeEdge() != BackEvent.EDGE_RIGHT && panel.backStart(e.getTouchX(), e.getTouchY());
                    }

                    @Override
                    public void onBackProgressed(BackEvent e) {
                        if (following) panel.backMove(e.getTouchX(), e.getTouchY());
                    }

                    @Override
                    public void onBackCancelled() {
                        if (following) panel.backEnd(false);
                        following = false;
                    }

                    @Override
                    public void onBackInvoked() {
                        boolean wasFollowing = following;
                        following = false;
                        if (wasFollowing) panel.backEnd(true);
                        else backWithoutGesture();
                    }
                });
    }

    /** Android 13: back is a callback, with nothing of the gesture before its end. */
    @android.annotation.TargetApi(33)
    private void takeBack() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                this::backWithoutGesture);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        // Before Android 13 back is a key (from 13 on, onCreate's callback has it), with nothing
        // of the gesture before its end.
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP && !e.isCanceled()) backWithoutGesture();
            return true;
        }
        int code = e.getKeyCode();
        int usage;
        switch (code) {
            case KeyEvent.KEYCODE_VOLUME_UP: usage = PanelLink.USAGE_VOLUME_UP; break;
            case KeyEvent.KEYCODE_VOLUME_DOWN: usage = PanelLink.USAGE_VOLUME_DOWN; break;
            default: return super.dispatchKeyEvent(e);
        }
        int action = e.getAction();
        if (action == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
            long now = SystemClock.uptimeMillis();
            if (code == lastVolKeyCode && now - lastVolTapMs <= VOL_TRIPLE_GAP_MS) {
                ++volTapCount;
            } else {
                lastVolKeyCode = code;
                volTapCount = 1;
            }
            lastVolTapMs = now;
            if (volTapCount >= 3 && isGestureLockEnabled(this) && hasSecureSettingsPermission(this)) {
                volTapCount = 0;
                swallowVolUpCode = code;
                toggleGestureLock();
                return true;
            }
            link.key(usage, true);
        } else if (action == KeyEvent.ACTION_UP) {
            if (swallowVolUpCode == code) {
                swallowVolUpCode = 0;
                return true;
            }
            link.key(usage, false);
        }
        return true;
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus) {
            releaseGestureLock();
            return;
        }
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) {
            c.hide(WindowInsets.Type.systemBars());
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
        applyGestureLock();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (hasWindowFocus()) applyGestureLock();
        startAdpf();
    }

    @Override
    protected void onPause() {
        releaseGestureLock();
        stopAdpf();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        releaseGestureLock();
        if (screenOffRegistered) {
            unregisterReceiver(screenOffReceiver);
            screenOffRegistered = false;
        }
        super.onDestroy();
    }

    @Override
    protected void onStart() {
        super.onStart();
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {  // (it looks for a running system over the network first)
            boolean first = Setup.firstBoot(app);  // before the boot: it makes what tells
            Kernel.State state = Kernel.boot(app);
            homeReady.start();  // after the boot: a new one has removed what the last said
            if (state == Kernel.State.FAILED)
                panel.setStatus(app.getString(R.string.status_failed), app.getString(R.string.status_failed_detail));
            else if (first)
                panel.setStatus(app.getString(R.string.status_first_boot), app.getString(R.string.status_first_boot_detail));
        }, "boot").start();
        link.start();
        sound = new AudioLink();
        sound.start();
    }

    @Override
    protected void onStop() {
        releaseGestureLock();
        manuallyUnlocked = false;
        sound.stop();
        link.stop();
        homeReady.stop();
        link = new PanelLink(panel);
        panel.setLink(link);
        super.onStop();
    }
}
