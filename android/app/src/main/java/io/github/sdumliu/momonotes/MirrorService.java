package io.github.sdumliu.momonotes;

import android.app.*;
import android.content.*;
import android.os.*;
import androidx.core.app.NotificationCompat;
import java.util.concurrent.TimeUnit;
import javax.crypto.SecretKey;
import okhttp3.*;
import org.json.JSONObject;

/** One foreground connection. All protocol and binding transitions run on the main looper. */
public final class MirrorService extends Service {
    static final String STATUS = "notification-link", MESSAGES = "phone-messages", STOP = "momo.notification.UNPAIR";
    private static final int SERVICE_ID = 941;
    static MirrorService live;
    final Handler handler = new Handler(Looper.getMainLooper());
    final OkHttpClient network = new OkHttpClient.Builder().connectTimeout(15,TimeUnit.SECONDS)
        .pingInterval(25,TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build();
    private MirrorBinding binding;
    private WebSocket socket;
    private long backoff = 1500, sequence;
    private String peer = "", senderKey = "", challenge = "", session = "";
    private SecretKey transportKey;
    String status = "正在连接通知服务", pending = "";
    private final Runnable retry = this::connect;

    static void start(Context c) { c.startForegroundService(new Intent(c, MirrorService.class)); }
    static void unpair(Context c) {
        MirrorBinding.clear(c);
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
        status = value;
        getSystemService(NotificationManager.class).notify(SERVICE_ID,indicator());
    }
    @Override public void onCreate() { super.onCreate(); live = this; channels(this); }
    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent != null && STOP.equals(intent.getAction())) { unpair(this); return START_NOT_STICKY; }
        try {
            binding = MirrorBinding.load(this);
            startForeground(SERVICE_ID,indicator());
            if (binding == null || !getSystemService(NotificationManager.class).areNotificationsEnabled()) {
                stopSelf(); return START_NOT_STICKY;
            }
            if (socket == null) connect();
            return START_STICKY;
        } catch (Exception e) { stopSelf(); return START_NOT_STICKY; }
    }
    MirrorBinding currentBinding() { return binding; }
    @Override public IBinder onBind(Intent intent) { return null; }

    private void clearSession() {
        peer = senderKey = challenge = session = pending = ""; transportKey = null; sequence = 0;
    }
    private void connect() {
        if (binding == null || socket != null) return;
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
        handler.removeCallbacks(retry); handler.postDelayed(retry,backoff);
        backoff = Math.min(30000,backoff * 2);
    }
    private void send(JSONObject data) throws Exception {
        JSONObject packet = new JSONObject().put("pub",binding.ownPublic).put("box",MirrorKeys.seal(transportKey,
            binding.receiver() ? "receiver" : "sender",data.toString()));
        JSONObject frame = new JSONObject().put("kind","data").put("packet",packet.toString());
        if (binding.receiver()) frame.put("peer",peer);
        if (socket != null) socket.send(frame.toString());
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
                send(new JSONObject().put("type","hello").put("challenge",challenge));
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
            } else if (!binding.receiver() && type.equals("ack") && challenge.equals(data.getString("challenge")) && session.isEmpty()) {
                String nonce = data.getString("session");
                if (!nonce.matches("[A-Za-z0-9_-]{32}")) return;
                session = nonce; state("已连接，正在共享所选应用的新通知");
            } else if (binding.receiver() && !binding.remote.isEmpty() && type.equals("message") && !session.isEmpty()
                    && session.equals(data.getString("session")) && data.getLong("seq") > sequence) {
                sequence = data.getLong("seq"); display(data);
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
        send(new JSONObject().put("type","ack").put("session",session).put("challenge",challenge));
        state("已连接，正在接收另一台手机的新通知");
    }
    void forward(String pkg, String id, String label, String title, String body) {
        if (binding == null || binding.receiver() || session.isEmpty() || socket == null || !MirrorListener.allowed(this,pkg)
                || !MirrorListener.access(this)) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (!nm.areNotificationsEnabled() || nm.getNotificationChannel(STATUS).getImportance() == NotificationManager.IMPORTANCE_NONE) return;
        try {
            send(new JSONObject().put("type","message").put("session",session).put("seq",++sequence)
                .put("id",MirrorKeys.hash(id)).put("app",label).put("title",title).put("body",body));
        } catch (Exception ignored) { }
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
        binding = null; clearSession(); handler.removeCallbacksAndMessages(null);
        WebSocket old = socket; socket = null; if (old != null) old.cancel();
    }
    @Override public void onDestroy() {
        shutdownLink(); live = null; network.dispatcher().executorService().shutdown();
        super.onDestroy();
    }
}

