package com.gvs.switchapp;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.UUID;

/**
 * GVS बोर्ड से Bluetooth (BLE) बात-चीत।
 * बोर्ड पर Nordic-UART जैसी सर्विस: RX में कमांड लिखते हैं, TX से जवाब (notify) आता है।
 * हर संदेश के आखिर में '\n' होता है।
 */
@SuppressLint("MissingPermission")   // अनुमति MainActivity पहले ही ले लेता है
public class BleLink {
    public interface Listener {
        void onFound(String addr, String name, int rssi);
        void onScanEnd();
        void onState(int st);          // 0 = कटा, 1 = जुड़ रहा, 2 = तैयार
        void onLine(String line);
    }

    static final UUID SVC = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e");
    static final UUID RX = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e");
    static final UUID TX = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e");
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private final Context ctx;
    private final Listener L;
    private final Handler h = new Handler(Looper.getMainLooper());
    private BluetoothLeScanner scanner;
    private ScanCallback scanCb;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic rx;
    private final ArrayDeque<byte[]> wq = new ArrayDeque<>();
    private boolean writing = false;
    private final ByteArrayOutputStream in = new ByteArrayOutputStream();

    public BleLink(Context c, Listener l) { ctx = c; L = l; }

    private BluetoothAdapter adapter() {
        BluetoothManager m = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        return m == null ? null : m.getAdapter();
    }

    public boolean isOn() { BluetoothAdapter a = adapter(); return a != null && a.isEnabled(); }

    // ---------------- खोज ----------------
    public void scan() {
        stopScan();
        BluetoothAdapter a = adapter();
        if (a == null || !a.isEnabled()) { L.onScanEnd(); return; }
        scanner = a.getBluetoothLeScanner();
        if (scanner == null) { L.onScanEnd(); return; }
        scanCb = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult r) {
                BluetoothDevice d = r.getDevice();
                ScanRecord rec = r.getScanRecord();
                String n = rec != null ? rec.getDeviceName() : null;
                if (n == null) n = d.getName();
                if (n != null && n.startsWith("GVS")) L.onFound(d.getAddress(), n, r.getRssi());
            }
            @Override public void onScanFailed(int code) { L.onScanEnd(); }
        };
        scanner.startScan(scanCb);
        h.postDelayed(this::stopScan, 8000);
    }

    public void stopScan() {
        h.removeCallbacksAndMessages(null);
        if (scanner != null && scanCb != null) {
            try { scanner.stopScan(scanCb); } catch (Exception ignored) { }
            scanCb = null;
            L.onScanEnd();
        }
    }

    // ---------------- जुड़ना ----------------
    public void connect(String addr) {
        stopScan();
        close();
        BluetoothAdapter a = adapter();
        if (a == null) { L.onState(0); return; }
        BluetoothDevice d = a.getRemoteDevice(addr);
        L.onState(1);
        if (Build.VERSION.SDK_INT >= 23) gatt = d.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE);
        else gatt = d.connectGatt(ctx, false, cb);
    }

    public void close() {
        synchronized (wq) { wq.clear(); writing = false; }
        rx = null;
        if (gatt != null) {
            try { gatt.disconnect(); gatt.close(); } catch (Exception ignored) { }
            gatt = null;
        }
    }

    // कमांड भेजें: 20-बाइट टुकड़ों में, आखिर में '\n'
    public void send(String cmd) {
        if (gatt == null || rx == null) return;
        byte[] b = (cmd + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (wq) {
            for (int i = 0; i < b.length; i += 20) {
                int n = Math.min(20, b.length - i);
                byte[] part = new byte[n];
                System.arraycopy(b, i, part, 0, n);
                wq.add(part);
            }
        }
        pump();
    }

    @SuppressWarnings("deprecation")
    private void pump() {
        byte[] next;
        synchronized (wq) {
            if (writing || wq.isEmpty() || gatt == null || rx == null) return;
            next = wq.poll();
            writing = true;
        }
        rx.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        rx.setValue(next);
        if (!gatt.writeCharacteristic(rx)) {
            synchronized (wq) { writing = false; }
            h.postDelayed(this::pump, 30);
        }
    }

    private void gotBytes(byte[] v) {
        if (v == null) return;
        for (byte x : v) {
            if (x == '\n') {
                String line = new String(in.toByteArray(), StandardCharsets.UTF_8);
                in.reset();
                h.post(() -> L.onLine(line));
            } else in.write(x);
        }
    }

    private final BluetoothGattCallback cb = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
            if (state == BluetoothProfile.STATE_CONNECTED) {
                if (!g.requestMtu(185)) g.discoverServices();
            } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                h.post(() -> { close(); L.onState(0); });
            }
        }
        @Override public void onMtuChanged(BluetoothGatt g, int mtu, int status) { g.discoverServices(); }

        @SuppressWarnings("deprecation")
        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            BluetoothGattService s = g.getService(SVC);
            if (s == null) { h.post(() -> { close(); L.onState(0); }); return; }
            rx = s.getCharacteristic(RX);
            BluetoothGattCharacteristic tx = s.getCharacteristic(TX);
            if (rx == null || tx == null) { h.post(() -> { close(); L.onState(0); }); return; }
            g.setCharacteristicNotification(tx, true);
            BluetoothGattDescriptor d = tx.getDescriptor(CCCD);
            if (d != null) {
                d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                g.writeDescriptor(d);
            } else h.post(() -> L.onState(2));
        }
        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            h.post(() -> L.onState(2));
        }
        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            synchronized (wq) { writing = false; }
            h.post(BleLink.this::pump);
        }
        // Android 12 और पहले
        @SuppressWarnings("deprecation")
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            if (Build.VERSION.SDK_INT < 33) gotBytes(c.getValue());
        }
        // Android 13 और बाद
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            gotBytes(value);
        }
    };
}
