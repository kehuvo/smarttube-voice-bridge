private void openSmartTubeHome() {
        try {
            Intent intent = new Intent(Intent.ACTION_MAIN);
            intent.addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
            intent.setComponent(new android.content.ComponentName(
                    SMARTTUBE_PKG,
                    "com.liskovsoft.smartyoutubetv2.tv.ui.main.SplashActivity"));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            startActivity(intent);
            Log.i(TAG, "Launched SmartTube home");
        } catch (Exception e) {
            Log.e(TAG, "Failed to launch SmartTube home", e);
        }
    }
