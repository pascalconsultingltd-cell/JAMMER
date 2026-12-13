package com.jammer.app;

import android.Manifest;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

// Shell around the Jammer web page. The page does the screen and all playback. This class records the phone's
// own mic WITHOUT putting Android in call mode (which a browser does), so Bluetooth headphones stay on their
// music link, and hands the sound to the page in 20 ms pieces.
public class MainActivity extends Activity {
    static final String HOST = "pascalconsultingltd-cell.github.io";
    static final String URL = "https://" + HOST + "/JAMMER/";
    WebView web;
    volatile boolean running;
    volatile AudioRecord cur;
    String source = "";
    ValueCallback<Uri[]> pick;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        // always fetch the page fresh, so a page update shows the next time the app opens
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        // the sight-reading page listens through the browser mic: only our own pages may have it
        web.setWebChromeClient(new WebChromeClient() {
            @Override public void onPermissionRequest(PermissionRequest r) {
                if (HOST.equals(r.getOrigin().getHost())) r.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE}); else r.deny();
            }
            // a file input on the page (the guitar tabs file) opens Android's file picker
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (pick != null) pick.onReceiveValue(null);
                try { startActivityForResult(p.createIntent(), 2); } catch (Exception e) { pick = null; return false; }
                pick = cb;
                return true;
            }
        });
        // only the Jammer page may run inside the app (it can reach the mic bridge); any other link opens outside
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                // a frame inside our page (the guitar tabs, a blob: address) is not a link: sending it outside crashed the app
                if (!r.isForMainFrame() || HOST.equals(r.getUrl().getHost())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, r.getUrl())); } catch (Exception e) { }
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(), "JammerNative");
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
        web.loadUrl(URL);
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        if (req == 2 && pick != null) { pick.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data)); pick = null; }
    }

    @Override protected void onDestroy() { running = false; super.onDestroy(); }

    // Back returns from the sight-reading page to Jammer. On Jammer it would close the app and stop the jam: send it to the background instead
    @Override public void onBackPressed() { if (web.canGoBack()) web.goBack(); else moveTaskToBack(true); }

    static String typeName(int t) {
        switch (t) {
            case AudioDeviceInfo.TYPE_BUILTIN_MIC: return "phone mic";
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: return "BLUETOOTH HEADSET MIC";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: return "wired headset mic";
            case AudioDeviceInfo.TYPE_USB_DEVICE: case AudioDeviceInfo.TYPE_USB_HEADSET: return "USB mic";
            default: return "mic type " + t;
        }
    }

    class Bridge {
        @JavascriptInterface public String start(int rate) { return start2(rate, "auto"); }

        // starts the mic at the page's sample rate with the chosen source (auto, mic, cam, voice, raw);
        // returns a description, or a line starting with ERROR
        @JavascriptInterface public String start2(int rate, String want) {
            // a mic stopped a moment ago may still be closing
            for (int i = 0; i < 50 && cur != null && !running; i++) try { Thread.sleep(20); } catch (InterruptedException e) { }
            if (running) return info();
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                return "ERROR: microphone permission not granted. Allow it for Jammer, then press Start again.";
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            // auto: raw mic when the phone has it, otherwise the source Android defines as free of gain control and noise suppression
            boolean hasRaw = "true".equals(am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED));
            int src; String label;
            if ("mic".equals(want)) { src = MediaRecorder.AudioSource.MIC; label = "standard mic"; }
            else if ("cam".equals(want)) { src = MediaRecorder.AudioSource.CAMCORDER; label = "camcorder"; }
            else if ("voice".equals(want) || !hasRaw) { src = MediaRecorder.AudioSource.VOICE_RECOGNITION; label = "raw".equals(want) ? "voice-recognition (phone has no raw)" : "voice-recognition"; }
            else { src = MediaRecorder.AudioSource.UNPROCESSED; label = "raw"; }
            int min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) return "ERROR: this phone cannot record at " + rate + " Hz";
            final AudioRecord ar;
            try {
                ar = new AudioRecord(src, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, rate * 2 / 5));
            } catch (Exception e) { return "ERROR: " + e.getMessage(); }
            if (ar.getState() != AudioRecord.STATE_INITIALIZED) { ar.release(); return "ERROR: could not open the microphone"; }
            for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_INPUTS))
                if (d.getType() == AudioDeviceInfo.TYPE_BUILTIN_MIC) { ar.setPreferredDevice(d); break; }
            try { ar.startRecording(); } catch (Exception e) { ar.release(); return "ERROR: " + e.getMessage(); }
            source = label + " source, " + rate + " Hz";
            cur = ar;
            running = true;
            final int n20 = rate / 50;
            new Thread(new Runnable() { public void run() {
                short[] buf = new short[n20];
                byte[] bytes = new byte[n20 * 2];
                long idx = 0;
                while (running) {
                    int n = ar.read(buf, 0, n20);
                    if (n < 0) break;
                    if (n == 0) continue;
                    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(buf, 0, n);
                    final String js = "window.jammerPcm&&jammerPcm('" + Base64.encodeToString(bytes, 0, n * 2, Base64.NO_WRAP) + "'," + idx + ")";
                    idx += n;
                    web.post(new Runnable() { public void run() { web.evaluateJavascript(js, null); } });
                }
                running = false;
                cur = null;
                try { ar.stop(); } catch (Exception e) { }
                ar.release();
            } }, "jammer-mic").start();
            return info();
        }

        @JavascriptInterface public void stop() { running = false; }

        // which mic Android really routed to, read live because the route is only known once recording runs
        @JavascriptInterface public String info() {
            AudioRecord ar = cur;
            if (ar == null) return "mic not running";
            AudioDeviceInfo d = ar.getRoutedDevice();
            return (d == null ? "mic route not known yet" : typeName(d.getType())) + ", " + source;
        }

        // the page cannot download files inside the app, so it hands them over to be written to Downloads
        @JavascriptInterface public String save(String name, String b64, String mime) {
            try {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Downloads.DISPLAY_NAME, name);
                v.put(MediaStore.Downloads.MIME_TYPE, mime);
                Uri u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                OutputStream o = getContentResolver().openOutputStream(u);
                o.write(Base64.decode(b64, Base64.DEFAULT));
                o.close();
                return "Saved to Downloads: " + name;
            } catch (Exception e) { return "ERROR: could not save: " + e.getMessage(); }
        }

        @JavascriptInterface public String version() {
            try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { return "?"; }
        }
    }
}
