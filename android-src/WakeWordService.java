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

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public class WakeWordService extends Service {
    private static final String TAG = "WakeWordService";
    private static final String CHANNEL_ID = "wakeword";
    private static final int NOTIFICATION_ID = 1001;
    private static final int SAMPLE_RATE = 16000;
    private static final int BUFFER_SIZE = 1280;

    public static Runnable onWakeCallback;
    private static final AtomicBoolean pauseRequested = new AtomicBoolean(false);

    private AiHandle aiHandle;
    private AudioRecord audioRecord;
    private Thread listenThread;
    private volatile boolean running = false;
    private volatile boolean engineReady = false;
    private String workDir;
    private String resDir;
    private long lastWakeTime = 0;

    public static void requestPause() { pauseRequested.set(true); }
    public static void requestResume() { pauseRequested.set(false); }

    private void toast(final String msg) {
        Log.i(TAG, "TOAST: " + msg);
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
            toast("前台服务启动失败：" + t.getMessage());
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
            toast("启动监听线程失败：" + t.getMessage());
            stopSelf();
        }
        return START_STICKY;
    }

    private void listenLoop() {
        try {
            toast("进入监听线程，准备资源");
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

            // 先注册监听，再初始化（避免错过回调）
            AiHelper.getInst().registerListener(new CoreListener() {
                @Override
                public void onAuthStateChange(ErrType type, int code) {
                    Log.i(TAG, "Auth state: " + type + " code=" + code);
                    toast("Auth回调: " + type + " code=" + code);
                    if (type == ErrType.AUTH && code == 0) {
                        engineReady = true;
                        Log.i(TAG, "AIKit 授权成功");
                    } else if (type == ErrType.AUTH) {
                        Log.e(TAG, "AIKit 授权失败 code=" + code);
                        toast("讯飞授权失败 code=" + code);
                    }
                }
            });
            AiHelper.getInst().registerListener(AiKitConfig.ABILITY_ID, aiListener);

            toast("开始调用 initEntry");
            new Thread(() -> {
                try {
                    AiHelper.getInst().initEntry(getApplicationContext(), params);
                    Log.i(TAG, "initEntry 返回");
                } catch (Throwable t) {
                    Log.e(TAG, "initEntry 异常", t);
                    toast("initEntry 异常: " + t.getMessage());
                }
            }).start();

            for (int i = 0; i < 30 && !engineReady && running; i++) {
                try { Thread.sleep(500); } catch (InterruptedException ie) { break; }
            }
            if (!engineReady) {
                toast("等待授权超时（未收到 AUTH code=0）");
                return;
            }
            if (!running) return;

            if (!writeKeywordFile()) {
                toast("写唤醒词文件失败");
                return;
            }

            int bufSize = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);

            while (running) {
                if (pauseRequested.get()) {
                    releaseAudio();
                    try { Thread.sleep(300); } catch (InterruptedException ie) { break; }
                    continue;
                }

                if (!startSession()) {
                    try { Thread.sleep(1000); } catch (InterruptedException ie) { break; }
                    continue;
                }

                try {
                    audioRecord = new AudioRecord(MediaRecorder.AudioSource.MIC,
                            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT, bufSize * 2);
                    if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                        audioRecord.release(); audioRecord = null;
                        endSession();
                        try { Thread.sleep(1000); } catch (InterruptedException ie) { break; }
                        continue;
                    }
                    audioRecord.startRecording();
                    toast("开始监听（AIKit）");

                    byte[] buffer = new byte[BUFFER_SIZE];
                    while (running && !pauseRequested.get()) {
                        int n = audioRecord.read(buffer, 0, BUFFER_SIZE);
                        if (n > 0) {
                            writeAudio(buffer, n);
                        }
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "录音/写入失败: " + t.getMessage(), t);
                } finally {
                    releaseAudio();
                    endSession();
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "监听失败: " + t.getClass().getSimpleName() + " " + t.getMessage(), t);
            toast("唤醒监听异常：" + t.getClass().getSimpleName() + " " + t.getMessage());
        }
    }

    private void prepareResources() throws Exception {
        File ivwDir = new File(resDir);
        if (!ivwDir.exists()) ivwDir.mkdirs();

        String[] assets = getAssets().list("aikit-res/ivw");
        if (assets == null || assets.length == 0) {
            Log.e(TAG, "assets/aikit-res/ivw 为空");
            return;
        }

        for (String name : assets) {
            String subPath = "aikit-res/ivw/" + name;
            String[] sub = getAssets().list(subPath);
            if (sub != null && sub.length > 0) {
                Log.i(TAG, "跳过子目录: " + name);
                continue;
            }
            File target = new File(ivwDir, name);
            if (target.exists() && target.length() > 0) continue;
            try (InputStream is = getAssets().open(subPath);
                 FileOutputStream fos = new FileOutputStream(target)) {
                byte[] buf = new byte[4096];
                int len;
                while ((len = is.read(buf)) > 0) fos.write(buf, 0, len);
            }
        }
        Log.i(TAG, "资源已准备到 " + resDir);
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
        try {
            AiRequest.Builder custom = AiRequest.builder();
            custom.customText("key_word", resDir + "keyword.txt", 0);
            int ret = AiHelper.getInst().loadData(AiKitConfig.ABILITY_ID, custom.build());
            if (ret != 0) {
                toast("AIKit loadData 失败: " + ret);
                return false;
            }
            int[] idxs = {0};
            ret = AiHelper.getInst().specifyDataSet(AiKitConfig.ABILITY_ID, "key_word", idxs);
            if (ret != 0) {
                toast("AIKit specifyDataSet 失败: " + ret);
                return false;
            }
            AiRequest.Builder params = AiRequest.builder();
            params.param("wdec_param_nCmThreshold", "0 0:800");
            params.param("gramLoad", true);
            aiHandle = AiHelper.getInst().start(AiKitConfig.ABILITY_ID, params.build(), null);
            if (aiHandle == null || aiHandle.getCode() != 0) {
                int code = aiHandle == null ? -1 : aiHandle.getCode();
                toast("AIKit start 失败: " + code);
                aiHandle = null;
                return false;
            }
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "startSession 异常: " + t.getMessage(), t);
            toast("AIKit startSession 异常: " + t.getMessage());
            return false;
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
        if (aiHandle != null) {
            try { AiHelper.getInst().end(aiHandle); } catch (Throwable t) {}
            aiHandle = null;
        }
    }

    private void releaseAudio() {
        if (audioRecord != null) {
            try { audioRecord.stop(); } catch (Throwable t) {}
            try { audioRecord.release(); } catch (Throwable t) {}
            audioRecord = null;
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
                Log.i(TAG, "onResult key=" + key + " value=" + val);
                if ("func_wake_up".equals(key) || "func_pre_wakeup".equals(key)) {
                    long now = System.currentTimeMillis();
                    if (now - lastWakeTime < 1500) {
                        Log.i(TAG, "唤醒过于频繁，忽略");
                        return;
                    }
                    lastWakeTime = now;
                    Log.i(TAG, "唤醒命中: " + val);
                    pauseRequested.set(true);
                    releaseAudio();
                    endSession();
                    // 等 300ms 让 AudioRecord / AIKit 彻底释放麦克风，再通知 WebView 录音
                    if (onWakeCallback != null) {
                        new Handler(Looper.getMainLooper()).postDelayed(onWakeCallback, 300);
                    }
                }
            }
        }
        @Override
        public void onEvent(int i, int i1, List<AiResponse> list, Object o) {}
        @Override
        public void onError(int abilityId, int errCode, String msg, Object o) {
            toast("AIKit onError: " + errCode + " " + msg);
        }
    };

    private Notification buildNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "唤醒监听", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("记忆助理")
                .setContentText("正在监听唤醒词（" + AiKitConfig.KEYWORD + "）...")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .build();
    }

    @Override
    public void onDestroy() {
        running = false;
        releaseAudio();
        endSession();
        if (listenThread != null) {
            try { listenThread.interrupt(); } catch (Throwable t) {}
        }
        try { AiHelper.getInst().unInit(); } catch (Throwable t) {}
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
