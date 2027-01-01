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

    private static final Pattern FINAL_SPEECH_PATTERN =
            Pattern.compile("state\\[FINAL_RESULT\\].*recognized_speech:\\s*\"([^\"]+)\"");

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean running = false;
    private Thread logThread;

    private String lastQuery = null;
    private long lastQueryTime = 0L;
    private long lastLaunchTime = 0L;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        Log.i(TAG, "Service connected, starting logcat watcher");
        startWatcher();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        running = false;
        if (logThread != null) {
            logThread.interrupt();
        }
        super.onDestroy();
    }

    private void startWatcher() {
        if (running) return;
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

                while (running && (line = reader.readLine()) != null) {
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
                                Log.i(TAG, "Scheduling SmartTube search: " + cleaned);
                                mainHandler.postDelayed(() -> openSmartTubeSearch(cleaned), 300L);
                            } else {
                                Log.i(TAG, "Scheduling SmartTube home for: " + rawQuery);
                                mainHandler.postDelayed(this::openSmartTubeHome, 1200L);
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
            }
        });
        logThread.setDaemon(true);
        logThread.start();
    }

    private String cleanQuery(String input) {
        String s = input.trim();
        String lower = s.toLowerCase(Locale.ROOT);

        if (lower.equals("youtube")
                || lower.equals("mở youtube")
                || lower.equals("mở ứng dụng youtube")
                || lower.equals("bật youtube")) {
            return "";
        }

        if (lower.endsWith(" trên youtube")) {
            s = s.substring(0, s.length() - " trên youtube".length()).trim();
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
