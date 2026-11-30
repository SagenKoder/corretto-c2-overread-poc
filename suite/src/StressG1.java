import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;
import com.sun.management.HotSpotDiagnosticMXBean;
import sun.misc.Unsafe;

// G1 "natural heap edge" stress: N threads keep a churning live set of byte[13] blocks (so they get
// copied into survivor/old regions by G1), the live set oscillates between LOW and HIGH bytes so G1
// commits and uncommits regions, and all threads constantly call copyOfRange(block, 8, 13) on random
// live blocks (same shape as TLS13Authenticator.acquireAuthenticationBytes). A crash happens only if a
// block ends exactly at the end of committed heap and is copied from before G1 moves it.
//   StressG1 <seconds> <highGB> <lowGB> <periodSec>
public class StressG1 {
    static final Unsafe U;
    static { try { Field f = Unsafe.class.getDeclaredField("theUnsafe"); f.setAccessible(true); U = (Unsafe) f.get(null); } catch (Exception e) { throw new RuntimeException(e); } }
    static final int BASE = U.arrayBaseOffset(byte[].class);
    static final HotSpotDiagnosticMXBean HS = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
    static final int ALIGN = Integer.parseInt(HS.getVMOption("ObjectAlignmentInBytes").getValue());
    static final boolean COOPS = Boolean.parseBoolean(HS.getVMOption("UseCompressedOops").getValue());
    static final int DATA_AREA = (BASE + 5 + ALIGN - 1) / ALIGN * ALIGN - BASE;

    static byte[] f(byte[] block) { return Arrays.copyOfRange(block, 8, 13); }

    static volatile int target;          // live blocks per thread
    static volatile boolean stop;
    static final AtomicLong CALLS = new AtomicLong(), LEAKS = new AtomicLong(), BAD = new AtomicLong(), LIVE = new AtomicLong();

    static byte[] block(int i) {
        byte[] b = new byte[13];
        b[8] = 0x17; b[9] = 3; b[10] = 3; b[11] = (byte) (i >> 8); b[12] = (byte) i;
        return b;
    }

    static void worker(byte[][] tab, long seed) {
        int live = 0; long x = seed | 1, calls = 0, leaks = 0, bad = 0;
        while (!stop) {
            int t = target;
            if (live < t) { int e = Math.min(t, live + 4096); while (live < e) { tab[live] = block(live); live++; } }
            else if (live > t) { int e = Math.max(t, live - 65536); while (live > e) tab[--live] = null; }
            if (live == 0) { Thread.onSpinWait(); continue; }
            for (int k = 0; k < 64; k++) { x ^= x << 13; x ^= x >>> 7; x ^= x << 17; int i = (int) ((x >>> 1) % live); tab[i] = block(i); }
            for (int k = 0; k < 4096; k++) {
                x ^= x << 13; x ^= x >>> 7; x ^= x << 17;
                byte[] b = tab[(int) ((x >>> 1) % live)];
                byte[] r = f(b);
                if (r[0] != 0x17 || r[1] != 3) bad++;
                if (DATA_AREA > 8 && U.getLong(r, (long) BASE + 8) != 0) leaks++;   // over-read visible in padding
                calls++;
            }
            if ((calls & 0xFFFFF) < 4096) { CALLS.addAndGet(calls); LEAKS.addAndGet(leaks); BAD.addAndGet(bad); calls = leaks = bad = 0; }
        }
        CALLS.addAndGet(calls); LEAKS.addAndGet(leaks); BAD.addAndGet(bad); LIVE.addAndGet(live);
    }

    public static void main(String[] a) throws Exception {
        long secs = Long.parseLong(a[0]);
        double highGB = Double.parseDouble(a[1]), lowGB = Double.parseDouble(a[2]);
        long period = Long.parseLong(a[3]) * 1000;
        int n = Runtime.getRuntime().availableProcessors();
        long perBlock = (BASE + 13 + ALIGN - 1) / ALIGN * ALIGN + (COOPS ? 4 : 8);
        int high = (int) Math.min(Integer.MAX_VALUE - 16, (long) (highGB * (1L << 30) / perBlock / n));
        int low = (int) ((long) (lowGB * (1L << 30)) / perBlock / n);
        System.out.printf("STRESS threads=%d align=%d coops=%b bytesPerBlock=%d highPerThread=%d lowPerThread=%d explicitGC=%s%n",
            n, ALIGN, COOPS, perBlock, high, low, HS.getVMOption("DisableExplicitGC").getValue().equals("false"));
        byte[][][] tabs = new byte[n][][];
        Thread[] ts = new Thread[n];
        for (int i = 0; i < n; i++) { tabs[i] = new byte[high][]; final byte[][] t = tabs[i]; final long s = 0x9E3779B97F4A7C15L * (i + 1); ts[i] = new Thread(() -> worker(t, s), "w" + i); }
        target = high;
        for (Thread t : ts) t.start();
        long t0 = System.currentTimeMillis(), next = t0, cycleStart = t0; boolean hi = true;
        while (System.currentTimeMillis() - t0 < secs * 1000) {
            long now = System.currentTimeMillis();
            if (hi && now - cycleStart > period * 55 / 100) { hi = false; target = low; Thread.sleep(3000); System.gc(); }
            else if (!hi && now - cycleStart > period) { hi = true; target = high; cycleStart = now; }
            if (now >= next) {
                MemoryUsage h = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
                System.out.printf("t=%ds phase=%s usedMB=%d committedMB=%d calls=%d leakCalls=%d badCopies=%d%n", (now - t0) / 1000, hi ? "HIGH" : "LOW",
                    h.getUsed() >> 20, h.getCommitted() >> 20, CALLS.get(), LEAKS.get(), BAD.get());
                next += 10_000;
            }
            Thread.sleep(200);
        }
        stop = true;
        for (Thread t : ts) t.join();
        System.out.printf("STRESSRESULT seconds=%d calls=%d leakCalls=%d badCopies=%d crash=no%n", secs, CALLS.get(), LEAKS.get(), BAD.get());
    }
}
