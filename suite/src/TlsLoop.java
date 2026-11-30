import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.security.KeyStore;
import javax.net.ssl.*;

// In-process TLS 1.3 loopback: client SSLEngine wraps application data, server SSLEngine unwraps it.
// Every record goes through TLS13Authenticator.acquireAuthenticationBytes on both sides
// (GcmWriteCipher.encrypt and GcmReadCipher.decrypt, AES-GCM).
//   check <ks> <recordSize> <seconds>
//   perf  <ks> <recordSize> <warmIters> <measIters> <iterMillis> <cfg> <fork>
public class TlsLoop {
    final SSLEngine client, server;
    final ByteBuffer cOut, cNet, sIn, sNet, cIn, empty = ByteBuffer.allocate(0);

    TlsLoop(String ks, int recordSize) throws Exception {
        KeyStore k = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(ks)) { k.load(in, "changeit".toCharArray()); }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance("SunX509"); kmf.init(k, "changeit".toCharArray());
        TrustManagerFactory tmf = TrustManagerFactory.getInstance("PKIX"); tmf.init(k);
        SSLContext ctx = SSLContext.getInstance("TLSv1.3"); ctx.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
        client = ctx.createSSLEngine("localhost", 443); client.setUseClientMode(true);
        server = ctx.createSSLEngine(); server.setUseClientMode(false);
        for (SSLEngine e : new SSLEngine[] { client, server }) {
            e.setEnabledProtocols(new String[] { "TLSv1.3" });
            e.setEnabledCipherSuites(new String[] { "TLS_AES_128_GCM_SHA256" });
        }
        int pkt = client.getSession().getPacketBufferSize(), app = client.getSession().getApplicationBufferSize();
        cOut = ByteBuffer.allocate(recordSize); for (int i = 0; i < recordSize; i++) cOut.put((byte) i); cOut.flip();
        cNet = ByteBuffer.allocate(pkt * 2); sNet = ByteBuffer.allocate(pkt * 4);
        sIn = ByteBuffer.allocate(app * 2); cIn = ByteBuffer.allocate(app * 4);
        handshake();
    }

    static void tasks(SSLEngine e) { Runnable r; while ((r = e.getDelegatedTask()) != null) r.run(); }

    void handshake() throws Exception {
        client.beginHandshake(); server.beginHandshake();
        for (int i = 0; i < 200; i++) {
            client.wrap(empty, cNet); tasks(client);
            server.wrap(empty, sNet); tasks(server);
            cNet.flip(); sNet.flip();
            client.unwrap(sNet, cIn); tasks(client);
            server.unwrap(cNet, sIn); tasks(server);
            cNet.compact(); sNet.compact(); cIn.clear(); sIn.clear();
            if (i > 10 && client.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
                    && server.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
                    && cNet.position() == 0 && sNet.position() == 0) break;
        }
        if (!client.getSession().getProtocol().equals("TLSv1.3")) throw new IllegalStateException(client.getSession().getProtocol());
    }

    // one record client -> server; returns plaintext bytes delivered
    int oneRecord() throws Exception {
        cOut.rewind();
        SSLEngineResult r = client.wrap(cOut, cNet);
        if (r.getStatus() != SSLEngineResult.Status.OK) throw new IllegalStateException("wrap " + r);
        cNet.flip();
        int got = 0;
        while (cNet.hasRemaining()) {
            SSLEngineResult u = server.unwrap(cNet, sIn);
            if (u.getStatus() != SSLEngineResult.Status.OK) throw new IllegalStateException("unwrap " + u);
            got += u.bytesProduced();
        }
        cNet.clear(); sIn.clear();
        return got;
    }

    double run(long millis) throws Exception {
        long bytes = 0, t0 = System.nanoTime(), t, end = t0 + millis * 1_000_000L;
        do { for (int i = 0; i < 16; i++) bytes += oneRecord(); t = System.nanoTime(); } while (t < end);
        return bytes / ((t - t0) / 1e9) / 1e6;
    }

    public static void main(String[] a) throws Exception {
        TlsLoop t = new TlsLoop(a[1], Integer.parseInt(a[2]));
        String cs = t.client.getSession().getCipherSuite(), pr = t.client.getSession().getProtocol();
        if (a[0].equals("check")) {
            double mbps = t.run(Long.parseLong(a[3]) * 1000);
            String res = String.format("RESULT tls check protocol=%s suite=%s recordSize=%s MB_s=%.1f%n", pr, cs, a[2], mbps);
            System.out.print(res);
            if (a.length > 4) java.nio.file.Files.writeString(java.nio.file.Path.of(a[4]), res);
        } else {
            int warm = Integer.parseInt(a[3]), meas = Integer.parseInt(a[4]); long ms = Long.parseLong(a[5]);
            for (int i = 0; i < warm; i++) System.out.printf("PERF bench=tls_%s cfg=%s fork=%s iter=%d val=%.2f unit=MB_s warmup=1%n", a[2], a[6], a[7], -1 - i, t.run(ms));
            for (int i = 0; i < meas; i++) System.out.printf("PERF bench=tls_%s cfg=%s fork=%s iter=%d val=%.2f unit=MB_s protocol=%s suite=%s%n", a[2], a[6], a[7], i, t.run(ms), pr, cs);
        }
    }
}
