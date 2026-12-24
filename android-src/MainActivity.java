package dev.memoryai.app;

import android.Manifest;
import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;
import androidx.core.content.FileProvider;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.webkit.JavascriptInterface;
import com.getcapacitor.BridgeActivity;
import com.tencent.bugly.crashreport.CrashReport;
import org.json.JSONObject;
import java.util.Locale;

public class MainActivity extends BridgeActivity {
    private static MainActivity instance;
    private static final String PREFS = "voice_rec";
    private static final String UPDATE_CHANNEL_ID = "app_update";
    private static final String DOWNLOAD_CHANNEL_ID = "app_download";
    private static final int UPDATE_NOTIFICATION_ID = 2001;
    private static final int DOWNLOAD_NOTIFICATION_ID = 2003;
    private static final int INSTALL_NOTIFICATION_ID = 2005;
    private static volatile boolean updateNoticeShown = false;
    private static volatile boolean downloadCanceled = false;
    private static final String KEY_USER_TOKEN = "web_token";
    private static final String KEY_WAKE_ENABLED = "wake_enabled";

    public static void notifyNativeDialog(String asr, String reply) {
        MainActivity a = instance;
        if (a == null) return;
        a.runOnUiThread(() -> {
            try {
                if (a.getBridge() == null || a.getBridge().getWebView() == null) return;
                String js = "window.__onNativeDialog && window.__onNativeDialog(" +
                        JSONObject.quote(asr) + "," + JSONObject.quote(reply) + ")";
                a.getBridge().getWebView().evaluateJavascript(js, null);
            } catch (Throwable t) {}
        });
    }

    public static void notifyAuthExpired() {
        MainActivity a = instance;
        if (a == null) return;
        a.runOnUiThread(() -> {
            try {
                if (a.getBridge() == null || a.getBridge().getWebView() == null) return;
                a.getBridge().getWebView().evaluateJavascript(
                        "window.__onAuthExpired && window.__onAuthExpired()", null);
            } catch (Throwable t) {}
        });
    }

    private TextToSpeech tts;
    private static final int REQ_RECORD_AUDIO = 200;
    private static final int REQ_NOTIFICATIONS = 100;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        instance = this;
        CrashReport.initCrashReport(getApplicationContext(), AiKitConfig.BUGLY_APPID, false);

