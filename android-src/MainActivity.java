package dev.memoryai.app;

import android.Manifest;
import android.app.ActivityManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.webkit.JavascriptInterface;
import com.getcapacitor.BridgeActivity;
import com.tencent.bugly.crashreport.CrashReport;
import org.json.JSONObject;
import java.util.Locale;

public class MainActivity extends BridgeActivity {
    private static MainActivity instance;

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

        WakeWordService.onWakeCallback = () -> {
            runOnUiThread(() -> {
                try {
                    if (getBridge() == null || getBridge().getWebView() == null) return;
                    getBridge().getWebView().evaluateJavascript("window.__onWake && window.__onWake()", null);
                } catch (Throwable t) {}
            });
        };
    }

    @Override
    public void onResume() {
        super.onResume();
        try {
            SharedPreferences sp = getSharedPreferences(VoiceRecordService.PREFS, MODE_PRIVATE);
            boolean hasNew = sp.getBoolean(VoiceRecordService.KEY_HAS_NEW, false);
            if (hasNew) {
                String asr = sp.getString(VoiceRecordService.KEY_PENDING_TEXT, "");
                String reply = sp.getString(VoiceRecordService.KEY_PENDING_REPLY, "");
                sp.edit().putBoolean(VoiceRecordService.KEY_HAS_NEW, false).apply();
                if (getBridge() != null && getBridge().getWebView() != null) {
                    String js = "window.__onNativeDialog && window.__onNativeDialog(" +
                            JSONObject.quote(asr) + "," + JSONObject.quote(reply) + ")";
                    getBridge().getWebView().evaluateJavascript(js, null);
                }
            }
        } catch (Throwable t) {}
    }
    
    private void startWakeService() {
        try {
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

    private boolean isWakeServiceRunning() {
        ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
        if (am == null) return false;
        for (ActivityManager.RunningServiceInfo info : am.getRunningServices(Integer.MAX_VALUE)) {
            if (VoiceAssistantService.class.getName().equals(info.service.getClassName())) return true;
        }
        return false;
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        WakeWordService.onWakeCallback = null;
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
            stopService(new Intent(MainActivity.this, VoiceAssistantService.class));
        }
        @JavascriptInterface
        public void pause() {
            WakeWordService.requestPause();
        }
        @JavascriptInterface
        public void resume() {
            try {
                if (isWakeServiceRunning()) {
                    WakeWordService.requestResume();
                } else {
                    startWakeService();
                }
            } catch (Throwable t) {
                android.util.Log.e("MainActivity", "resume 失败: " + t.getMessage(), t);
            }
        }
        @JavascriptInterface
        public void setToken(String t) {
            try {
                getSharedPreferences("voice_rec", MODE_PRIVATE).edit().putString("web_token", t).apply();
            } catch (Throwable ex) {}
        }
    }
}
