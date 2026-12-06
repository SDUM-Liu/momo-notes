package io.github.sdumliu.momonotes;

import android.content.Context;
import java.io.*;
import java.net.*;
import java.util.UUID;

/** Emulator-only substitute for the paired RFCOMM byte stream, connected through an ADB test proxy. */
final class MirrorRadio implements Closeable {
    private ServerSocket listener;
    private Socket socket;
    private boolean closed;
    MirrorRadio(Context unused) {}
    boolean available(boolean receive,String address) { return true; }
    void open(boolean receive,String address,UUID uuid) throws IOException {
        Socket connection;
        if (receive) {
            ServerSocket local = new ServerSocket();
            synchronized (this) {
                if (closed) { local.close(); throw new IOException(); }
                listener = local;
                listener.setReuseAddress(true);
                listener.bind(new InetSocketAddress("127.0.0.1",18882));
            }
            connection = local.accept();
        } else connection = new Socket();
        synchronized (this) {
            if (closed) { connection.close(); throw new IOException(); }
            socket = connection;
            if (listener != null) { listener.close(); listener = null; }
        }
        if (!receive) connection.connect(new InetSocketAddress("127.0.0.1",18880),2000);
    }
    InputStream input() throws IOException { return socket.getInputStream(); }
    OutputStream output() throws IOException { return socket.getOutputStream(); }
    public synchronized void close() {
        closed = true;
        try { if (socket != null) socket.close(); } catch (IOException ignored) {}
        try { if (listener != null) listener.close(); } catch (IOException ignored) {}
    }
}
