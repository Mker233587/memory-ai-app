package dev.memoryai.app;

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
    private static final int SAMPLE_RATE = 16000;

    // 唤醒词数组：命中任意一个即唤醒（含同音近似，提高鲁棒性）
    private static final String[] WAKE_WORDS = {
        "你好小智", "你好小志", "你好小致", "你好小知", "你好晓智",
        "你好小芝", "你好小枝", "你好小至",
        "小智小智", "小志小志", "小智同学"
    };

    // 是否显示每次识别的 Toast（调试用，正式可改 false）
    private static final boolean DEBUG_SHOW_TEXT = true;

    public static Runnable onWakeCallback;
    private static final AtomicBoolean pauseRequested = new AtomicBoolean(false);

    private Model model;
    private Recognizer recognizer;
    private AudioRecord audioRecord;
    private Thread listenThread;
    private volatile boolean running = false;

    public static void requestPause() { pauseRequested.set(true); }
    public static void requestResume() { pauseRequested.set(false); }

    private void toast(String msg) {
        try {
            new Handler(Looper.getMainLooper()).post(() -> {
                try { Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_SHORT).show(); } catch (Throwable t) {}
            });
        } catch (Throwable t) {}
    }

    private boolean matchWakeWord(String text) {
        if (text == null || text.isEmpty()) return false;
        for (String w : WAKE_WORDS) {
            if (text.contains(w)) return true;
        }
        return false;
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

    private void listenLoop() {
        try {
            Log.i(TAG, "listenLoop 开始");
            File modelDir = new File(getFilesDir(), "vosk-model-cn");
            if (!modelDir.exists() || modelDir.list() == null || modelDir.list().length == 0) {
                Log.i(TAG, "复制模型到 " + modelDir.getAbsolutePath());
                copyAssets("model-cn", modelDir);
            }
            Log.i(TAG, "模型文件就绪，开始 new Model()");
            model = new Model(modelDir.getAbsolutePath());
            Log.i(TAG, "Model 加载成功");
            recognizer = new Recognizer(model, SAMPLE_RATE);
            Log.i(TAG, "Recognizer 创建成功");

            int bufSize = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);

            while (running) {
                if (pauseRequested.get()) {
                    if (audioRecord != null) {
                        try { audioRecord.stop(); audioRecord.release(); } catch (Throwable t) {}
                        audioRecord = null;
                    }
                    try { Thread.sleep(300); } catch (InterruptedException ie) { break; }
                    continue;
                }

                if (audioRecord == null) {
                    try {
                        audioRecord = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,
                            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT, bufSize * 2);
                        if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                            audioRecord.release(); audioRecord = null;
                            try { Thread.sleep(1000); } catch (InterruptedException ie) { break; }
                            continue;
                        }
                        audioRecord.startRecording();
                        recognizer.reset();
                        Log.i(TAG, "开始监听");
                    } catch (Throwable t) {
                        Log.e(TAG, "AudioRecord 启动失败: " + t.getMessage(), t);
                        try { Thread.sleep(1000); } catch (InterruptedException ie) { break; }
                        continue;
                    }
                }

                byte[] buffer = new byte[4096];
                int n;
                try {
                    n = audioRecord.read(buffer, 0, buffer.length);
                } catch (Throwable t) {
                    Log.e(TAG, "AudioRecord read 失败: " + t.getMessage(), t);
                    try { audioRecord.release(); } catch (Throwable t2) {}
                    audioRecord = null;
                    continue;
                }

                if (n > 0) {
                    boolean isFinal;
                    String result;
                    try {
                        isFinal = recognizer.acceptWaveForm(buffer, n);
                        result = isFinal ? recognizer.getResult() : recognizer.getPartialResult();
                    } catch (Throwable t) {
                        Log.e(TAG, "识别失败: " + t.getMessage(), t);
                        continue;
                    }
                    try {
                        JSONObject json = new JSONObject(result);
                        String text = json.optString("partial", json.optString("text", ""));
                        if (!text.isEmpty()) {
                            Log.i(TAG, "识别到: " + text);
                            if (DEBUG_SHOW_TEXT) toast("听到: " + text);
                            if (matchWakeWord(text)) {
                                Log.i(TAG, "唤醒词命中: " + text);
                                pauseRequested.set(true);
                                if (audioRecord != null) {
                                    try { audioRecord.stop(); audioRecord.release(); } catch (Throwable t) {}
                                    audioRecord = null;
                                }
                                if (onWakeCallback != null) {
                                    final Runnable cb = onWakeCallback;
                                    new Handler(Looper.getMainLooper()).post(cb);
                                }
                            }
                        }
                    } catch (Throwable t) {
                        Log.e(TAG, "解析识别结果失败: " + t.getMessage());
                    }
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "监听失败: " + t.getClass().getSimpleName() + " " + t.getMessage(), t);
            toast("唤醒监听失败：" + t.getClass().getSimpleName() + " " + (t.getMessage() == null ? "" : t.getMessage()));
        } finally {
            try { if (audioRecord != null) { audioRecord.stop(); audioRecord.release(); } } catch (Throwable t) {}
            try { if (recognizer != null) recognizer.close(); } catch (Throwable t) {}
            try { if (model != null) model.close(); } catch (Throwable t) {}
        }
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
        if (audioRecord != null) {
            try { audioRecord.stop(); } catch (Throwable t) {}
        }
        if (listenThread != null) {
            try { listenThread.interrupt(); } catch (Throwable t) {}
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
