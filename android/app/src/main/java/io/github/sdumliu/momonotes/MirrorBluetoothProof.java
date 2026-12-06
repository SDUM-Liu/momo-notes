package io.github.sdumliu.momonotes;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import javax.crypto.SecretKey;

/** Authenticate the notification pairing before replacing an already-working Internet route. */
final class MirrorBluetoothProof {
    private static String nonce() { return MirrorKeys.encode(MirrorKeys.random(24)); }

    static void client(DataInputStream in, DataOutputStream out, String pub, String priv,
                       String receiver, String invite) throws Exception {
        SecretKey key = MirrorKeys.channel(priv,receiver);
        String challenge = nonce();
        out.writeUTF(pub); out.writeUTF(challenge); out.flush();
        String proof = MirrorKeys.open(key,"bt-receiver-v1",in.readUTF());
        if (!proof.startsWith(challenge + ".") || proof.length() != 65) throw new IOException("Bluetooth identity mismatch");
        out.writeUTF(MirrorKeys.seal(key,"bt-sender-v1",proof + "." + invite)); out.flush();
        if (!challenge.equals(MirrorKeys.open(key,"bt-ready-v1",in.readUTF()))) throw new IOException("Bluetooth confirmation failed");
    }

    static String server(DataInputStream in, DataOutputStream out, String priv,
                         String expected, String invite) throws Exception {
        String pub = in.readUTF(), challenge = in.readUTF();
        if (!pub.matches("[A-Za-z0-9_-]{110,140}") || (!expected.isEmpty() && !expected.equals(pub))
                || !challenge.matches("[A-Za-z0-9_-]{32}")) throw new IOException("Unknown Bluetooth peer");
        SecretKey key = MirrorKeys.channel(priv,pub);
        String proof = challenge + "." + nonce();
        out.writeUTF(MirrorKeys.seal(key,"bt-receiver-v1",proof)); out.flush();
        if (!(proof + "." + invite).equals(MirrorKeys.open(key,"bt-sender-v1",in.readUTF())))
            throw new IOException("Bluetooth invitation mismatch");
        out.writeUTF(MirrorKeys.seal(key,"bt-ready-v1",challenge)); out.flush();
        return pub;
    }
}
