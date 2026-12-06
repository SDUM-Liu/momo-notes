package io.github.sdumliu.momonotes;

import android.Manifest;
import android.bluetooth.*;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** One secure RFCOMM attempt. Closing its sockets also interrupts blocking accept/connect/read. */
final class MirrorBluetooth {
    interface Events {
        void opened(MirrorBluetooth link, String peer);
        void packet(MirrorBluetooth link, String frame);
        void closed(MirrorBluetooth link);
    }
    static BluetoothAdapter adapter(Context context) {
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        return manager == null ? null : manager.getAdapter();
    }
    static boolean permitted(Context context) {
        return Build.VERSION.SDK_INT < 31 || context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
            == PackageManager.PERMISSION_GRANTED;
    }

    private final Handler main;
    private final Events events;
    private final ArrayBlockingQueue<String> outgoing = new ArrayBlockingQueue<>(48);
    private final MirrorRadio radio;
    private volatile boolean stopped;
    private volatile long lastRead;
    private final Runnable timeout = this::close;
    private final Runnable heartbeat = new Runnable() {
        public void run() {
            if (stopped) return;
            if (SystemClock.elapsedRealtime()-lastRead > 90000) close();
            else main.postDelayed(this,30000);
        }
    };

    MirrorBluetooth(Handler main, Events events, MirrorRadio radio) { this.main = main; this.events = events; this.radio = radio; }

    void start(MirrorBinding binding, String address) {
        new Thread(() -> {
            Thread writer = null;
            try {
                UUID uuid = UUID.nameUUIDFromBytes(("momo-notify-bt-v1:"+binding.room).getBytes(StandardCharsets.US_ASCII));
                if (!binding.receiver()) main.postDelayed(timeout,15000);
                radio.open(binding.receiver(),address,uuid);
                main.removeCallbacks(timeout);
                main.postDelayed(timeout,15000);
                DataInputStream in = new DataInputStream(radio.input());
                DataOutputStream out = new DataOutputStream(radio.output());
                String peer = binding.remote;
                if (binding.receiver()) peer = MirrorBluetoothProof.server(in,out,binding.ownPrivate,peer,binding.join);
                else MirrorBluetoothProof.client(in,out,binding.ownPublic,binding.ownPrivate,peer,binding.join);
                main.removeCallbacks(timeout);
                lastRead = SystemClock.elapsedRealtime();
                main.postDelayed(heartbeat,30000);
                final String identity = peer;
                writer = new Thread(() -> write(out),"momo-bt-writer");
                writer.start();
                main.post(() -> events.opened(this,identity));
                while (!stopped) {
                    String frame = in.readUTF();
                    lastRead = SystemClock.elapsedRealtime();
                    if (frame.length() > 32768) break;
                    if (!frame.isEmpty()) main.post(() -> events.packet(this,frame));
                }
            } catch (Exception unavailable) {
                // Radio, range and permission changes are recovered by the service on its main looper.
            } finally {
                close();
                if (writer != null) writer.interrupt();
                main.post(() -> events.closed(this));
            }
        },"momo-bt-link").start();
    }

    boolean send(String packet) { return !stopped && outgoing.offer(packet); }
    private void write(DataOutputStream out) {
        try {
            while (!stopped) {
                String frame = outgoing.poll(25,TimeUnit.SECONDS);
                out.writeUTF(frame == null ? "" : frame); out.flush();
            }
        } catch (Exception disconnected) { close(); }
    }
    synchronized void close() {
        stopped = true;
        main.removeCallbacks(timeout); main.removeCallbacks(heartbeat);
        radio.close();
    }
}
