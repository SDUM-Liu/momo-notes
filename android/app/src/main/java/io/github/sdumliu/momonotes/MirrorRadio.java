package io.github.sdumliu.momonotes;

import android.bluetooth.*;
import android.content.Context;
import java.io.*;
import java.util.UUID;

/** Blocking Bluetooth system calls. The device test substitutes only this radio boundary. */
final class MirrorRadio implements Closeable {
    private final BluetoothAdapter adapter;
    private BluetoothServerSocket server;
    private BluetoothSocket socket;
    private boolean closed;

    MirrorRadio(Context context) { adapter = MirrorBluetooth.adapter(context); }
    boolean available(boolean receive, String address) {
        return adapter != null && adapter.isEnabled() && (receive || (!address.isEmpty()
            && adapter.getRemoteDevice(address).getBondState() == BluetoothDevice.BOND_BONDED));
    }
    void open(boolean receive, String address, UUID uuid) throws IOException {
        BluetoothSocket channel;
        if (receive) {
            BluetoothServerSocket listening = adapter.listenUsingRfcommWithServiceRecord("Momo Notes",uuid);
            synchronized (this) {
                if (closed) { listening.close(); throw new IOException("Radio closed"); }
                server = listening;
            }
            channel = listening.accept();
        } else channel = adapter.getRemoteDevice(address).createRfcommSocketToServiceRecord(uuid);
        synchronized (this) {
            if (closed) { channel.close(); throw new IOException("Radio closed"); }
            socket = channel;
            if (server != null) { server.close(); server = null; }
        }
        if (!receive) channel.connect();
        if (channel.getRemoteDevice().getBondState() != BluetoothDevice.BOND_BONDED)
            throw new IOException("Phone is not paired in Android");
    }
    InputStream input() throws IOException { return socket.getInputStream(); }
    OutputStream output() throws IOException { return socket.getOutputStream(); }
    @Override public synchronized void close() {
        closed = true;
        try { if (server != null) server.close(); } catch (IOException ignored) {}
        try { if (socket != null) socket.close(); } catch (IOException ignored) {}
    }
}
