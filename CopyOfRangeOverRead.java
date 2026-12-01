import java.util.Arrays;
import java.util.concurrent.locks.LockSupport;

// Run with:
// java -XX:+UnlockExperimentalVMOptions -XX:+UseEpsilonGC -Xms256m -Xmx258m
//      -XX:-EpsilonElasticTLAB -XX:TLABSize=4m -XX:-ResizeTLAB
//      -XX:ObjectAlignmentInBytes=16 CopyOfRangeOverRead.java
//
// The filler thread uses up the committed Epsilon heap so that src (a byte[13], 32 bytes
// with 16-byte alignment) is the last object before the uncommitted (PROT_NONE) part of the heap.
// The copier thread then calls the C2-compiled f(src) = Arrays.copyOfRange(src, 8, 13).
public class CopyOfRangeOverRead {
    static byte[] f(byte[] b) { return Arrays.copyOfRange(b, 8, 13); }
    static byte[] callOnce(byte[] b) { return f(b); }

    static final long MB = 1L << 20;
    static final Object[] HOLD = new Object[256];
    static volatile boolean copierReady;
    static volatile byte[] src;
    static volatile long freeBefore, freeAfter;
    static volatile Object keep;
    static long sink;

    public static void main(String[] args) throws Exception {
        Thread copier = new Thread(CopyOfRangeOverRead::copier, "copier");
        copier.start();
        while (!copierReady) LockSupport.parkNanos(1_000_000);
        Thread filler = new Thread(CopyOfRangeOverRead::filler, "filler");
        filler.start();
        copier.join();
        System.exit(0);
    }

    static void copier() {
        byte[] warm = new byte[13];
        for (int i = 0; i < 300_000; i++) sink += f(warm).length;
        LockSupport.parkNanos(700_000_000L);          // let C2 finish compiling f()
        for (int i = 0; i < 300_000; i++) sink += f(warm).length;
        // Take a fresh TLAB so this thread's own allocations still fit after the heap is full.
        Runtime rt = Runtime.getRuntime();
        long f0 = rt.freeMemory();
        for (int k = 0; k < 1000; k++) {
            keep = new byte[16 * 1024];
            long f1 = rt.freeMemory();
            if (f0 - f1 >= MB) break;
            f0 = f1;
        }
        copierReady = true;
        while (src == null) LockSupport.parkNanos(100_000);
        System.out.println("free before src=" + freeBefore + ", after src=" + freeAfter
                + (freeAfter == 0 ? " (src is the last object in the committed heap)" : " (placement failed, rerun)"));
        byte[] d = callOnce(src);
        System.out.println("f() returned " + Arrays.toString(d) + " (no crash)");
    }

    static void filler() {
        Runtime rt = Runtime.getRuntime();
        long srcSize = 32;                            // byte[13]: 16-byte header + 13, rounded to 16
        int n = 0;
        while (true) {
            long rem = rt.freeMemory() - srcSize;
            if (rem <= 4 * MB + 64) break;
            long chunk = rem > 72 * MB ? 64 * MB : rem;
            HOLD[n++] = new byte[(int) (chunk - 16)];
        }
        freeBefore = rt.freeMemory();
        byte[] s = new byte[13];
        freeAfter = rt.freeMemory();
        for (int j = 0; j < 13; j++) s[j] = (byte) j;
        src = s;
        LockSupport.parkNanos(Long.MAX_VALUE);
    }
}