        tts = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                tts.setLanguage(Locale.SIMPLIFIED_CHINESE);
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String id) {}
                    @Override public void onDone(String id) {
                        runOnUiThread(() -> getBridge().getWebView().evaluateJavascript("window.__onTtsDone && window.__onTtsDone()", null));
                    }
                    @Override public void onError(String id) {
                        runOnUiThread(() -> getBridge().getWebView().evaluateJavascript("window.__onTtsDone && window.__onTtsDone()", null));
                    }
                });
            }
        });
        getBridge().getWebView().addJavascriptInterface(new TtsBridge(), "AndroidTTS");
        getBridge().getWebView().addJavascriptInterface(new WakeBridge(), "AndroidWake");
        getBridge().getWebView().addJavascriptInterface(new UpdateBridge(), "AndroidUpdate");
        createUpdateChannel();
        checkUpdateOnStart();
    }
    @Override
    public void onResume() {
        super.onResume();
        try {
            SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
            boolean hasNew = sp.getBoolean(VoiceAssistantService.KEY_HAS_NEW, false);
            if (hasNew) {
                String asr = sp.getString(VoiceAssistantService.KEY_PENDING_TEXT, "");
                String reply = sp.getString(VoiceAssistantService.KEY_PENDING_REPLY, "");
                sp.edit().putBoolean(VoiceAssistantService.KEY_HAS_NEW, false).apply();
                if (getBridge() != null && getBridge().getWebView() != null) {
                    String js = "window.__onNativeDialog && window.__onNativeDialog(" +
                            JSONObject.quote(asr) + "," + JSONObject.quote(reply) + ")";
                    getBridge().getWebView().evaluateJavascript(js, null);
                }
            }
        } catch (Throwable t) {}
        handleUpdateIntent(getIntent());
    }

    private void handleUpdateIntent(Intent intent) {
        if (intent == null) return;
        boolean openUpdate = intent.getBooleanExtra("open_update_dialog", false);
        if (!openUpdate) return;
        intent.removeExtra("open_update_dialog");
        runOnUiThread(() -> {
            try {
                if (getBridge() == null || getBridge().getWebView() == null) return;
                getBridge().getWebView().evaluateJavascript(
                        "window.__onOpenUpdateDialog && window.__onOpenUpdateDialog()", null);
            } catch (Throwable t) {}
        });
    }

    private void startWakeService() {
        try {
            SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
            sp.edit().putBoolean(KEY_WAKE_ENABLED, true).apply();
            Intent intent = new Intent(this, VoiceAssistantService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent);
            } else {
                startService(intent);
            }
        } catch (Throwable t) {
            android.util.Log.e("MainActivity", "启动唤醒服务失败: " + t.getMessage(), t);
            runOnUiThread(() -> {
                String msg = (t.getClass().getSimpleName() + " " + (t.getMessage() == null ? "" : t.getMessage())).replace("'", "");
                getBridge().getWebView().evaluateJavascript("window.__onWakeStartError && window.__onWakeStartError('" + msg + "')", null);
            });
        }
    }

    private void stopWakeService() {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        sp.edit().putBoolean(KEY_WAKE_ENABLED, false).apply();
        try { stopService(new Intent(this, VoiceAssistantService.class)); } catch (Throwable t) {}
    }

    private boolean isWakeServiceRunning() {
        ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
        if (am == null) return false;
        for (ActivityManager.RunningServiceInfo info : am.getRunningServices(Integer.MAX_VALUE)) {
            if (VoiceAssistantService.class.getName().equals(info.service.getClassName())) return true;
        }
        return false;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && "cancel_download".equals(intent.getAction())) {
            downloadCanceled = true;
            cancelDownloadNotification();
            return;
        }
        handleUpdateIntent(intent);
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        if (tts != null) {
            tts.stop();
            tts.shutdown();
            tts = null;
        }
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RECORD_AUDIO && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startWakeService();
        }
    }

    class TtsBridge {
        @JavascriptInterface
        public void speak(String text) {
            runOnUiThread(() -> {
                if (tts != null) tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "u" + System.currentTimeMillis());
            });
        }
        @JavascriptInterface
        public void stop() {
            if (tts != null) tts.stop();
        }
    }

    class WakeBridge {
        @JavascriptInterface
        public void start() {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO);
                return;
            }
            if (Build.VERSION.SDK_INT >= 33) {
                if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
                }
            }
            startWakeService();
        }
        @JavascriptInterface
        public void stop() {
            stopWakeService();
        }
        @JavascriptInterface
        public void setToken(String t) {
            try {
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_USER_TOKEN, t).apply();
            } catch (Throwable ex) {}
        }
    }

    private void createUpdateChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(UPDATE_CHANNEL_ID, "应用更新", NotificationManager.IMPORTANCE_HIGH);
            nm.createNotificationChannel(ch);
            NotificationChannel dl = new NotificationChannel(DOWNLOAD_CHANNEL_ID, "下载进度", NotificationManager.IMPORTANCE_LOW);
            dl.setShowBadge(false);
            nm.createNotificationChannel(dl);
        }
    }

    private int getCurrentVersionCode() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? (int) pi.getLongVersionCode() : pi.versionCode;
        } catch (Throwable t) {
            return 0;
        }
    }

    private JSONObject checkLatestApk() {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(AiKitConfig.API_BASE + "/api/apk/list");
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(12000);
            int code = conn.getResponseCode();
            if (code != 200) return null;
            InputStream is = conn.getInputStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = is.read(b)) > 0) bos.write(b, 0, n);
            is.close();
            JSONObject d = new JSONObject(new String(bos.toByteArray(), "UTF-8"));
            JSONArray apks = d.optJSONArray("apks");
            if (apks == null || apks.length() == 0) return null;
            JSONObject latest = apks.getJSONObject(0);
            String tag = latest.optString("release_tag", "");
            int latestCode = 0;
            try {
                latestCode = Integer.parseInt(tag.replace("build-", "").trim());
            } catch (Throwable t) {}
            JSONObject out = new JSONObject();
            out.put("hasUpdate", latestCode > getCurrentVersionCode());
            out.put("latestCode", latestCode);
            out.put("tag", tag);
            out.put("downloadUrl", AiKitConfig.API_BASE + latest.optString("download_url", ""));
            out.put("assetName", latest.optString("asset_name", "app-debug.apk"));
            return out;
        } catch (Throwable t) {
            Log.w("MainActivity", "checkLatestApk 失败: " + t.getMessage());
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void checkUpdateOnStart() {
        new Thread(() -> {
            JSONObject info = checkLatestApk();
            if (info != null && info.optBoolean("hasUpdate", false)) {
                showUpdateNotification(info.optInt("latestCode", 0), info.optString("tag", ""));
            }
        }, "UpdateCheck").start();
    }

    private void showUpdateNotification(int latestCode, String tag) {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return;
            }
            Intent i = new Intent(this, MainActivity.class);
            i.putExtra("open_update_dialog", true);
            i.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getActivity(this, 2002, i, flags);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, UPDATE_CHANNEL_ID)
                    : new Notification.Builder(this);
            b.setContentTitle("发现新版本")
                    .setContentText("新版本 " + tag + " 已发布，点击更新")
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentIntent(pi)
                    .setAutoCancel(true);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.notify(UPDATE_NOTIFICATION_ID, b.build());
        } catch (Throwable t) {}
    }

    private void downloadAndInstall(String urlStr, String fileName) {
        downloadCanceled = false;
        new Thread(() -> {
            HttpURLConnection conn = null;
            File out = null;
            try {
                Log.i("MainActivity", "downloadAndInstall start url=" + urlStr + " name=" + fileName);
                URL url = new URL(urlStr);
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(120000);
                conn.setInstanceFollowRedirects(true);
                int code = conn.getResponseCode();
                if (code != 200) {
                    Log.w("MainActivity", "下载失败 HTTP " + code);
                    cancelDownloadNotification();
                    return;
                }
                int total = conn.getContentLength();
                File baseDir = getExternalFilesDir(null);
                if (baseDir == null) baseDir = getCacheDir();
                File dir = new File(baseDir, "apk");
                if (!dir.exists()) dir.mkdirs();
                File[] oldFiles = dir.listFiles();
                if (oldFiles != null) {
                    for (File f : oldFiles) f.delete();
                }
                out = new File(dir, fileName);
                InputStream is = conn.getInputStream();
                FileOutputStream fos = new FileOutputStream(out);
                byte[] buf = new byte[8192];
                int n;
                long downloaded = 0;
                long lastNotify = 0;
                while ((n = is.read(buf)) > 0) {
                    if (downloadCanceled) {
                        fos.close();
                        is.close();
                        out.delete();
                        cancelDownloadNotification();
                        return;
                    }
                    fos.write(buf, 0, n);
                    downloaded += n;
                    long now = System.currentTimeMillis();
                    if (now - lastNotify > 800) {
                        lastNotify = now;
                        int pct = total > 0 ? (int) (downloaded * 100 / total) : -1;
                        showDownloadProgressNotification(pct, total, fileName);
                    }
                }
                fos.flush(); fos.close(); is.close();

                cancelDownloadNotification();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !getPackageManager().canRequestPackageInstalls()) {
                    Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName()));
                    settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(settings);
                    return;
                }
                showInstallNotification(out, fileName);
            } catch (Throwable t) {
                Log.e("MainActivity", "下载安装失败: " + t.getClass().getSimpleName() + " " + t.getMessage(), t);
                cancelDownloadNotification();
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "ApkDownload").start();
    }

    private void showDownloadProgressNotification(int pct, int total, String fileName) {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm == null) return;
            Intent cancel = new Intent(this, MainActivity.class);
            cancel.setAction("cancel_download");
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent cancelPi = PendingIntent.getActivity(this, 2004, cancel, flags);

            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, DOWNLOAD_CHANNEL_ID)
                    : new Notification.Builder(this);
            b.setContentTitle("正在下载 " + fileName)
                    .setContentText(pct >= 0 ? ("下载中 " + pct + "%") : "下载中...")
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setAutoCancel(false)
                    .setOnlyAlertOnce(true)
                    .setOngoing(true)
                    .addAction(new Notification.Action.Builder(null, "取消", cancelPi).build());
            if (pct >= 0) b.setProgress(100, pct, false);
            else b.setProgress(0, 0, true);
            nm.notify(DOWNLOAD_NOTIFICATION_ID, b.build());
        } catch (Throwable t) {}
    }

    private void cancelDownloadNotification() {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.cancel(DOWNLOAD_NOTIFICATION_ID);
        } catch (Throwable t) {}
    }

    private void showInstallNotification(File apkFile, String fileName) {
        try {
            Uri uri;
            try {
                uri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", apkFile);
            } catch (Throwable fe) {
                Log.e("MainActivity", "FileProvider 失败: " + fe.getMessage(), fe);
                uri = Uri.fromFile(apkFile);
            }
            Intent install = new Intent(Intent.ACTION_VIEW);
            install.setDataAndType(uri, "application/vnd.android.package-archive");
            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getActivity(this, 2006, install, flags);

            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, UPDATE_CHANNEL_ID)
                    : new Notification.Builder(this);
            b.setContentTitle("下载完成")
                    .setContentText("点击安装 " + fileName)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentIntent(pi)
                    .setAutoCancel(true);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.notify(INSTALL_NOTIFICATION_ID, b.build());
        } catch (Throwable t) {}
    }

    class UpdateBridge {
        @JavascriptInterface
        public int getVersionCode() {
            return getCurrentVersionCode();
        }

        @JavascriptInterface
        public String checkUpdate() {
            JSONObject info = checkLatestApk();
            if (info == null) return "{\"error\":\"检查失败\"}";
            try {
                if (info.optBoolean("hasUpdate", false)) {
                    showUpdateNotification(info.optInt("latestCode", 0), info.optString("tag", ""));
                }
            } catch (Throwable t) {}
            return info.toString();
        }

        @JavascriptInterface
        public String downloadAndInstall(String url, String fileName) {
            try {
                MainActivity.this.downloadAndInstall(url, fileName);
                return "ok";
            } catch (Throwable t) {
                Log.e("MainActivity", "UpdateBridge.downloadAndInstall 异常: " + t.getClass().getSimpleName() + " " + t.getMessage(), t);
                return "error: " + t.getClass().getSimpleName() + " " + (t.getMessage() == null ? "" : t.getMessage());
            }
        }
    }
}
