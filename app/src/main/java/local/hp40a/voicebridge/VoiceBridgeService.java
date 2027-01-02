package local.hp40a.voicebridge;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URLEncoder;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class VoiceBridgeService extends AccessibilityService {
    private static final String TAG = "VoiceBridge";
    private static final String SMARTTUBE_PKG = "org.smarttube.stable";
    private static final String SMARTTUBE_ACTIVITY = "com.liskovsoft.smartyoutubetv2.tv.ui.main.SplashActivity";
    private static final long MAX_AGE_MS = 10000L;
    private static final long RESTART_DELAY_MS = 3000L;

    private static final Pattern FINAL_SPEECH_PATTERN =
            Pattern.compile("state\\[FINAL_RESULT\\].*recognized_speech:\\s*\"([^\"]+)\"");

    private static final String[] HOME_PHRASES = {
            "youtube",
            "mở youtube",
            "bật youtube",
            "vào youtube",
            "xem youtube",
            "mở ứng dụng youtube",
            "mở ứng dụng youtube lên",
            "cho tôi xem youtube"
    };

    private static final String[] STRIP_SUFFIXES = {
            " ở trên youtube",
            " trên youtube",
            " bằng youtube"
    };

    private static final String[] STRIP_PREFIXES = {
            "tìm kiếm ",
            "tìm ",
            "mở bài hát ",
            "mở bài ",
            "phát bài hát ",
            "phát bài ",
            "phát video ",
            "phát nhạc ",
            "phát ",
            "xem video ",
            "xem "
    };

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean destroyed = false;
    private volatile boolean running = false;
    private Thread logThread;

    private volatile String lastQuery = null;
    private volatile long lastQueryTime = 0L;
    private volatile long lastLaunchTime = 0L;

    private volatile long pendingCloseSearchUntil = 0L;
    private volatile long pendingRelaunchHomeUntil = 0L;
    private volatile String pendingSearchQuery = null;
    private volatile long pendingSearchUntil = 0L;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        destroyed = false;
        Log.i(TAG, "Service connected, starting logcat watcher");
        startWatcher();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return;
        }
        CharSequence pkgSeq = event.getPackageName();
        CharSequence clsSeq = event.getClassName();
        if (pkgSeq == null) {
            return;
        }
        String pkg = pkgSeq.toString();
        String cls = clsSeq != null ? clsSeq.toString() : "";
        long now = System.currentTimeMillis();

        // 0. Trường hợp Katniss mở EntityDetailsActivity của TV Launcher thay vì bridge_mod
        if ("com.google.android.tvlauncher".equals(pkg)
                && cls.contains("EntityDetailsActivity")) {
            String q = lastQuery;
            if (q != null && (now - lastQueryTime) <= MAX_AGE_MS && (now - lastLaunchTime) > 1500L) {
                lastQuery = null;
                lastLaunchTime = now;
                String cleaned = cleanQuery(q);
                if (!cleaned.isEmpty()) {
                    Log.i(TAG, "Intercepted EntityDetailsActivity, launching SmartTube search: " + cleaned);
                    mainHandler.postDelayed(() -> openSmartTubeSearch(cleaned), 100L);
                } else {
                    Log.i(TAG, "Intercepted EntityDetailsActivity, launching SmartTube home");
                    mainHandler.postDelayed(this::openSmartTubeHome, 100L);
                }
            }
            return;
        }

        // 3. Nếu sau khi bấm BACK mà bị văng ra ngoài SmartTube (Home box) -> mở lại Trang chủ SmartTube sạch
        if (now <= pendingRelaunchHomeUntil && !SMARTTUBE_PKG.equals(pkg)) {
            pendingRelaunchHomeUntil = 0L;
            Log.i(TAG, "BACK exited SmartTube to " + pkg + ", relaunching SmartTube home");
            mainHandler.postDelayed(this::openSmartTubeHome, 100L);
            return;
        }

        if (!SMARTTUBE_PKG.equals(pkg) || !cls.contains("SearchTagsActivity")) {
            if (SMARTTUBE_PKG.equals(pkg) && cls.contains("BrowseActivity")) {
                pendingRelaunchHomeUntil = 0L;
            }
            return;
        }

        // 1. Nếu là lệnh "Mở YouTube" -> bấm BACK 1 lần và canh nếu văng ra Home box thì mở lại Trang chủ
        if (now <= pendingCloseSearchUntil) {
            pendingCloseSearchUntil = 0L;
            pendingRelaunchHomeUntil = now + 1500L;
            Log.i(TAG, "SearchTagsActivity opened for home command, pressing BACK once");
            mainHandler.postDelayed(() -> performGlobalAction(GLOBAL_ACTION_BACK), 150L);
            return;
        }

        // 2. Nếu là lệnh tìm kiếm -> đợi đúng lúc SearchTagsActivity vừa hiện rồi bắn kết quả
        String query = pendingSearchQuery;
        if (query != null && now <= pendingSearchUntil) {
            pendingSearchQuery = null;
            pendingSearchUntil = 0L;
            Log.i(TAG, "SearchTagsActivity opened, launching search: " + query);
            mainHandler.postDelayed(() -> openSmartTubeSearch(query), 150L);
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        running = false;
        mainHandler.removeCallbacksAndMessages(null);
        if (logThread != null) {
            logThread.interrupt();
        }
        super.onDestroy();
    }

    private void startWatcher() {
        if (destroyed || running) return;
        running = true;

        logThread = new Thread(() -> {
            Process process = null;
            try {
                Runtime.getRuntime().exec(new String[]{"logcat", "-c"}).waitFor();
                process = Runtime.getRuntime().exec(new String[]{
                        "logcat", "-v", "brief",
                        "katniss_interactor_KatnissConversationStateListenerImpl:I",
                        "LauncherBridgeActivity:D",
                        "*:S"
                });

                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(process.getInputStream(), "UTF-8"));
                String line;

                while (!destroyed && running && (line = reader.readLine()) != null) {
                    Matcher m = FINAL_SPEECH_PATTERN.matcher(line);
                    if (m.find()) {
                        String text = m.group(1).trim();
                        if (!text.isEmpty()) {
                            lastQuery = text;
                            lastQueryTime = System.currentTimeMillis();
                            Log.d(TAG, "Captured FINAL query: " + lastQuery);
                        }
                        continue;
                    }

                    if (line.contains("LauncherBridgeActivity")
                            && line.contains("Received intent:")
                            && line.contains("launch=voice")) {
                        long now = System.currentTimeMillis();
                        if (lastQuery != null
                                && (now - lastQueryTime) <= MAX_AGE_MS
                                && (now - lastLaunchTime) > 1500L) {
                            String rawQuery = lastQuery;
                            lastQuery = null;
                            lastLaunchTime = now;

                            String cleaned = cleanQuery(rawQuery);
                            if (!cleaned.isEmpty()) {
                                pendingCloseSearchUntil = 0L;
                                pendingRelaunchHomeUntil = 0L;
                                pendingSearchQuery = cleaned;
                                pendingSearchUntil = now + 6000L;
                                Log.i(TAG, "Armed search on SearchTagsActivity: " + cleaned);
                            } else {
                                pendingSearchQuery = null;
                                pendingSearchUntil = 0L;
                                pendingCloseSearchUntil = now + 6000L;
                                Log.i(TAG, "Armed BACK-to-Home for: " + rawQuery);
                            }
                        }
                    }
                }
            } catch (Exception e) {
                Log.e(TAG, "Watcher error", e);
            } finally {
                if (process != null) {
                    process.destroy();
                }
                running = false;
                if (!destroyed) {
                    Log.w(TAG, "Watcher stopped unexpectedly, restarting in " + RESTART_DELAY_MS + "ms");
                    mainHandler.postDelayed(this::startWatcher, RESTART_DELAY_MS);
                }
            }
        });
        logThread.setDaemon(true);
        logThread.start();
    }

    private String cleanQuery(String input) {
        String s = input.trim().replaceAll("[.,!?]+$", "").trim();
        String lower = s.toLowerCase(Locale.ROOT);

        for (String home : HOME_PHRASES) {
            if (lower.equals(home)) {
                return "";
            }
        }

        for (String suffix : STRIP_SUFFIXES) {
            if (lower.endsWith(suffix)) {
                s = s.substring(0, s.length() - suffix.length()).trim();
                lower = s.toLowerCase(Locale.ROOT);
                break;
            }
        }

        for (String home : HOME_PHRASES) {
            if (lower.equals(home)) {
                return "";
            }
        }

        for (String prefix : STRIP_PREFIXES) {
            if (lower.startsWith(prefix)) {
                String candidate = s.substring(prefix.length()).trim();
                if (!candidate.isEmpty()) {
                    s = candidate;
                }
                break;
            }
        }

        return s;
    }

    private void openSmartTubeSearch(String query) {
        try {
            String encoded = URLEncoder.encode(query, "UTF-8");
            String url = "https://www.youtube.com/results?search_query=" + encoded;
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.setPackage(SMARTTUBE_PKG);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(intent);
            Log.i(TAG, "Launched SmartTube search: " + query);
        } catch (Exception e) {
            Log.e(TAG, "Failed to launch SmartTube search", e);
        }
    }

    private void openSmartTubeHome() {
        try {
            Intent intent = new Intent(Intent.ACTION_MAIN);
            intent.addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
            intent.setComponent(new ComponentName(SMARTTUBE_PKG, SMARTTUBE_ACTIVITY));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            startActivity(intent);
            Log.i(TAG, "Launched SmartTube home");
        } catch (Exception e) {
            Log.e(TAG, "Failed to launch SmartTube home", e);
        }
    }
}
