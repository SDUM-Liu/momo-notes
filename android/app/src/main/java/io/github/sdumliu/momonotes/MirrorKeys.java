package io.github.sdumliu.momonotes;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.*;
import java.util.Base64;
import javax.crypto.*;
import javax.crypto.spec.*;

final class MirrorKeys {
    private static final SecureRandom RANDOM = new SecureRandom();

    static String encode(byte[] bytes) { return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }
    static byte[] decode(String text) { return Base64.getUrlDecoder().decode(text); }
    static byte[] random(int size) { byte[] b = new byte[size]; RANDOM.nextBytes(b); return b; }
    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder();
        for (byte b : bytes) out.append(Character.forDigit((b & 255) >>> 4, 16)).append(Character.forDigit(b & 15, 16));
        return out.toString();
    }
    static String hash(String value) throws GeneralSecurityException {
        return hex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }
    static KeyPair identity() throws GeneralSecurityException {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp256r1"));
        return gen.generateKeyPair();
    }
    static SecretKey channel(String privateKey, String peer) throws GeneralSecurityException {
        KeyFactory ec = KeyFactory.getInstance("EC");
        KeyAgreement dh = KeyAgreement.getInstance("ECDH");
        dh.init(ec.generatePrivate(new PKCS8EncodedKeySpec(decode(privateKey))));
        dh.doPhase(ec.generatePublic(new X509EncodedKeySpec(decode(peer))), true);
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update("momo-notifications-v1".getBytes(StandardCharsets.UTF_8));
        return new SecretKeySpec(digest.digest(dh.generateSecret()), "AES");
    }
    static String seal(SecretKey key, String direction, String text) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key);
        cipher.updateAAD(direction.getBytes(StandardCharsets.UTF_8));
        byte[] encrypted = cipher.doFinal(text.getBytes(StandardCharsets.UTF_8));
        return encode(ByteBuffer.allocate(12 + encrypted.length).put(cipher.getIV()).put(encrypted).array());
    }
    static String open(SecretKey key, String direction, String packet) throws GeneralSecurityException {
        byte[] data = decode(packet);
        if (data.length < 28) throw new GeneralSecurityException("Short packet");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, data, 0, 12));
        cipher.updateAAD(direction.getBytes(StandardCharsets.UTF_8));
        return new String(cipher.doFinal(data, 12, data.length - 12), StandardCharsets.UTF_8);
    }
}

