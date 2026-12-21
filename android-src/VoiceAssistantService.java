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
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;
import android.widget.Toast;

import com.konovalov.vad.webrtc.Vad;
import com.konovalov.vad.webrtc.VadWebRTC;
import com.konovalov.vad.webrtc.config.FrameSize;
import com.konovalov.vad.webrtc.config.Mode;
import com.konovalov.vad.webrtc.config.SampleRate;
import com.iflytek.aikit.core.AiAudio;
import com.iflytek.aikit.core.AiHandle;
import com.iflytek.aikit.core.AiHelper;
import com.iflytek.aikit.core.AiListener;
import com.iflytek.aikit.core.AiRequest;
import com.iflytek.aikit.core.AiResponse;
import com.iflytek.aikit.core.AiStatus;
import com.iflytek.aikit.core.BaseLibrary;
import com.iflytek.aikit.core.CoreListener;
import com.iflytek.aikit.core.ErrType;
import com.iflytek.aikit.core.LogLvl;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

public class VoiceAssistantService extends Service {
    private static final String TAG = "VoiceAssistantService";
    private static final String CHANNEL_ID = "voice_assistant";
    private static final int NOTIFICATION_ID = 1003;

    private static final int SAMPLE_RATE = 16000;
    private static final int BUFFER_SIZE = 1280;
    private static final int MAX_RECORD_MS = 20000;
    private static final int SILENCE_MS = 1200;
    private static final int SILENCE_THRESHOLD = 500;
    private static final int BARGE_IN_THRESHOLD = 800;
    private static final int BARGE_IN_SUSTAIN_MS = 400;
    private static final int BARGE_IN_COOLDOWN_MS = 700;

    // 连续对话参数
    private static final int LISTEN_TIMEOUT_MS = 8000;      // 沉默 8 秒退出
    private static final int MAX_TURNS = 50;                // 轮数兜底
    private static final long MAX_SESSION_MS = 30 * 60 * 1000L; // 总时长兜底 30 分钟
    private static final int MAX_ASR_EMPTY = 2;             // ASR 连续空退出
    private static final int MAX_CHAT_FAIL = 2;             // CHAT 连续失败退出
    private static final String[] EXIT_KEYWORDS = {"退下", "结束", "没事了", "不用了"};
    private static final String EXIT_BYE_TEXT = "先这样，有事再叫我";
    
    public static final String PREFS = "voice_rec";
    public static final String KEY_PATH = "last_path";
    public static final String KEY_LEN = "last_len";
    public static final String KEY_TIME = "last_time";
    public static final String KEY_PENDING_TEXT = "pending_asr_text";
    public static final String KEY_PENDING_REPLY = "pending_ai_reply";
    public static final String KEY_HAS_NEW = "has_new_message";
    public static final String KEY_USER_TOKEN = "web_token";
    public static final String KEY_WAKE_ENABLED = "wake_enabled";

    private enum State { IDLE_WAKE, LISTENING, PROCESSING, SPEAKING }

    private volatile State state = State.IDLE_WAKE;
    private volatile boolean running = false;
    private Thread mainThread;
    private AudioRecord audioRecord;
    private VadWebRTC vad;

    // TTS
    private TextToSpeech tts;
    private volatile boolean ttsReady = false;
    private final Object ttsDoneLock = new Object();
    private volatile boolean ttsDone = false;
    private volatile String ttsLastUtteranceId = null;

    // iFlytek
    private AiHandle aiHandle;
    private volatile boolean engineReady = false;
    private String workDir;
    private String resDir;
    private long lastWakeTime = 0;
    private final Object sessionLock = new Object();
    private volatile boolean sessionEnded = true;

    // 连续对话计数
    private int turnCount = 0;
    private long sessionStartTime = 0;
    private int asrEmptyCount = 0;
    private int chatFailCount = 0;

