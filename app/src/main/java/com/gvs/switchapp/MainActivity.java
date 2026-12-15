package com.gvs.switchapp;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.content.pm.PackageManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.net.Uri;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONObject;

import java.net.Inet4Address;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Map;

/**
 * GVS स्विच ऐप
 * - बोर्ड का पेज (http://IP/) WebView में खोलता है: एक पेज पर सारे बोर्ड, सीन, टाइमर सब वैसे ही
 * - 🎤 बटन पर फ़ोन की अपनी "बोलकर लिखें" सर्विस (Google) चलाता है और बोले गए शब्द पेज को देता है
 * - बोर्ड न मिले तो IP बदलने वाला पेज दिखाता है
 */
public class MainActivity extends Activity {

    private static final int REQ_FILE = 12;
    private static final String SETUP = "file:///android_asset/setup.html";
    private static final String BLE = "file:///android_asset/ble.html";
    private static final int REQ_PERM = 13;
    private BleLink ble;
    private Runnable afterPerm;

    private WebView web;
    private SharedPreferences prefs;
    private ValueCallback<Uri[]> fileCb;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("gvs", MODE_PRIVATE);

        web = new WebView(this);
        web.setBackgroundColor(0xff0f1519);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);           // पेज की याद (कौन-सा बोर्ड चुना था वगैरह)
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        if (Build.VERSION.SDK_INT >= 21) s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        web.addJavascriptInterface(new Bridge(), "GVSApp");
        ble = new BleLink(this, new BleLink.Listener() {
            public void onFound(String a, String n, int r) { js("window.bleFound&&bleFound(" + JSONObject.quote(a) + "," + JSONObject.quote(n) + "," + r + ")"); }
            public void onScanEnd() { js("window.bleScanEnd&&bleScanEnd()"); }
            public void onState(int st) { js("window.bleState&&bleState(" + st + ")"); }
            public void onLine(String l) { js("window.bleMsg&&bleMsg(" + JSONObject.quote(l) + ")"); }
        });
        web.setWebViewClient(new Client());
        web.setWebChromeClient(new Chrome());

        if (savedInstanceState != null) web.restoreState(savedInstanceState);
        else openBoard();
    }

    private String ip() { return prefs.getString("ip", ""); }

    private void openBoard() {
        String ip = ip();
        if (ip.length() == 0) web.loadUrl(SETUP);
        else web.loadUrl("http://" + ip + "/");
    }

    private void openSetup(boolean err) {
        web.loadUrl(SETUP + (err ? "?err=1" : ""));
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    public void onBackPressed() {
        // 🎤 या ⚙ खुला हो तो पहले वह बंद हो
        web.evaluateJavascript(
            "(function(){var v=document.getElementById('vsh');if(v&&v.classList.contains('show')){vClose();return 1;}" +
            "var c=document.getElementById('cfg');if(c&&c.classList.contains('show')){openCfg(0);return 1;}return 0;})()",
            r -> {
                if ("1".equals(r)) return;
                if (web.canGoBack()) web.goBack(); else finish();
            });
    }

    // ---------------- पेज से बात ----------------
    private class Bridge {
        @JavascriptInterface public String getIp() { return ip(); }

        @JavascriptInterface public void setIp(final String ip) {
            prefs.edit().putString("ip", ip.trim()).apply();
            runOnUiThread(MainActivity.this::openBoard);
        }

        @JavascriptInterface public void setup() {
            runOnUiThread(() -> openSetup(false));
        }

        @JavascriptInterface public void scan() {
            runOnUiThread(MainActivity.this::startScan);
        }

        @JavascriptInterface public void openBle() { runOnUiThread(() -> web.loadUrl(BLE)); }
        @JavascriptInterface public void bleScan() { runOnUiThread(() -> withBle(() -> ble.scan())); }
        @JavascriptInterface public void bleConnect(final String addr) { runOnUiThread(() -> withBle(() -> ble.connect(addr))); }
        @JavascriptInterface public void bleSend(final String cmd) { runOnUiThread(() -> ble.send(cmd)); }
        @JavascriptInterface public void bleClose() { runOnUiThread(() -> ble.close()); }
        @JavascriptInterface public String getPref(String k) { return prefs.getString("p_" + k, ""); }
        @JavascriptInterface public void setPref(String k, String v) { prefs.edit().putString("p_" + k, v).apply(); }
    }

    // ---------------- Bluetooth: अनुमति और चालू करना ----------------
    private void withBle(Runnable r) {
        String[] need = Build.VERSION.SDK_INT >= 31
            ? new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT}
            : new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
        if (Build.VERSION.SDK_INT >= 23) {
            for (String p : need) {
                if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                    afterPerm = r;
                    requestPermissions(need, REQ_PERM);
                    return;
                }
            }
        }
        if (!ble.isOn()) {
            try { startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)); } catch (Exception ignored) { }
            js("window.bleScanEnd&&bleScanEnd();window.bleNote&&bleNote('फ़ोन का Bluetooth चालू करें, फिर दोबारा दबाएँ')");
            return;
        }
        r.run();
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req != REQ_PERM) return;
        boolean ok = res.length > 0;
        for (int x : res) if (x != PackageManager.PERMISSION_GRANTED) ok = false;
        Runnable r = afterPerm; afterPerm = null;
        if (ok && r != null) withBle(r);
        else js("window.bleScanEnd&&bleScanEnd();window.bleNote&&bleNote('Bluetooth की अनुमति नहीं मिली')");
    }

    // ---------------- घर के WiFi पर GVS बोर्ड खोजना (mDNS "_gvs._tcp") ----------------
    private NsdManager nsd;
    private NsdManager.DiscoveryListener disc;
    private final ArrayDeque<NsdServiceInfo> rq = new ArrayDeque<>();
    private boolean resolving = false;

    private void js(final String code) {
        runOnUiThread(() -> web.evaluateJavascript(code, null));
    }

    private void startScan() {
        stopScan();
        nsd = (NsdManager) getSystemService(NSD_SERVICE);
        if (nsd == null) { js("window.onScanEnd&&onScanEnd()"); return; }
        disc = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String t, int e) { disc = null; js("window.onScanEnd&&onScanEnd()"); }
            @Override public void onStopDiscoveryFailed(String t, int e) { }
            @Override public void onDiscoveryStarted(String t) { }
            @Override public void onDiscoveryStopped(String t) { }
            @Override public void onServiceFound(NsdServiceInfo si) {
                synchronized (rq) { rq.add(si); }
                nextResolve();
            }
            @Override public void onServiceLost(NsdServiceInfo si) { }
        };
        try {
            nsd.discoverServices("_gvs._tcp", NsdManager.PROTOCOL_DNS_SD, disc);
        } catch (Exception e) {
            disc = null; js("window.onScanEnd&&onScanEnd()"); return;
        }
        web.postDelayed(this::stopScan, 8000);
    }

    private void nextResolve() {
        NsdServiceInfo si;
        synchronized (rq) {
            if (resolving || rq.isEmpty()) return;
            resolving = true;
            si = rq.poll();
        }
        nsd.resolveService(si, new NsdManager.ResolveListener() {
            @Override public void onResolveFailed(NsdServiceInfo s, int e) {
                synchronized (rq) { resolving = false; }
                nextResolve();
            }
            @Override public void onServiceResolved(NsdServiceInfo s) {
                if (s.getHost() instanceof Inet4Address) {
                    String ip = s.getHost().getHostAddress();
                    String name = s.getServiceName();
                    Map<String, byte[]> a = s.getAttributes();
                    if (a != null && a.get("name") != null) name = new String(a.get("name"), StandardCharsets.UTF_8);
                    js("window.onFound&&onFound(" + JSONObject.quote(ip) + "," + JSONObject.quote(name) + ")");
                }
                synchronized (rq) { resolving = false; }
                nextResolve();
            }
        });
    }

    private void stopScan() {
        if (nsd != null && disc != null) {
            try { nsd.stopServiceDiscovery(disc); } catch (Exception e) { }
            disc = null;
            js("window.onScanEnd&&onScanEnd()");
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopScan();
        ble.stopScan();
    }

    @Override
    protected void onDestroy() {
        ble.close();
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_FILE) {
            if (fileCb != null) {
                fileCb.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data));
                fileCb = null;
            }
        }
    }

    // पेज खुलने के बाद: पुराने बोर्ड का 🎤 बटन छिपाएँ और ⚙ में "ऐप: IP बदलें" बटन लगाएँ
    private static final String INJECT =
        "(function(){if(window.__gvsApp)return;window.__gvsApp=1;" +
        "var hs=document.createElement('style');hs.textContent='#mb,#vsh{display:none!important}';document.head.appendChild(hs);" +
        "var c=document.getElementById('csh');if(c){var d=document.createElement('div');" +
        " d.innerHTML='<h3>📱 ऐप</h3><p>यह ऐप जिस बोर्ड से खुलता है: <b>'+GVSApp.getIp()+'</b></p>'+" +
        "  '<button class=\"save alt\" onclick=\"GVSApp.setup()\">ऐप में बोर्ड का IP बदलें</button>'+" +
        "  '<button class=\"save alt\" onclick=\"GVSApp.openBle()\">🔵 Bluetooth से चलाएँ / नया बोर्ड जोड़ें</button>';" +
        " c.insertBefore(d,c.firstChild);}" +
        "})();";

    private class Client extends WebViewClient {
        @Override public void onPageStarted(WebView v, String url, Bitmap f) {
            super.onPageStarted(v, url, f);
            if (url == null || !url.startsWith(BLE)) ble.close();
        }

        @Override public void onPageFinished(WebView v, String url) {
            if (url != null && url.startsWith("http")) v.evaluateJavascript(INJECT, null);
        }

        @Override public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
            if (Build.VERSION.SDK_INT >= 21 && r.isForMainFrame()) openSetup(true);
        }

        @SuppressWarnings("deprecation")
        @Override public void onReceivedError(WebView v, int code, String d, String url) {
            if (Build.VERSION.SDK_INT < 23) openSetup(true);
        }
    }

    private class Chrome extends WebChromeClient {
        // फ़र्मवेयर (.bin) अपलोड के लिए फ़ाइल चुनना
        @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
            if (fileCb != null) fileCb.onReceiveValue(null);
            fileCb = cb;
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            try {
                startActivityForResult(Intent.createChooser(i, ".bin फ़ाइल चुनें"), REQ_FILE);
            } catch (ActivityNotFoundException e) {
                fileCb = null;
                return false;
            }
            return true;
        }
    }
}
