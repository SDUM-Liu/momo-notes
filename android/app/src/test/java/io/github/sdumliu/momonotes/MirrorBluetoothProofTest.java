package io.github.sdumliu.momonotes;

import org.junit.Test;
import java.io.*;
import java.net.*;
import java.security.KeyPair;
import java.util.concurrent.*;
import static org.junit.Assert.*;

public class MirrorBluetoothProofTest {
    private void exchange(boolean sameInvite, boolean samePeer) throws Exception {
        KeyPair receiver = MirrorKeys.identity(), sender = MirrorKeys.identity();
        String senderPub = MirrorKeys.encode(sender.getPublic().getEncoded());
        String receiverPub = MirrorKeys.encode(receiver.getPublic().getEncoded());
        try (ServerSocket listener = new ServerSocket(0,1,InetAddress.getLoopbackAddress())) {
            ExecutorService worker = Executors.newSingleThreadExecutor();
            try {
                Future<String> result = worker.submit(() -> {
                    try (Socket link = listener.accept()) {
                        link.setSoTimeout(3000);
                        return MirrorBluetoothProof.server(new DataInputStream(link.getInputStream()),new DataOutputStream(link.getOutputStream()),
                            MirrorKeys.encode(receiver.getPrivate().getEncoded()),samePeer ? senderPub : receiverPub,"invite");
                    }
                });
                try (Socket link = new Socket(listener.getInetAddress(),listener.getLocalPort())) {
                    link.setSoTimeout(3000);
                    MirrorBluetoothProof.client(new DataInputStream(link.getInputStream()),new DataOutputStream(link.getOutputStream()),
                        senderPub,MirrorKeys.encode(sender.getPrivate().getEncoded()),receiverPub,sameInvite ? "invite" : "another");
                    assertEquals(senderPub,result.get(3,TimeUnit.SECONDS));
                }
            } finally { worker.shutdownNow(); }
        }
    }
    @Test public void authenticatesBothPhones() throws Exception { exchange(true,true); }
    @Test(expected=EOFException.class) public void rejectsDifferentInvite() throws Exception { exchange(false,true); }
    @Test(expected=IOException.class) public void rejectsDifferentSender() throws Exception { exchange(true,false); }
}
