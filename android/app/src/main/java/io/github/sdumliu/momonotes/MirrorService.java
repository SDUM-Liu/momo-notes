package io.github.sdumliu.momonotes;

import android.app.*;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.*;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.*;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import java.util.LinkedHashMap;
import java.util.Iterator;
import java.util.concurrent.TimeUnit;
import javax.crypto.SecretKey;
import okhttp3.*;
import org.json.JSONObject;

/** One foreground connection. All protocol and binding transitions run on the main looper. */
public final class MirrorService extends Service implements MirrorBluetooth.Events {
    static final String STATUS = "notification-link", MESSAGES = "phone-messages", STOP = "momo.notification.UNPAIR";
    private static final int SERVICE_ID = 941;
    static MirrorService live;
    final Handler handler = new Handler(Looper.getMainLooper());
    final OkHttpClient network = new OkHttpClient.Builder().connectTimeout(15,TimeUnit.SECONDS)
        .pingInterval(25,TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build();
    private MirrorBinding binding;
    private WebSocket socket;
    private MirrorBluetooth bluetooth;
    private String bluetoothPeer = "";
    private final Runnable tryRadio = this::startBluetooth;
    private long radioBackoff = 5000;
    private final BroadcastReceiver radioChanges = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (bluetooth == null) { radioBackoff = 5000; startBluetooth(); }
        }
    };
    private long backoff = 1500, sequence;
    private String peer = "", senderKey = "", challenge = "", session = "";
    private SecretKey transportKey;
    private boolean previouslyConnected;
    private boolean receipts;
    private PowerManager.WakeLock recoveryCpu;
    private long lastRecovery = -300000;
    private PendingIntent wakeRetry;
    private boolean wakeScheduled;
    private final BroadcastReceiver wakeReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            wakeScheduled = false;
            if (binding != null && socket == null) { recoveryWindow(); connect(); }
        }
    };
    private final LinkedHashMap<String,QueuedNotification> outbox = new LinkedHashMap<>();
    private static final class QueuedNotification {
        final String source;
        final JSONObject message;
        String sentSession = "";
        final long time = SystemClock.elapsedRealtime();
        QueuedNotification(String source, JSONObject message) { this.source = source; this.message = message; }
    }
    String status = "正在连接通知服务", pending = "";
    private final Runnable retry = this::connect;
    private final Runnable helloRetry = this::sendHello;
    private ConnectivityManager connectivity;
    private Network activeNetwork;
    private final ConnectivityManager.NetworkCallback networks = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network next) {
            if (next.equals(activeNetwork)) return;
            activeNetwork = next;
            if (usingBluetooth()) return;
            resetSocket();
            backoff = 1500;
            connect();
        }
        @Override public void onLost(Network old) {
            if (!old.equals(activeNetwork)) return;
            activeNetwork = null;
            if (usingBluetooth()) return;
            resetSocket();
            if (binding != null) state("网络已断开，联网后会自动恢复通知互联");
        }
        @Override public void onBlockedStatusChanged(Network n, boolean blocked) {
            if (!blocked && n.equals(activeNetwork) && socket == null) connect();
        }
    };

    static void start(Context c) { c.startForegroundService(new Intent(c, MirrorService.class)); }
    static void unpair(Context c) {
        MirrorBinding.clear(c);
        c.getSharedPreferences("mirror-bluetooth",MODE_PRIVATE).edit().clear().apply();
        if (live != null) live.shutdownLink();
        c.stopService(new Intent(c,MirrorService.class));
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        for (android.service.notification.StatusBarNotification n : nm.getActiveNotifications())
            if ("momo-mirror".equals(n.getTag())) nm.cancel(n.getTag(), n.getId());
    }
    static void channels(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(STATUS,"手机通知互联状态",NotificationManager.IMPORTANCE_LOW));
        nm.createNotificationChannel(new NotificationChannel(MESSAGES,"另一台手机的消息",NotificationManager.IMPORTANCE_DEFAULT));
    }
    private Notification indicator() {
        PendingIntent stop = PendingIntent.getService(this,0,new Intent(this,MirrorService.class).setAction(STOP),PendingIntent.FLAG_IMMUTABLE);
        PendingIntent open = PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class),PendingIntent.FLAG_IMMUTABLE);
        return new NotificationCompat.Builder(this,STATUS).setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(binding != null && !binding.receiver() ? "桃桃 · 正在共享所选应用通知" : "桃桃 · 手机通知接收")
            .setContentText(status).setContentIntent(open).setOnlyAlertOnce(true).setOngoing(true)
            .addAction(0,"停止并解绑",stop).build();
    }
    private void state(String value) {
        status = usingBluetooth() ? "蓝牙直连 · " + value
            : socket != null && !session.isEmpty() ? "互联网 · " + value : value;
        if (BuildConfig.DEBUG) android.util.Log.d("MomoMirror",value);
        getSystemService(NotificationManager.class).notify(SERVICE_ID,indicator());
    }
    @Override public void onCreate() {
        super.onCreate(); live = this; channels(this);
        recoveryCpu = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"MomoNotes:mirror-reconnect");
        recoveryCpu.setReferenceCounted(false);
        String action = getPackageName() + ".MIRROR_RETRY";
        ContextCompat.registerReceiver(this,wakeReceiver,new IntentFilter(action),ContextCompat.RECEIVER_NOT_EXPORTED);
        IntentFilter radioEvents = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
        radioEvents.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        ContextCompat.registerReceiver(this,radioChanges,radioEvents,ContextCompat.RECEIVER_EXPORTED);
        wakeRetry = PendingIntent.getBroadcast(this,0,new Intent(action).setPackage(getPackageName()),PendingIntent.FLAG_IMMUTABLE);
    }
    private void recoveryWindow() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastRecovery < 300000 || recoveryCpu.isHeld()) return;
        lastRecovery = now;
        recoveryCpu.acquire(45000);
    }
    private void connected() {
        if (recoveryCpu.isHeld()) recoveryCpu.release();
        getSystemService(AlarmManager.class).cancel(wakeRetry);
        wakeScheduled = false;
    }
    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent != null && STOP.equals(intent.getAction())) { unpair(this); return START_NOT_STICKY; }
        try {
            binding = MirrorBinding.load(this);
            startForeground(SERVICE_ID,indicator());
            if (binding == null || !getSystemService(NotificationManager.class).areNotificationsEnabled()) {
                stopSelf(); return START_NOT_STICKY;
            }
            if (connectivity == null) {
                ConnectivityManager manager = getSystemService(ConnectivityManager.class);
                activeNetwork = manager.getActiveNetwork();
                manager.registerDefaultNetworkCallback(networks,handler);
                connectivity = manager;
            }
            if (socket == null) connect();
            startBluetooth();
            return START_STICKY;
        } catch (Exception e) { stopSelf(); return START_NOT_STICKY; }
    }
    MirrorBinding currentBinding() { return binding; }
    private boolean usingBluetooth() { return !bluetoothPeer.isEmpty(); }
    void startBluetooth() {
        handler.removeCallbacks(tryRadio);
        if (binding == null || bluetooth != null || !MirrorBluetooth.permitted(this)) return;
        String address = getSharedPreferences("mirror-bluetooth",MODE_PRIVATE).getString(binding.room,"");
        try {
            MirrorRadio radio = new MirrorRadio(this);
            if (radio.available(binding.receiver(),address)) {
                bluetooth = new MirrorBluetooth(handler,this,radio);
                bluetooth.start(binding,address);
                return;
            }
        } catch (SecurityException denied) { return; }
        if (!binding.receiver() && address.isEmpty()) return;
        handler.postDelayed(tryRadio,30000);
    }
    void bluetoothChanged() {
        if (bluetooth != null) { bluetooth.close(); closed(bluetooth); }
        startBluetooth();
    }
    @Override public void opened(MirrorBluetooth link, String identity) {
        if (link != bluetooth || binding == null) return;
        if (binding.remote.isEmpty() ? !binding.inviting() : !binding.remote.equals(identity)) { link.close(); return; }
        resetSocket();
        radioBackoff = 5000;
        bluetoothPeer = identity;
        handle("{\"kind\":\"ready\"}");
    }
    @Override public void packet(MirrorBluetooth link, String packet) {
        if (link != bluetooth || !usingBluetooth()) return;
        try {
            if (!bluetoothPeer.equals(new JSONObject(packet).optString("pub"))) return;
            handle(new JSONObject().put("kind","data").put("peer","bluetooth").put("packet",packet).toString());
        } catch (Exception malformed) { link.close(); }
    }
    @Override public void closed(MirrorBluetooth link) {
        if (link != bluetooth) return;
        bluetooth = null;
        if (usingBluetooth()) {
            bluetoothPeer = ""; clearSession(); backoff = 1500;
            recoveryWindow(); connect();
        }
        if (binding != null) {
            handler.postDelayed(tryRadio,radioBackoff);
            radioBackoff = Math.min(radioBackoff * 2,60000);
        }
    }
    private void cancelTransport() {
        if (usingBluetooth()) bluetooth.close();
        else if (socket != null) socket.cancel();
    }
    @Override public IBinder onBind(Intent intent) { return null; }

    private void clearSession() {
        handler.removeCallbacks(helloRetry);
        peer = senderKey = challenge = session = pending = ""; transportKey = null; sequence = 0; receipts = false;
    }
    private void resetSocket() {
        handler.removeCallbacks(retry);
        WebSocket old = socket;
        socket = null;
        clearSession();
        if (old != null) old.cancel();
    }
    private void sendHello() {
        handler.removeCallbacks(helloRetry);
        if ((!usingBluetooth() && socket == null) || challenge.isEmpty() || !session.isEmpty()) return;
        try {
            send(new JSONObject().put("type","hello").put("challenge",challenge));
        } catch (Exception e) { cancelTransport(); return; }
        handler.postDelayed(helloRetry,15000);
    }
    private void connect() {
        if (binding == null || socket != null || usingBluetooth()) return;
        handler.removeCallbacks(retry);
        try {
            state("正在连接通知服务");
            Request req = new Request.Builder().url(BuildConfig.NOTIFICATION_RELAY + "/v1/" + binding.room)
                .header("Sec-WebSocket-Protocol","momo-sync-v1, " + binding.auth()).build();
            socket = network.newWebSocket(req,new WebSocketListener() {
                @Override public void onMessage(WebSocket ws, String text) {
                    if (text.length() <= 32768) handler.post(() -> { if (ws == socket) handle(text); });
                }
                @Override public void onFailure(WebSocket ws, Throwable e, Response response) {
                    int code = response == null ? 0 : response.code();
                    handler.post(() -> {
                        if (ws != socket || binding == null) return;
                        String reason = !binding.receiver() && code == 503 ? "接收手机尚未连上通知服务，正在重试"
                            : !binding.receiver() && code == 403 ? "接收端未接受此配对码，请核对是否为当前通知配对码"
                            : "无法连接通知服务，正在重试";
                        lost(ws,reason);
                    });
                }
                @Override public void onClosing(WebSocket ws, int code, String reason) { ws.close(code,null); handler.post(() -> lost(ws)); }
                @Override public void onClosed(WebSocket ws, int code, String reason) { handler.post(() -> lost(ws)); }
            });
        } catch (Exception e) { lost(socket); }
    }
    private void lost(WebSocket ws) {
        lost(ws,"连接中断，正在等待另一台手机在线并重连");
    }
    private void lost(WebSocket ws, String reason) {
        if (ws != socket || binding == null) return;
        socket = null; clearSession(); state(reason);
        recoveryWindow();
        if (!wakeScheduled) {
            getSystemService(AlarmManager.class).setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime()+60000,wakeRetry);
            wakeScheduled = true;
        }
        handler.removeCallbacks(retry); handler.postDelayed(retry,backoff);
        backoff = Math.min(30000,backoff * 2);
    }
    private void send(JSONObject data) throws Exception {
        JSONObject packet = new JSONObject().put("pub",binding.ownPublic).put("box",MirrorKeys.seal(transportKey,
            binding.receiver() ? "receiver" : "sender",data.toString()));
        if (usingBluetooth()) {
            if (!bluetooth.send(packet.toString())) throw new java.io.IOException("Bluetooth disconnected");
            return;
        }
        JSONObject frame = new JSONObject().put("kind","data").put("packet",packet.toString());
        if (binding.receiver()) frame.put("peer",peer);
        if (socket == null || !socket.send(frame.toString())) throw new java.io.IOException("Connection closed");
    }
    private void handle(String text) {
        try {
            JSONObject frame = new JSONObject(text);
            String kind = frame.getString("kind");
            if (kind.equals("ready")) {
                backoff = 1500;
                if (binding.receiver()) { state("已上线，等待发送手机连接"); return; }
                transportKey = MirrorKeys.channel(binding.ownPrivate,binding.remote);
                challenge = MirrorKeys.encode(MirrorKeys.random(24));
                sendHello();
                state("配对请求已发送，请在接收手机核对校验码并点「两端校验码一致，允许配对」"); return;
            }
            String from = frame.optString("peer");
            if (kind.equals("leave") && from.equals(peer)) { clearSession(); state("等待发送手机重新连接"); return; }
            if (!kind.equals("data")) return;
            JSONObject packet = new JSONObject(frame.getString("packet"));
            String pub = packet.getString("pub");
            if (!pub.matches("[A-Za-z0-9_-]{110,140}") || (!binding.remote.isEmpty() && !binding.remote.equals(pub))) return;
            if (binding.receiver() && !peer.isEmpty() && !from.equals(peer)) return;
            if (binding.receiver() && binding.remote.isEmpty() && !binding.inviting()) return;
            SecretKey key = transportKey != null && (!binding.receiver() || pub.equals(senderKey)) ?
                transportKey : MirrorKeys.channel(binding.ownPrivate,pub);
            JSONObject data = new JSONObject(MirrorKeys.open(key,binding.receiver() ? "sender" : "receiver",packet.getString("box")));
            String type = data.getString("type");
            if (binding.receiver() && type.equals("hello") && peer.isEmpty()) {
                String nonce = data.getString("challenge");
                if (!nonce.matches("[A-Za-z0-9_-]{32}")) return;
                peer = from; senderKey = pub; challenge = nonce; transportKey = key;
                if (!binding.remote.isEmpty()) acknowledge();
                else { pending = fingerprint(pub); state("请打开设备同步，核对两端校验码"); }
            } else if (binding.receiver() && type.equals("hello") && from.equals(peer) && !session.isEmpty()
                    && challenge.equals(data.optString("challenge"))) {
                sendAcknowledgement();
            } else if (!binding.receiver() && type.equals("ack") && challenge.equals(data.getString("challenge")) && session.isEmpty()) {
                String nonce = data.getString("session");
                if (!nonce.matches("[A-Za-z0-9_-]{32}")) return;
                handler.removeCallbacks(helloRetry);
                session = nonce; state("已连接，正在共享所选应用的新通知");
                receipts = data.optBoolean("receipts"); previouslyConnected = true; flushOutbox(); connected();
            } else if (!binding.receiver() && type.equals("delivered") && !session.isEmpty() && session.equals(data.optString("session"))) {
                String id = data.optString("id");
                QueuedNotification item = outbox.get(id);
                if (item != null && session.equals(item.sentSession) && item.message.optLong("seq") == data.getLong("seq")) outbox.remove(id);
            } else if (binding.receiver() && !binding.remote.isEmpty() && type.equals("message") && !session.isEmpty()
                    && session.equals(data.getString("session")) && data.getLong("seq") > sequence) {
                sequence = data.getLong("seq"); display(data);
                send(new JSONObject().put("type","delivered").put("session",session).put("seq",sequence).put("id",data.getString("id")));
            }
        } catch (Exception ignored) { /* Malformed or unauthenticated frames never reach Android notifications. */ }
    }
    static String fingerprint(String pub) throws Exception { return MirrorKeys.hash(pub).substring(0,8).toUpperCase(java.util.Locale.ROOT); }
    void approve(String digits) throws Exception {
        if (binding == null || !binding.inviting() || pending.isEmpty() || !pending.equals(digits))
            throw new IllegalStateException("配对请求已失效，请重新连接");
        MirrorBinding pinned = binding.bind(senderKey);
        pinned.save(this); binding = pinned; pending = ""; acknowledge();
    }
    private void acknowledge() throws Exception {
        session = MirrorKeys.encode(MirrorKeys.random(24)); sequence = 0;
        sendAcknowledgement();
        connected();
        state("已连接，正在接收另一台手机的新通知");
    }
    private void sendAcknowledgement() throws Exception {
        send(new JSONObject().put("type","ack").put("session",session).put("challenge",challenge).put("receipts",true));
    }
    void forward(String pkg, String id, String label, String title, String body) {
        if (binding == null || binding.receiver() || !previouslyConnected || !MirrorListener.allowed(this,pkg)
                || !MirrorListener.access(this)) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (!nm.areNotificationsEnabled() || nm.getNotificationChannel(STATUS).getImportance() == NotificationManager.IMPORTANCE_NONE) return;
        try {
            String key = MirrorKeys.hash(id);
            JSONObject message = new JSONObject().put("type","message").put("id",key)
                .put("app",label).put("title",title).put("body",body);
            outbox.remove(key);
            outbox.put(key,new QueuedNotification(pkg,message));
            if (BuildConfig.DEBUG && session.isEmpty()) android.util.Log.d("MomoMirror","Notification queued during disconnect");
            if (outbox.size() > 32) outbox.remove(outbox.keySet().iterator().next());
            flushOutbox();
        } catch (Exception ignored) { }
    }
    private void flushOutbox() {
        if (session.isEmpty() || (!usingBluetooth() && socket == null)) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (!MirrorListener.access(this) || !nm.areNotificationsEnabled()
                || nm.getNotificationChannel(STATUS).getImportance() == NotificationManager.IMPORTANCE_NONE) {
            outbox.clear(); return;
        }
        Iterator<QueuedNotification> entries = outbox.values().iterator();
        while (entries.hasNext()) {
            QueuedNotification item = entries.next();
            if (SystemClock.elapsedRealtime() - item.time <= 300000 && MirrorListener.allowed(this,item.source)) {
                if (session.equals(item.sentSession)) continue;
                try {
                    send(item.message.put("session",session).put("seq",++sequence));
                    item.sentSession = session;
                    if (BuildConfig.DEBUG) android.util.Log.d("MomoMirror","Notification submitted");
                    if (receipts) continue;
                }
                catch (Exception closed) { cancelTransport(); return; }
            }
            entries.remove();
        }
    }
    private void display(JSONObject data) throws Exception {
        String id = data.getString("id");
        if (!id.matches("[a-f0-9]{64}")) return;
        String title = data.getString("title"), body = data.getString("body"), app = data.getString("app");
        if (title.length() > 240 || body.length() > 1500 || app.length() > 100) return;
        Notification n = new NotificationCompat.Builder(this,MESSAGES).setSmallIcon(R.drawable.ic_launcher_foreground)
            .setSubText("来自另一台手机 · " + app).setContentTitle(title.isEmpty() ? app : title).setContentText(body)
            .setStyle(new NotificationCompat.BigTextStyle().bigText(body)).setOnlyAlertOnce(true).setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).build();
        getSystemService(NotificationManager.class).notify("momo-mirror",id.hashCode(),n);
    }
    private void shutdownLink() {
        if (bluetooth != null) bluetooth.close();
        bluetooth = null; bluetoothPeer = "";
        connected();
        binding = null; previouslyConnected = false; outbox.clear(); resetSocket(); handler.removeCallbacksAndMessages(null);
    }
    @Override public void onDestroy() {
        unregisterReceiver(radioChanges);
        unregisterReceiver(wakeReceiver);
        if (connectivity != null) connectivity.unregisterNetworkCallback(networks);
        shutdownLink(); live = null; network.dispatcher().executorService().shutdown();
        super.onDestroy();
    }
}

