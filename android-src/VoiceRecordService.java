package dev.memoryai.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;

/**
 * 第 1 步：只负责录音 → 存临时文件 → 写 SharedPreferences。
 * 不上传、不回调 WebView、不入库。
 */
public class VoiceRecordService extends Service {
    private static final String TAG = "VoiceRecordService";
    private static final String CHANNEL_ID = "voicerecord";
    private static final int NOTIFICATION_ID = 1002;

    private static final int SAMPLE_RATE = 16000;
    private static final int BUFFER_SIZE = 1280;
    private static final int MAX_RECORD_MS = 20000;   // 硬上限 20 秒
    private static final int SILENCE_MS = 1200;       // 连续静音 1.2 秒自动停
    private static final int SILENCE_THRESHOLD = 500; // 16bit PCM 振幅阈值（约 -36dBFS）

    public static final String PREFS = "voice_rec";
    public static final String KEY_PATH = "last_path";
    public static final String KEY_LEN = "last_len";
    public static final String KEY_TIME = "last_time";
    public static final String KEY_ERR = "last_err";

    private volatile boolean running = false;
    private Thread recordThread;
    private AudioRecord audioRecord;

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
            Log.e(TAG, "前台服务启动失败: " + t.getMessage(), t);
            stopSelf();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (running) return START_NOT_STICKY;
        running = true;
        recordThread = new Thread(this::recordLoop, "VoiceRecorder");
        recordThread.start();
        return START_NOT_STICKY;
    }

    private void recordLoop() {
        File outFile = new File(getFilesDir(), "voice_rec.pcm");
        FileOutputStream fos = null;
        int totalBytes = 0;
        String err = null;
        try {
            if (outFile.exists()) outFile.delete();

            int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) minBuf = BUFFER_SIZE * 2;

            audioRecord = new AudioRecord(MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, minBuf * 2);
            if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                err = "AudioRecord 初始化失败";
                Log.e(TAG, err);
                return;
            }

            fos = new FileOutputStream(outFile);
            audioRecord.startRecording();
            Log.i(TAG, "开始录音");

            byte[] buffer = new byte[BUFFER_SIZE];
            long startTime = System.currentTimeMillis();
            long lastVoiceTime = startTime;
            boolean hasVoice = false;

            while (running) {
                int n = audioRecord.read(buffer, 0, BUFFER_SIZE);
                if (n <= 0) continue;

                long now = System.currentTimeMillis();
                if (isVoice(buffer, n)) {
                    hasVoice = true;
                    lastVoiceTime = now;
                }
                fos.write(buffer, 0, n);
                totalBytes += n;

                if (now - startTime >= MAX_RECORD_MS) {
                    Log.i(TAG, "达到硬上限 " + MAX_RECORD_MS + "ms，停止");
                    break;
                }
                if (hasVoice && now - lastVoiceTime >= SILENCE_MS) {
                    Log.i(TAG, "静音 " + SILENCE_MS + "ms，自动停止");
                    break;
                }
            }
        } catch (Throwable t) {
            err = t.getClass().getSimpleName() + " " + t.getMessage();
            Log.e(TAG, "录音异常: " + err, t);
        } finally {
            releaseAudio();
            if (fos != null) {
                try { fos.flush(); fos.close(); } catch (Throwable t) {}
            }
            if (err == null && totalBytes == 0) err = "未录到音频";
            saveResult(outFile, totalBytes, err);
            running = false;
            stopSelf();
        }
    }

    private boolean isVoice(byte[] buf, int len) {
        for (int i = 0; i + 1 < len; i += 2) {
            int sample = (short) ((buf[i] & 0xFF) | (buf[i + 1] << 8));
            if (Math.abs(sample) > SILENCE_THRESHOLD) return true;
        }
        return false;
    }

    private void saveResult(File file, int len, String err) {
        try {
            SharedPreferences sp = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            SharedPreferences.Editor e = sp.edit();
            e.putString(KEY_PATH, len > 0 ? file.getAbsolutePath() : "");
            e.putInt(KEY_LEN, len);
            e.putLong(KEY_TIME, System.currentTimeMillis());
            e.putString(KEY_ERR, err == null ? "" : err);
            e.apply();
            Log.i(TAG, "录音结束 bytes=" + len + " err=" + err);
        } catch (Throwable t) {
            Log.e(TAG, "saveResult 失败: " + t.getMessage());
        }
    }

    private void releaseAudio() {
        if (audioRecord != null) {
            try { audioRecord.stop(); } catch (Throwable t) {}
            try { audioRecord.release(); } catch (Throwable t) {}
            audioRecord = null;
        }
    }

    private Notification buildNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "语音录音", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("记忆助理")
                .setContentText("正在录音...")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .build();
    }

    @Override
    public void onDestroy() {
        running = false;
        releaseAudio();
        if (recordThread != null) {
            try { recordThread.interrupt(); } catch (Throwable t) {}
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
