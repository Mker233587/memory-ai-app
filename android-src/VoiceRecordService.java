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
import android.speech.tts.TextToSpeech;
import android.util.Log;
import android.speech.tts.UtteranceProgressListener;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;

public class VoiceRecordService extends Service {
    private static final String TAG = "VoiceRecordService";
    private static final String CHANNEL_ID = "voicerecord";
    private static final int NOTIFICATION_ID = 1002;

    private static final int SAMPLE_RATE = 16000;
    private static final int BUFFER_SIZE = 1280;
    private static final int MAX_RECORD_MS = 20000;
    private static final int SILENCE_MS = 1200;
    private static final int SILENCE_THRESHOLD = 500;

    public static final String PREFS = "voice_rec";
    public static final String KEY_PATH = "last_path";
    public static final String KEY_LEN = "last_len";
    public static final String KEY_TIME = "last_time";
    public static final String KEY_PENDING_TEXT = "pending_asr_text";
    public static final String KEY_PENDING_REPLY = "pending_ai_reply";
    public static final String KEY_HAS_NEW = "has_new_message";

    private volatile boolean running = false;
    private Thread recordThread;
    private AudioRecord audioRecord;
    private TextToSpeech tts;
    private volatile boolean ttsReady = false;
    private final Object ttsDoneLock = new Object();
    private volatile boolean ttsDone = false;
    private volatile String ttsLastUtteranceId = null;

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
        tts = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                tts.setLanguage(Locale.SIMPLIFIED_CHINESE);
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String utteranceId) {}
                    @Override public void onDone(String utteranceId) {
                        if (utteranceId != null && utteranceId.equals(ttsLastUtteranceId)) {
                            synchronized (ttsDoneLock) {
                                ttsDone = true;
                                ttsDoneLock.notifyAll();
                            }
                        }
                    }
                    @Override public void onError(String utteranceId) {
                        if (utteranceId != null && utteranceId.equals(ttsLastUtteranceId)) {
                            synchronized (ttsDoneLock) {
                                ttsDone = true;
                                ttsDoneLock.notifyAll();
                            }
                        }
                    }
                    @Override public void onError(String utteranceId, int errorCode) {
                        if (utteranceId != null && utteranceId.equals(ttsLastUtteranceId)) {
                            synchronized (ttsDoneLock) {
                                ttsDone = true;
                                ttsDoneLock.notifyAll();
                            }
                        }
                    }
                });
                ttsReady = true;
            }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (running) return START_NOT_STICKY;
        running = true;
        recordThread = new Thread(this::fullFlow, "VoiceRecorderFlow");
        recordThread.start();
        return START_NOT_STICKY;
    }

    private void fullFlow() {
    private void speakNativeAndWait(String text, long timeoutMs) {
        for (int i = 0; i < 50 && !ttsReady; i++) {
            try { Thread.sleep(100); } catch (InterruptedException e) { break; }
        }
        if (tts == null || !ttsReady) {
            Log.w(TAG, "TTS 未就绪，跳过播报: " + text);
            return;
        }
        String utteranceId = "native_" + System.currentTimeMillis();
        ttsLastUtteranceId = utteranceId;
        synchronized (ttsDoneLock) {
            ttsDone = false;
        }
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId);
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (ttsDoneLock) {
            while (!ttsDone) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    Log.w(TAG, "TTS 等待超时: " + text);
                    break;
                }
                try { ttsDoneLock.wait(left); } catch (InterruptedException e) { break; }
            }
        }
    }
        
        try {
            speakNativeAndWait("我在", 10000);

            File pcm = recordToPcm();
            if (pcm == null || pcm.length() == 0) {
                Log.w(TAG, "没录到音频");
                return;
            }

            File wav = pcmToWav(pcm);
            String asrText = uploadAsr(wav);
            Log.i(TAG, "ASR 结果: " + asrText);
            if (asrText == null || asrText.trim().isEmpty()) return;

            String reply = callChat(asrText);
            Log.i(TAG, "AI 回复: " + reply);
            if (reply == null) return;

            savePending(asrText, reply);
            speakNativeAndWait(reply, 60000);
        } catch (Throwable t) {
            Log.e(TAG, "全流程异常: " + t.getMessage(), t);
        } finally {
            running = false;
            try {
                Intent wake = new Intent(this, WakeWordService.class);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(wake);
                } else {
                    startService(wake);
                }
                Log.i(TAG, "已重新启动 WakeWordService");
            } catch (Throwable t) {
                Log.e(TAG, "重启 WakeWordService 失败: " + t.getMessage(), t);
            }
            stopSelf();
        }
    }

    private File recordToPcm() {
        File outFile = new File(getFilesDir(), "voice_rec.pcm");
        FileOutputStream fos = null;
        int totalBytes = 0;
        try {
            if (outFile.exists()) outFile.delete();
            int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) minBuf = BUFFER_SIZE * 2;
            audioRecord = new AudioRecord(MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, minBuf * 2);
            if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord 初始化失败");
                return null;
            }
            fos = new FileOutputStream(outFile);
            audioRecord.startRecording();
            byte[] buffer = new byte[BUFFER_SIZE];
            long startTime = System.currentTimeMillis();
            long lastVoiceTime = startTime;
            boolean hasVoice = false;
            while (running) {
                int n = audioRecord.read(buffer, 0, BUFFER_SIZE);
                if (n <= 0) continue;
                long now = System.currentTimeMillis();
                if (isVoice(buffer, n)) { hasVoice = true; lastVoiceTime = now; }
                fos.write(buffer, 0, n);
                totalBytes += n;
                if (now - startTime >= MAX_RECORD_MS) break;
                if (hasVoice && now - lastVoiceTime >= SILENCE_MS) break;
            }
        } catch (Throwable t) {
            Log.e(TAG, "录音异常: " + t.getMessage(), t);
        } finally {
            releaseAudio();
            if (fos != null) { try { fos.flush(); fos.close(); } catch (Throwable t) {} }
            SharedPreferences sp = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            sp.edit().putString(KEY_PATH, outFile.getAbsolutePath()).putInt(KEY_LEN, totalBytes)
                    .putLong(KEY_TIME, System.currentTimeMillis()).apply();
        }
        return totalBytes > 0 ? outFile : null;
    }

    private File pcmToWav(File pcmFile) throws Exception {
        long pcmLen = pcmFile.length();
        File wavFile = new File(getFilesDir(), "voice_rec.wav");
        FileInputStream fis = new FileInputStream(pcmFile);
        FileOutputStream fos = new FileOutputStream(wavFile);
        byte[] header = buildWavHeader((int) pcmLen, SAMPLE_RATE, 1, 16);
        fos.write(header);
        byte[] buf = new byte[4096];
        int n;
        while ((n = fis.read(buf)) > 0) fos.write(buf, 0, n);
        fis.close();
        fos.flush();
        fos.close();
        return wavFile;
    }

    private byte[] buildWavHeader(int dataLen, int sampleRate, int channels, int bitsPerSample) {
        int byteRate = sampleRate * channels * bitsPerSample / 8;
        int blockAlign = channels * bitsPerSample / 8;
        int chunkSize = 36 + dataLen;
        ByteBuffer b = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes());
        b.putInt(chunkSize);
        b.put("WAVE".getBytes());
        b.put("fmt ".getBytes());
        b.putInt(16);
        b.putShort((short) 1);
        b.putShort((short) channels);
        b.putInt(sampleRate);
        b.putInt(byteRate);
        b.putShort((short) blockAlign);
        b.putShort((short) bitsPerSample);
        b.put("data".getBytes());
        b.putInt(dataLen);
        return b.array();
    }

    private boolean isVoice(byte[] buf, int len) {
        for (int i = 0; i + 1 < len; i += 2) {
            int sample = (short) ((buf[i] & 0xFF) | (buf[i + 1] << 8));
            if (Math.abs(sample) > SILENCE_THRESHOLD) return true;
        }
        return false;
    }

    private String uploadAsr(File wavFile) throws Exception {
        String boundary = "----VoiceRecBoundary" + UUID.randomUUID();
        URL url = new URL(AiKitConfig.API_BASE + "/api/asr");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setDoOutput(true);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Authorization", "Bearer " + AiKitConfig.DEBUG_TOKEN);
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);

        DataOutputStream dos = new DataOutputStream(conn.getOutputStream());
        dos.writeBytes("--" + boundary + "\r\n");
        dos.writeBytes("Content-Disposition: form-data; name=\"audio\"; filename=\"voice.wav\"\r\n");
        dos.writeBytes("Content-Type: audio/wav\r\n\r\n");
        FileInputStream fis = new FileInputStream(wavFile);
        byte[] buf = new byte[4096];
        int n;
        while ((n = fis.read(buf)) > 0) dos.write(buf, 0, n);
        fis.close();
        dos.writeBytes("\r\n--" + boundary + "--\r\n");
        dos.flush(); dos.close();

        int code = conn.getResponseCode();
        InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String resp = new String(readAll(is), StandardCharsets.UTF_8);
        Log.i(TAG, "ASR HTTP " + code + " resp=" + resp);
        if (code != 200) return null;
        JSONObject j = new JSONObject(resp);
        return j.optString("text", "").trim();
    }

    private String callChat(String message) throws Exception {
        URL url = new URL(AiKitConfig.API_BASE + "/chat");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setDoOutput(true);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Authorization", "Bearer " + AiKitConfig.DEBUG_TOKEN);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(60000);

        JSONObject body = new JSONObject();
        body.put("message", message);
        body.put("sessionId", "native_" + System.currentTimeMillis());
        OutputStream os = conn.getOutputStream();
        os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        os.flush(); os.close();

        int code = conn.getResponseCode();
        InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String resp = new String(readAll(is), StandardCharsets.UTF_8);
        Log.i(TAG, "CHAT HTTP " + code + " resp=" + resp);
        if (code != 200) return null;
        JSONObject j = new JSONObject(resp);
        return j.optString("reply", "").trim();
    }

    private byte[] readAll(InputStream is) throws Exception {
        if (is == null) return new byte[0];
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] b = new byte[4096];
        int n;
        while ((n = is.read(b)) > 0) bos.write(b, 0, n);
        return bos.toByteArray();
    }

    private void speakNative(String text) {
        for (int i = 0; i < 50 && !ttsReady; i++) {
            try { Thread.sleep(100); } catch (InterruptedException e) { break; }
        }
        if (tts != null && ttsReady) {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "native_" + System.currentTimeMillis());
        }
    }

    private void savePending(String asrText, String reply) {
        SharedPreferences sp = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        sp.edit()
                .putString(KEY_PENDING_TEXT, asrText)
                .putString(KEY_PENDING_REPLY, reply)
                .putBoolean(KEY_HAS_NEW, true)
                .apply();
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
                .setContentText("正在处理语音...")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .build();
    }

    @Override
    public void onDestroy() {
        running = false;
        releaseAudio();
        if (tts != null) { try { tts.stop(); tts.shutdown(); } catch (Throwable t) {} tts = null; }
        if (recordThread != null) { try { recordThread.interrupt(); } catch (Throwable t) {} }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