    private final AtomicBoolean wakeHit = new AtomicBoolean(false);
    private volatile boolean silenceTimeout = false;

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            Notification n = buildNotification("正在监听唤醒词...");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
        } catch (Throwable t) {
            Log.e(TAG, "前台服务启动失败: " + t.getMessage(), t);
            stopSelf();
            return;
        }
        tts = new TextToSpeech(this, status -> {
            Log.i(TAG, "TTS init status=" + status);
            if (status == TextToSpeech.SUCCESS) {
                setupTts();
            } else {
                Log.w(TAG, "默认 TTS 失败 status=" + status + "，尝试讯飞引擎");
                tts = new TextToSpeech(this, status2 -> {
                    Log.i(TAG, "TTS(iflytek) init status=" + status2);
                    if (status2 == TextToSpeech.SUCCESS) {
                        setupTts();
                    } else {
                        Log.e(TAG, "TTS init failed status=" + status2);
                    }
                }, "com.iflytek.speechsuite");
            }
        });
        try {
            vad = Vad.builder()
                    .setSampleRate(SampleRate.SAMPLE_RATE_16K)
                    .setFrameSize(FrameSize.FRAME_SIZE_320)
                    .setMode(Mode.VERY_AGGRESSIVE)
                    .setSpeechDurationMs(50)
                    .setSilenceDurationMs(300)
                    .build();
            Log.i(TAG, "VAD 初始化成功");
        } catch (Throwable t) {
            Log.e(TAG, "VAD 初始化失败: " + t.getMessage(), t);
            vad = null;
        }
    }
        
    private void markTtsDone(String utteranceId) {
        if (utteranceId != null && utteranceId.equals(ttsLastUtteranceId)) {
            synchronized (ttsDoneLock) {
                ttsDone = true;
                ttsDoneLock.notifyAll();
            }
        }
    }

    private void setupTts() {
        tts.setLanguage(Locale.SIMPLIFIED_CHINESE);
        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String utteranceId) {}
            @Override public void onDone(String utteranceId) { markTtsDone(utteranceId); }
            @Override public void onStop(String utteranceId, boolean interrupted) { markTtsDone(utteranceId); }
            @Override public void onError(String utteranceId) { markTtsDone(utteranceId); }
            @Override public void onError(String utteranceId, int errorCode) { markTtsDone(utteranceId); }
        });
        ttsReady = true;
        Log.i(TAG, "TTS 就绪");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        boolean oldAlive = mainThread != null && mainThread.isAlive();
        Log.i(TAG, "onStartCommand running=" + running + " oldThreadAlive=" + oldAlive);
        if (running || oldAlive) return START_STICKY;
        if (!isWakeEnabled()) {
            Log.i(TAG, "唤醒开关未打开，不启动监听");
            stopSelf();
            return START_NOT_STICKY;
        }
        running = true;
        wakeHit.set(false);
        turnCount = 0;
        sessionStartTime = 0;
        asrEmptyCount = 0;
        chatFailCount = 0;
        state = State.IDLE_WAKE;
        mainThread = new Thread(this::mainLoop, "VoiceAssistantMain");
        mainThread.start();
        return START_STICKY;
    }

    private void mainLoop() {
        try {
            initAiKit();
            if (!engineReady) {
                Log.e(TAG, "AIKit 未就绪，退出");
                return;
            }
            while (running && !Thread.currentThread().isInterrupted()) {
                switch (state) {
                    case IDLE_WAKE:
                        doIdleWake();
                        break;
                    case LISTENING:
                        doListening();
                        break;
                    case PROCESSING:
                        doProcessing();
                        break;
                    case SPEAKING:
                        doSpeaking();
                        break;
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "主循环异常: " + t.getMessage(), t);
        } finally {
            releaseAudio();
            endSession();
        }
    }

    // ===== IDLE_WAKE：监听唤醒词 =====
    private void doIdleWake() {
        updateNotification("正在监听唤醒词...");
        if (!startSession()) {
            sleepQuiet(1000);
            return;
        }
        try {
            int bufSize = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            audioRecord = new AudioRecord(MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, bufSize * 2);
            if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                releaseAudio();
                endSession();
                sleepQuiet(1000);
                return;
            }
            audioRecord.startRecording();
            Log.i(TAG, "开始监听（AIKit）");
            wakeHit.set(false);
            byte[] buffer = new byte[BUFFER_SIZE];
            while (running && state == State.IDLE_WAKE) {
                if (!isWakeEnabled()) { Log.i(TAG, "唤醒开关已关闭，退出监听"); break; }
                int n = audioRecord.read(buffer, 0, BUFFER_SIZE);
                if (n > 0) writeAudio(buffer, n);
                if (wakeHit.get()) break;
            }
        } catch (Throwable t) {
            Log.e(TAG, "IDLE_WAKE 异常: " + t.getMessage(), t);
        } finally {
            releaseAudio();
            endSession();
        }
        if (wakeHit.get()) {
            // 进入连续对话
            turnCount = 0;
            sessionStartTime = System.currentTimeMillis();
            asrEmptyCount = 0;
            chatFailCount = 0;
            speakNativeAndWait("我在", 10000);
            state = State.LISTENING;
        }
    }

    // ===== LISTENING：录一句话 =====
    private void doListening() {
        updateNotification("正在听你说...");
        // 检查轮数/时长兜底
        if (turnCount >= MAX_TURNS) {
            Log.i(TAG, "达到轮数上限，退出连续对话");
            returnToWake("max_turns", true);
            return;
        }
        if (System.currentTimeMillis() - sessionStartTime >= MAX_SESSION_MS) {
            Log.i(TAG, "达到总时长上限，退出连续对话");
            returnToWake("max_session", true);
            return;
        }
        silenceTimeout = false;
        File pcm = recordToPcm();
        if (silenceTimeout) {
            asrEmptyCount++;
            Log.w(TAG, "静默超时 count=" + asrEmptyCount);
            if (asrEmptyCount >= MAX_ASR_EMPTY) {
                returnToWake("silence", true);
            } else {
                speakNativeAndWait("没听清，再说一遍", 10000, false);
                state = State.LISTENING;
            }
            return;
        }
        if (pcm == null || pcm.length() == 0) {
            Log.w(TAG, "没录到音频");
            state = State.IDLE_WAKE;
            return;
        }
        turnCount++;
        state = State.PROCESSING;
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
            while (running && state == State.LISTENING) {
                int n = audioRecord.read(buffer, 0, BUFFER_SIZE);
                if (n <= 0) continue;
                long now = System.currentTimeMillis();
                boolean voiceDetected = false;
                if (vad != null) {
                    short[] samples = new short[n / 2];
                    for (int i = 0; i + 1 < n; i += 2) {
                        samples[i / 2] = (short) ((buffer[i] & 0xFF) | (buffer[i + 1] << 8));
                    }
                    for (int off = 0; off + 320 <= samples.length; off += 320) {
                        short[] frame = new short[320];
                        System.arraycopy(samples, off, frame, 0, 320);
                        int peak = 0;
                        long sumSq = 0;
                        for (int i = 0; i < 320; i++) {
                            short s = frame[i];
                            int a = Math.abs(s);
                            if (a > peak) peak = a;
                            sumSq += (long) s * s;
                        }
                        int rms = (int) Math.sqrt((double) sumSq / 320);
                        if (vad.isSpeech(frame) && peak > 600 && rms > 250) {
                            voiceDetected = true;
                            break;
                        }
                    }
                } else {
                    voiceDetected = isVoice(buffer, n);
                }
                if (voiceDetected) { hasVoice = true; lastVoiceTime = now; }
                fos.write(buffer, 0, n);
                totalBytes += n;
                if (now - startTime >= MAX_RECORD_MS) {
                    Log.i(TAG, "录音结束: MAX_RECORD_MS, hasVoice=" + hasVoice + ", sinceVoice=" + (now - lastVoiceTime));
                    break;
                }
                if (hasVoice && now - lastVoiceTime >= SILENCE_MS) {
                    Log.i(TAG, "录音结束: SILENCE_MS, hasVoice=" + hasVoice + ", sinceVoice=" + (now - lastVoiceTime));
                    break;
                }
                // 连续对话：从最后一次检测到人声算，超时退出
                if (now - lastVoiceTime >= LISTEN_TIMEOUT_MS) {
                    Log.i(TAG, "沉默超时，退出连续对话, hasVoice=" + hasVoice + ", sinceVoice=" + (now - lastVoiceTime));
                    silenceTimeout = true;
                    break;
                }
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

    // ===== PROCESSING：ASR → CHAT =====
    private void doProcessing() {
        updateNotification("正在思考...");
        try {
            File pcm = new File(getFilesDir(), "voice_rec.pcm");
            if (!pcm.exists() || pcm.length() == 0) {
                state = State.IDLE_WAKE;
                return;
            }
            File wav = pcmToWav(pcm);
            String asrText = uploadAsr(wav);
            Log.i(TAG, "ASR 结果: " + asrText);
            if (asrText == null || asrText.trim().isEmpty()) {
                asrEmptyCount++;
                Log.w(TAG, "ASR 空结果 count=" + asrEmptyCount);
                if (asrEmptyCount >= MAX_ASR_EMPTY) {
                    returnToWake("asr_empty", true);
                } else {
                    speakNativeAndWait("没听清，再说一遍", 10000, false);
                    state = State.LISTENING;
                }
                return;
            }
            asrEmptyCount = 0;

            // 退出关键词
            String normText = asrText.replaceAll("[\\s，。！？,.!?、；;：:]", "");
            for (String kw : EXIT_KEYWORDS) {
                if (normText.contains(kw)) {
                    Log.i(TAG, "命中退出关键词: " + kw);
                    returnToWake("keyword:" + kw, true);
                    return;
                }
            }

            String reply = callChat(asrText);
            Log.i(TAG, "AI 回复: " + reply);
            if (reply == null || reply.trim().isEmpty()) {
                chatFailCount++;
                Log.w(TAG, "CHAT 失败 count=" + chatFailCount);
                if (chatFailCount >= MAX_CHAT_FAIL) {
                    returnToWake("chat_fail", false);
                } else {
                    state = State.LISTENING;
                }
                return;
            }
            chatFailCount = 0;
            savePending(asrText, reply);
            state = State.SPEAKING;
        } catch (Throwable t) {
            Log.e(TAG, "PROCESSING 异常: " + t.getMessage(), t);
            chatFailCount++;
            if (chatFailCount >= MAX_CHAT_FAIL) returnToWake("processing_error", false);
            else state = State.LISTENING;
        }
    }

    private void doSpeaking() {
        updateNotification("正在播报...");
        String reply = getPendingReply();
        if (reply == null || reply.isEmpty()) {
            state = State.LISTENING;
            return;
        }
        speakNativeAndWait(reply, 60000);
        if (bargeInTriggered) {
            Log.i(TAG, "播报被打断，直接进录音");
            // 用户打断是要说下一句，直接进 LISTENING
            state = State.LISTENING;
        } else {
            // 正常播完，等 300ms 让扬声器余音消失，再进 LISTENING
            sleepQuiet(300);
            state = State.LISTENING;
        }
    }
    private String getPendingReply() {
        SharedPreferences sp = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return sp.getString(KEY_PENDING_REPLY, "");
    }

    private void returnToWake(String reason, boolean speak) {
        Log.i(TAG, "退出连续对话 -> IDLE_WAKE, reason=" + reason + ", speak=" + speak);
        turnCount = 0;
        sessionStartTime = 0;
        asrEmptyCount = 0;
        chatFailCount = 0;
        wakeHit.set(false);
        releaseAudio();
        endSession();
        if (speak) {
            speakNativeAndWait(EXIT_BYE_TEXT, 10000, false);
        }
        state = State.IDLE_WAKE;
    }

    // ===== iFlytek 初始化与监听 =====
    private void initAiKit() {
        try {
            workDir = getFilesDir().getAbsolutePath() + "/iflytek/";
            resDir = workDir + "ivw/";
            prepareResources();
            AiHelper.getInst().setLogInfo(LogLvl.VERBOSE, 1, workDir + "aikit_log.txt");
            BaseLibrary.Params params = BaseLibrary.Params.builder()
                    .appId(AiKitConfig.APPID)
                    .apiKey(AiKitConfig.APIKEY)
                    .apiSecret(AiKitConfig.APISECRET)
                    .workDir(workDir)
                    .ability(AiKitConfig.ABILITY_ID)
                    .build();
            AiHelper.getInst().registerListener(new CoreListener() {
                @Override
                public void onAuthStateChange(ErrType type, int code) {
                    Log.i(TAG, "Auth state: " + type + " code=" + code);
                    if (type == ErrType.AUTH && code == 0) engineReady = true;
                }
            });
            AiHelper.getInst().registerListener(AiKitConfig.ABILITY_ID, aiListener);
            AiHelper.getInst().initEntry(getApplicationContext(), params);
            for (int i = 0; i < 60 && !engineReady && running; i++) {
                try { Thread.sleep(500); } catch (InterruptedException ie) { break; }
            }
            if (engineReady) writeKeywordFile();
        } catch (Throwable t) {
            Log.e(TAG, "initAiKit 异常: " + t.getMessage(), t);
        }
    }

    private void prepareResources() throws Exception {
        File ivwDir = new File(resDir);
        if (!ivwDir.exists()) ivwDir.mkdirs();
        String[] assets = getAssets().list("aikit-res/ivw");
        if (assets == null || assets.length == 0) return;
        for (String name : assets) {
            String subPath = "aikit-res/ivw/" + name;
            String[] sub = getAssets().list(subPath);
            if (sub != null && sub.length > 0) continue;
            File target = new File(ivwDir, name);
            if (target.exists() && target.length() > 0) continue;
            try (InputStream is = getAssets().open(subPath);
                 FileOutputStream fos = new FileOutputStream(target)) {
                byte[] buf = new byte[4096];
                int len;
                while ((len = is.read(buf)) > 0) fos.write(buf, 0, len);
            }
        }
    }

    private boolean writeKeywordFile() {
        try {
            File f = new File(resDir, "keyword.txt");
            if (f.exists()) f.delete();
            FileOutputStream fos = new FileOutputStream(f);
            fos.write((AiKitConfig.KEYWORD + ";").getBytes("UTF-8"));
            fos.close();
            return true;
        } catch (Exception e) {
            Log.e(TAG, "writeKeywordFile 失败: " + e.getMessage());
            return false;
        }
    }

    private boolean startSession() {
        synchronized (sessionLock) {
            try {
                AiRequest.Builder custom = AiRequest.builder();
                custom.customText("key_word", resDir + "keyword.txt", 0);
                int ret = AiHelper.getInst().loadData(AiKitConfig.ABILITY_ID, custom.build());
                if (ret != 0) return false;
                int[] idxs = {0};
                ret = AiHelper.getInst().specifyDataSet(AiKitConfig.ABILITY_ID, "key_word", idxs);
                if (ret != 0) return false;
                AiRequest.Builder params = AiRequest.builder();
                params.param("wdec_param_nCmThreshold", "0 0:800");
                params.param("gramLoad", true);
                aiHandle = AiHelper.getInst().start(AiKitConfig.ABILITY_ID, params.build(), null);
                if (aiHandle == null || aiHandle.getCode() != 0) {
                    aiHandle = null;
                    return false;
                }
                sessionEnded = false;
                return true;
            } catch (Throwable t) {
                Log.e(TAG, "startSession 异常: " + t.getMessage(), t);
                return false;
            }
        }
    }

    private void writeAudio(byte[] data, int len) {
        if (aiHandle == null) return;
        try {
            AiRequest.Builder b = AiRequest.builder();
            AiAudio audio = AiAudio.get("wav").data(data).status(AiStatus.CONTINUE).valid();
            b.payload(audio);
            AiHelper.getInst().write(b.build(), aiHandle);
        } catch (Throwable t) {
            Log.e(TAG, "writeAudio 异常: " + t.getMessage());
        }
    }

    private void endSession() {
        synchronized (sessionLock) {
            if (sessionEnded) return;
            sessionEnded = true;
            if (aiHandle != null) {
                try { AiHelper.getInst().end(aiHandle); } catch (Throwable t) {}
                aiHandle = null;
            }
        }
    }

    private final AiListener aiListener = new AiListener() {
        @Override
        public void onResult(int handleID, List<AiResponse> outputData, Object usrContext) {
            if (outputData == null || outputData.isEmpty()) return;
            for (AiResponse r : outputData) {
                String key = r.getKey();
                String val = "";
                try { val = new String(r.getValue(), "UTF-8"); } catch (Exception e) {}
                if ("func_wake_up".equals(key) || "func_pre_wakeup".equals(key)) {
                    long now = System.currentTimeMillis();
                    if (now - lastWakeTime < 1500) return;
                    lastWakeTime = now;
                    Log.i(TAG, "唤醒命中: " + val);
                    wakeHit.set(true);
                    return;
                }
            }
        }
        @Override public void onEvent(int i, int i1, List<AiResponse> list, Object o) {}
        @Override public void onError(int abilityId, int errCode, String msg, Object o) {
            Log.e(TAG, "onError ability=" + abilityId + " err=" + errCode + " msg=" + msg);
        }
    };

    // ===== 工具方法 =====
    private void releaseAudio() {
        if (audioRecord != null) {
            try { audioRecord.stop(); } catch (Throwable t) {}
            try { audioRecord.release(); } catch (Throwable t) {}
            audioRecord = null;
        }
    }

    private String getUserToken() {
        SharedPreferences sp = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return sp.getString(KEY_USER_TOKEN, "");
    }

    private boolean isWakeEnabled() {
        SharedPreferences sp = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return sp.getBoolean(KEY_WAKE_ENABLED, false);
    }

    private void handleAuthExpired() {
        Log.w(TAG, "登录已过期，停止唤醒并通知网页");
        try { speakNativeAndWait("登录已过期，请重新登录", 10000); } catch (Throwable t) {}
        SharedPreferences sp = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        sp.edit().putBoolean(KEY_WAKE_ENABLED, false).putString(KEY_USER_TOKEN, "").apply();
        try { MainActivity.notifyAuthExpired(); } catch (Throwable t) {}
        running = false;
        stopSelf();
    }
    
    private boolean isVoice(byte[] buf, int len) {
        for (int i = 0; i + 1 < len; i += 2) {
            int sample = (short) ((buf[i] & 0xFF) | (buf[i + 1] << 8));
            if (Math.abs(sample) > SILENCE_THRESHOLD) return true;
        }
        return false;
    }

    private void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) {}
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

    private String uploadAsr(File wavFile) throws Exception {
        String boundary = "----VoiceRecBoundary" + UUID.randomUUID();
        URL url = new URL(AiKitConfig.API_BASE + "/api/asr");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setDoOutput(true);
        conn.setRequestMethod("POST");
        String token = getUserToken();
        if (token == null || token.isEmpty()) { handleAuthExpired(); return null; }
        conn.setRequestProperty("Authorization", "Bearer " + token);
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
        String resp;
        try {
            resp = new String(readAll(is), StandardCharsets.UTF_8);
        } catch (InterruptedIOException ie) {
            Log.e(TAG, "uploadAsr 被 interrupt，当前线程=" + Thread.currentThread().getName());
            throw ie;
        }
        Log.i(TAG, "ASR HTTP " + code + " resp=" + resp);
        if (code == 401) { handleAuthExpired(); return null; }
        if (code != 200) return null;
        JSONObject j = new JSONObject(resp);
        return j.optString("text", "").trim();
    }

    private String callChat(String message) throws Exception {
        URL url = new URL(AiKitConfig.API_BASE + "/chat");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setDoOutput(true);
        conn.setRequestMethod("POST");
        String token = getUserToken();
        if (token == null || token.isEmpty()) { handleAuthExpired(); return null; }
        conn.setRequestProperty("Authorization", "Bearer " + token);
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
        String resp;
        try {
            resp = new String(readAll(is), StandardCharsets.UTF_8);
        } catch (InterruptedIOException ie) {
            Log.e(TAG, "callChat 被 interrupt，当前线程=" + Thread.currentThread().getName());
            throw ie;
        }
        Log.i(TAG, "CHAT HTTP " + code + " resp=" + resp);
        if (code == 401) { handleAuthExpired(); return null; }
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

    private volatile boolean bargeInTriggered = false;

    private void speakNativeAndWait(String text, long timeoutMs) {
        speakNativeAndWait(text, timeoutMs, true);
    }

    private void speakNativeAndWait(String text, long timeoutMs, boolean enableBargeIn) {
        Log.i(TAG, "TTS 请求: " + text + " bargeIn=" + enableBargeIn);
        bargeInTriggered = false;
        for (int i = 0; i < 100 && !ttsReady; i++) {
            sleepQuiet(100);
        }
        if (tts == null || !ttsReady) {
            Log.w(TAG, "TTS 未就绪（等满10s），跳过播报: " + text);
            return;
        }
        String utteranceId = "native_" + System.currentTimeMillis();
        ttsLastUtteranceId = utteranceId;
        synchronized (ttsDoneLock) { ttsDone = false; }
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId);
        Log.i(TAG, "TTS speak 已调用, utteranceId=" + utteranceId);

        // 开打断检测（VOICE_COMMUNICATION 源，系统 AEC 消 TTS 回声）
        AudioRecord bargeRec = null;
        Thread bargeThread = null;
        long speakStart = System.currentTimeMillis();
        if (enableBargeIn) {
            try {
                int bufSize = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                bargeRec = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, bufSize * 2);
                if (bargeRec.getState() == AudioRecord.STATE_INITIALIZED) {
                    bargeRec.startRecording();
                    final AudioRecord rec = bargeRec;
                    bargeThread = new Thread(() -> {
                        byte[] buf = new byte[BUFFER_SIZE];
                        long sustainStart = 0;
                        while (!ttsDone && !bargeInTriggered) {
                            int n = rec.read(buf, 0, BUFFER_SIZE);
                            if (n <= 0) continue;
                            long now = System.currentTimeMillis();
                            if (now - speakStart < BARGE_IN_COOLDOWN_MS) continue;
                            if (isVoiceAbove(buf, n, BARGE_IN_THRESHOLD)) {
                                if (sustainStart == 0) sustainStart = now;
                                if (now - sustainStart >= BARGE_IN_SUSTAIN_MS) {
                                    Log.i(TAG, "打断触发，停止 TTS");
                                    bargeInTriggered = true;
                                    try { if (tts != null) tts.stop(); } catch (Throwable t) {}
                                    synchronized (ttsDoneLock) { ttsDone = true; ttsDoneLock.notifyAll(); }
                                    break;
                                }
                            } else {
                                sustainStart = 0;
                            }
                        }
                    }, "BargeInDetector");
                    bargeThread.start();
                } else {
                    bargeRec.release();
                    bargeRec = null;
                }
            } catch (Throwable t) {
                Log.w(TAG, "打断检测启动失败: " + t.getMessage());
                if (bargeRec != null) { try { bargeRec.release(); } catch (Throwable t2) {} bargeRec = null; }
            }
        }

        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (ttsDoneLock) {
            while (!ttsDone) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    Log.w(TAG, "TTS 等待超时: " + text);
                    try { if (tts != null) tts.stop(); } catch (Throwable t) {}
                    break;
                }
                try { ttsDoneLock.wait(left); } catch (InterruptedException e) { break; }
            }
        }

        Log.i(TAG, "TTS 等待结束 ttsDone=" + ttsDone + " bargeIn=" + bargeInTriggered);
        // 关打断检测
        if (bargeThread != null) { try { bargeThread.interrupt(); } catch (Throwable t) {} }
        if (bargeRec != null) {
            try { bargeRec.stop(); } catch (Throwable t) {}
            try { bargeRec.release(); } catch (Throwable t) {}
        }
        // 等检测线程退出
        if (bargeThread != null) {
            try { bargeThread.join(500); } catch (InterruptedException e) {}
        }
        // 如果打断触发，等 TTS 引擎真正停（onStop 已触发 ttsDone，这里只是保险）
        if (bargeInTriggered) {
            sleepQuiet(200);
        }
    }

    private boolean isVoiceAbove(byte[] buf, int len, int threshold) {
        for (int i = 0; i + 1 < len; i += 2) {
            int sample = (short) ((buf[i] & 0xFF) | (buf[i + 1] << 8));
            if (Math.abs(sample) > threshold) return true;
        }
        return false;
    }
    private void savePending(String asrText, String reply) {
        SharedPreferences sp = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        sp.edit()
                .putString(KEY_PENDING_TEXT, asrText)
                .putString(KEY_PENDING_REPLY, reply)
                .putBoolean(KEY_HAS_NEW, true)
                .apply();
        try {
            MainActivity.notifyNativeDialog(asrText, reply);
        } catch (Throwable t) {
            Log.w(TAG, "通知 WebView 失败: " + t.getMessage());
        }
    }

    private Notification buildNotification(String text) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "语音助手", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("记忆助理")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .build();
    }

    private void updateNotification(String text) {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification(text));
        } catch (Throwable t) {}
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "onDestroy 被调用");
        running = false;
        if (vad != null) { try { vad.close(); } catch (Throwable t) {} vad = null; }
        releaseAudio();
        endSession();
        if (tts != null) { try { tts.stop(); tts.shutdown(); } catch (Throwable t) {} tts = null; }
        if (mainThread != null) { try { mainThread.interrupt(); } catch (Throwable t) {} }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
