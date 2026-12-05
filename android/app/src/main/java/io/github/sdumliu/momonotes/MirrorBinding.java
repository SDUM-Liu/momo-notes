package io.github.sdumliu.momonotes;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyStore;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import org.json.JSONObject;

final class MirrorBinding {
    static final long INVITE_MS = 10 * 60_000L;
    final String role, owner, join, room, ownPublic, ownPrivate, remote;
    final long expires;

    private MirrorBinding(JSONObject o) throws Exception {
        role = o.getString("role"); owner = o.getString("owner"); join = o.getString("join"); room = o.getString("room");
        ownPublic = o.getString("pub"); ownPrivate = o.getString("priv"); remote = o.getString("remote");
        expires = o.getLong("expires");
    }
    boolean receiver() { return role.equals("receive"); }
    static MirrorBinding create(String code) throws Exception {
        JSONObject o = new JSONObject();
        KeyPair keys = MirrorKeys.identity();
        o.put("pub", MirrorKeys.encode(keys.getPublic().getEncoded())).put("priv", MirrorKeys.encode(keys.getPrivate().getEncoded()));
        if (code == null) {
            String owner = MirrorKeys.hex(MirrorKeys.random(32));
            o.put("role","receive").put("owner",owner).put("join",MirrorKeys.hex(MirrorKeys.random(32)))
                .put("room",MirrorKeys.hash(owner)).put("remote","").put("expires",System.currentTimeMillis() + INVITE_MS);
        } else {
            String[] p = code.trim().split("\\.", -1);
            if (p.length != 4 || !p[0].equals("momonotify1") || !p[1].matches("[0-9a-f]{64}") ||
                    !p[2].matches("[0-9a-f]{64}") || !p[3].matches("[A-Za-z0-9_-]{110,140}"))
                throw new IllegalArgumentException("请使用接收手机的通知配对码");
            MirrorKeys.channel(o.getString("priv"), p[3]);
            o.put("role","send").put("owner","").put("room",p[1]).put("join",p[2]).put("remote",p[3]).put("expires",0);
        }
        return new MirrorBinding(o);
    }
    boolean inviting() { return receiver() && remote.isEmpty() && System.currentTimeMillis() < expires; }
    String code() { return inviting() ? "momonotify1." + room + "." + join + "." + ownPublic : ""; }
    String auth() throws Exception { return receiver() ? "host." + owner + "." + MirrorKeys.hash(join) : "join." + join; }
    JSONObject json() throws Exception {
        return new JSONObject().put("role",role).put("owner",owner).put("room",room).put("join",join)
            .put("pub",ownPublic).put("priv",ownPrivate).put("remote",remote).put("expires",expires);
    }
    MirrorBinding bind(String peer) throws Exception { return new MirrorBinding(json().put("remote",peer)); }

    private static AtomicFile file(Context c) { return new AtomicFile(new File(c.getNoBackupFilesDir(), "notification-pair")); }
    private static SecretKey key() throws Exception {
        String alias = "momo-notification-binding-v1";
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore"); ks.load(null);
        if (ks.containsAlias(alias)) return (SecretKey)ks.getKey(alias,null);
        KeyGenerator gen = KeyGenerator.getInstance("AES","AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return gen.generateKey();
    }
    static synchronized MirrorBinding load(Context c) throws Exception {
        AtomicFile f = file(c);
        byte[] data;
        try { data = f.readFully(); } catch (FileNotFoundException missing) { return null; }
        return new MirrorBinding(new JSONObject(MirrorKeys.open(key(),"binding",new String(data,StandardCharsets.US_ASCII))));
    }
    synchronized void save(Context c) throws Exception {
        AtomicFile f = file(c);
        byte[] data = MirrorKeys.seal(key(),"binding",json().toString()).getBytes(StandardCharsets.US_ASCII);
        FileOutputStream out = f.startWrite();
        try { out.write(data); f.finishWrite(out); } catch (IOException err) { f.failWrite(out); throw err; }
    }
    static void clear(Context c) { file(c).delete(); }
}

