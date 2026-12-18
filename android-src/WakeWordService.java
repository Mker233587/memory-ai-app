package com.PLACEHOLDER;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicBoolean;

public class WakeWordService extends Service {
    private static final String TAG = "WakeWordService";
    private static final String CHANNEL_ID = "wakeword";
    private static final int NOTIFICATION_ID = 1001;
    private static final String[] WAKE_WORDS = {"小智", "你好小智", "小智小智", "小志", "小知", "小治", "小至", "小智啊", "你好小志", "你好小知", "小智你好"};
    private static final boolean DEBUG_SHOW_TEXT = true;
    private static final int SAMPLE_RATE = 16000;

    public static Runnable onWakeCallback;
    private static final AtomicBoolean pauseRequested = new AtomicBoolean(false);

    private Model model;
    private Recognizer recognizer;
    private AudioRecord audioRecord;
    private Thread listenThread;
    private volatile boolean running = false;

    public static void requestPause() { pauseRequested.set(true); }
    public static void requestResume() { pauseRequested.set(false); }

    private boolean matchWakeWord(String text) {
        if (text == null || text.isEmpty()) return false;
        for (String w : WAKE_WORDS) {
            if (text.contains(w)) return true;
        }
        return false;
    }

    private void toast(String msg) {
        try {
            new Handler(Looper.getMainLooper()).post(() -> {
                try { Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_SHORT).show(); } catch (Throwable t) {}
            });
        } catch (Throwable t) {}
    }

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            Notification n = buildNotification();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
        } catch (Throwable t) {
            Log.e(TAG, "startForeground 失败: " + t.getMessage(), t);
            toast("前台服务启动失败：" + t.getClass().getSimpleName() + " " + t.getMessage());
            stopSelf();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            if (running) return START_STICKY;
            running = true;
            pauseRequested.set(false);
            listenThread = new Thread(this::listenLoop, "WakeWordListener");
            listenThread.start();
        } catch (Throwable t) {
            Log.e(TAG, "onStartCommand 失败: " + t.getMessage(), t);
            toast("启动监听线程失败：" + t.getMessage());
            stopSelf();
        }
        return START_STICKY;
    }

    private void copyAssets(String assetPath, File targetDir) throws Exception {
        if (!targetDir.exists()) targetDir.mkdirs();
        String[] files = getAssets().list(assetPath);
        if (files == null || files.length == 0) return;
        for (String file : files) {
            String subPath = assetPath + "/" + file;
            File target = new File(targetDir, file);
            String[] subFiles = getAssets().list(subPath);
            if (subFiles != null && subFiles.length > 0) {
                copyAssets(subPath, target);
            } else {
                try (InputStream is = getAssets().open(subPath);
                     FileOutputStream fos = new FileOutputStream(target)) {
                    byte[] buf = new byte[4096];
                    int len;
                    while ((len = is.read(buf)) > 0) fos.write(buf, 0, len);
                }
            }
        }
    }

    private Notification buildNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "唤醒监听", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
        return new Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("记忆助理")
            .setContentText("正在监听唤醒词（你好小智）...")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build();
    }

    @Override
    public void onDestroy() {
        running = false;
        if (listenThread != null) {
            try { listenThread.interrupt(); } catch (Throwable t) {}
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
