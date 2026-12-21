package dev.memoryai.app;

import android.app.Activity;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.widget.TextView;

import com.konovalov.vad.webrtc.Vad;
import com.konovalov.vad.webrtc.VadWebRTC;
import com.konovalov.vad.webrtc.config.FrameSize;
import com.konovalov.vad.webrtc.config.Mode;
import com.konovalov.vad.webrtc.config.SampleRate;

public class VadCalibrationActivity extends Activity {
    private static final String TAG = "VadCalibration";
    private static final int SAMPLE_RATE = 16000;
    private static final int BUFFER_SIZE = 1280;   // 640 采样点
    private static final int FRAME = 320;          // 20ms @16k
    private static final int TOTAL_MS = 60000;

    private VadWebRTC vad;
    private AudioRecord rec;
    private volatile boolean running = false;
    private Thread worker;
    private TextView status;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        status = new TextView(this);
        status.setGravity(Gravity.CENTER);
        status.setTextSize(24);
        status.setTextColor(0xFFFFFFFF);
        status.setBackgroundColor(0xFF000000);
        status.setText("点屏幕开始 60 秒校准\n安静10s→摩擦10s→远景10s→近景10s→大声10s→安静10s");
        setContentView(status);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getAction() == MotionEvent.ACTION_DOWN && !running) {
            startCalibration();
        }
        return true;
    }

    private void startCalibration() {
        try {
            vad = Vad.builder()
                    .setSampleRate(SampleRate.SAMPLE_RATE_16K)
                    .setFrameSize(FrameSize.FRAME_SIZE_320)
                    .setMode(Mode.VERY_AGGRESSIVE)
                    .setSpeechDurationMs(50)
                    .setSilenceDurationMs(300)
                    .build();
        } catch (Throwable t) {
            Log.e(TAG, "VAD init fail: " + t.getMessage(), t);
            status.setText("VAD 初始化失败，看 Logcat");
            return;
        }
        running = true;
        worker = new Thread(this::loop, "VadCalib");
        worker.start();
    }

    private void loop() {
        try {
            int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) minBuf = BUFFER_SIZE * 2;
            rec = new AudioRecord(MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, minBuf * 2);
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord init fail");
                return;
            }
            rec.startRecording();
            long start = System.currentTimeMillis();
            byte[] buf = new byte[BUFFER_SIZE];
            while (running) {
                int n = rec.read(buf, 0, BUFFER_SIZE);
                if (n <= 0) continue;
                long now = System.currentTimeMillis();
                long t = now - start;
                int frames = n / (FRAME * 2);
                for (int f = 0; f < frames; f++) {
                    short[] frame = new short[FRAME];
                    int base = f * FRAME * 2;
                    int peak = 0;
                    long sumSq = 0;
                    for (int i = 0; i < FRAME; i++) {
                        short s = (short) ((buf[base + i * 2] & 0xFF) | (buf[base + i * 2 + 1] << 8));
                        frame[i] = s;
                        int a = Math.abs(s);
                        if (a > peak) peak = a;
                        sumSq += (long) s * s;
                    }
                    int rms = (int) Math.sqrt((double) sumSq / FRAME);
                    boolean speech = false;
                    try { speech = vad.isSpeech(frame); } catch (Throwable t2) {}
                    Log.i(TAG, "[calib] t=" + (t / 1000.0) + " vad=" + speech + " peak=" + peak + " rms=" + rms);
                }
                if (t >= TOTAL_MS) break;
                final long tt = t;
                runOnUiThread(() -> status.setText("录中 " + (tt / 1000) + "/60 秒\n看 Logcat: VadCalibration"));
            }
            Log.i(TAG, "[calib] done");
        } catch (Throwable t) {
            Log.e(TAG, "calib error: " + t.getMessage(), t);
        } finally {
            running = false;
            if (rec != null) {
                try { rec.stop(); } catch (Throwable t) {}
                try { rec.release(); } catch (Throwable t) {}
                rec = null;
            }
            if (vad != null) { try { vad.close(); } catch (Throwable t) {} vad = null; }
            runOnUiThread(() -> status.setText("完成，看 Logcat: VadCalibration"));
        }
    }

    @Override
    protected void onDestroy() {
        running = false;
        if (worker != null) { try { worker.interrupt(); } catch (Throwable t) {} }
        if (rec != null) {
            try { rec.stop(); } catch (Throwable t) {}
            try { rec.release(); } catch (Throwable t) {}
            rec = null;
        }
        if (vad != null) { try { vad.close(); } catch (Throwable t) {} vad = null; }
        super.onDestroy();
    }
}
