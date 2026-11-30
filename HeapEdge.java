import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.locks.LockSupport;
import com.sun.management.HotSpotDiagnosticMXBean;
import sun.misc.Unsafe;

// Places a byte[13] as the very last object of the committed Epsilon heap, then lets a thread
// with C2-compiled f() (= Arrays.copyOfRange(block, 8, 13)) copy from it.
// Run with: -XX:+UnlockExperimentalVMOptions -XX:+UseEpsilonGC -Xms256m -Xmx258m
//   -XX:-EpsilonElasticTLAB -XX:TLABSize=4m -XX:-ResizeTLAB   (tail of 2 MB stays reserved, PROT_NONE)
// Why it is deterministic (EpsilonHeap::allocate_work / allocate_new_tlab, JDK 25):
//  - fillers > EpsilonMaxTLABSize (4 MB) never use a TLAB and are bump-allocated at the shared top;
//  - the 4 MB TLAB request of the last small allocation is larger than all unused space
//    (32 bytes + 2 MB tail), so Epsilon refuses to expand, the TLAB refill fails, and the byte[13]
//    is bump-allocated outside any TLAB at the shared top = last 32 bytes before the uncommitted tail.
//  - Runtime.freeMemory() (= committed - used) is checked: 32 before, 0 after the byte[13].
public class HeapEdge {
    static final Unsafe U;
    static { try { Field f = Unsafe.class.getDeclaredField("theUnsafe"); f.setAccessible(true); U = (Unsafe) f.get(null); } catch (Exception e) { throw new RuntimeException(e); } }
    static final int BASE = U.arrayBaseOffset(byte[].class);
    static final int OBASE = U.arrayBaseOffset(Object[].class);
    static final int ALIGN = Integer.parseInt(ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class)
            .getVMOption("ObjectAlignmentInBytes").getValue());
    static final int DATA_AREA = (int) (((BASE + 5 + ALIGN - 1) / ALIGN) * ALIGN - BASE);
    static final long MB = 1L << 20;
    static long size(long len) { return (BASE + len + ALIGN - 1) / ALIGN * ALIGN; }

    static byte[] f(byte[] block) { return Arrays.copyOfRange(block, 8, 13); }
    static byte[] finalCall(byte[] b) { return f(b); }   // runs once, interpreted -> enters f's own nmethod

    static volatile int phase;          // 1 = copier warm, 2 = block placed, 3 = copier done
    static volatile byte[] handoff;
    static final Object[] HOLD = new Object[256];
    static final Object[] ADDR = new Object[1];
    static volatile long freeBefore = -1, freeAfter = -1, srcNarrow = -1, fillers, err;
    static volatile Object keep;
    static long sink;

    static void out(String s) { System.out.println(s); System.out.flush(); }

    public static void main(String[] args) throws Exception {
        Runtime rt = Runtime.getRuntime();
        out("HeapEdge align=" + ALIGN + " byteBase=" + BASE + " size(byte[13])=" + size(13) + " size(byte[5])=" + size(5)
            + " dataArea(byte[5])=" + DATA_AREA + " maxMemory=" + rt.maxMemory() + " totalMemory=" + rt.totalMemory() + " free=" + rt.freeMemory());
        Thread b = new Thread(HeapEdge::copier, "copier");
        b.start();
        while (phase != 1) LockSupport.parkNanos(1_000_000);
        Thread c = new Thread(HeapEdge::filler, "filler");
        c.start();
        while (phase != 3) LockSupport.parkNanos(1_000_000);
        c.join(); b.join();
    }

    static void copier() {
        Runtime rt = Runtime.getRuntime();
        byte[] warm = new byte[13];
        for (int j = 0; j < 13; j++) warm[j] = (byte) (0x10 + j);
        for (int i = 0; i < 300_000; i++) { byte[] d = f(warm); sink += d[4]; }
        LockSupport.parkNanos(700_000_000L);   // let the C2 compile of f() finish
        for (int i = 0; i < 300_000; i++) { byte[] d = f(warm); sink += d[4]; }
        LockSupport.parkNanos(300_000_000L);
        out("copier: warm-up done (" + sink + "), free=" + rt.freeMemory());
        // Make sure this thread holds a fresh 4 MB TLAB, so its byte[5] and later printing fit in it.
        long f0 = rt.freeMemory(); int k = 0;
        while (k < 1000) { keep = new byte[16 * 1024]; k++; long f1 = rt.freeMemory(); if (f0 - f1 >= MB) break; f0 = f1; }
        phase = 1;
        while (handoff == null) LockSupport.parkNanos(100_000);
        byte[] src = handoff;
        report(src);
        out("copier: calling f(src) now");
        byte[] d = finalCall(src);           // align 16 + ReduceBulkZeroing: reads src+24..src+39 -> faults at src+32
        long pad = 0;
        for (int i = 5; i < DATA_AREA; i++) pad |= (U.getByte(d, (long) BASE + i) & 0xffL) << (8 * (i - 5));
        out("copier: f() RETURNED (no crash). dst=" + Arrays.toString(d) + " dstPadding=0x" + Long.toHexString(pad));
        phase = 3;
    }

    static void filler() {
        Runtime rt = Runtime.getRuntime();
        long s13 = size(13);
        int n = 0;
        while (true) {
            long rem = rt.freeMemory() - s13;
            if (rem <= 0) break;
            long chunk = rem > 72 * MB ? 64 * MB : rem;
            if (chunk <= 4 * MB + 64) { err = rem; break; }
            HOLD[n++] = new byte[(int) (chunk - BASE)];
        }
        fillers = n;
        freeBefore = rt.freeMemory();
        byte[] src = new byte[13];
        freeAfter = rt.freeMemory();
        for (int j = 0; j < 13; j++) src[j] = (byte) (0x10 + j);
        ADDR[0] = src;
        srcNarrow = U.getInt(ADDR, (long) OBASE) & 0xffffffffL;
        phase = 2;
        handoff = src;
        while (phase != 3) LockSupport.parkNanos(1_000_000);
    }

    static void report(byte[] src) {
        long addr = srcNarrow;   // 32-bit (unscaled) compressed oops mode: narrow oop == address
        out("placement: fillers=" + fillers + " err=" + err + " freeBefore=" + freeBefore + " freeAfter=" + freeAfter
            + " src@0x" + Long.toHexString(addr) + " srcEnd=0x" + Long.toHexString(addr + size(13)));
        out("PLACEMENT " + ((freeBefore == size(13) && freeAfter == 0) ? "OK (byte[13] took the last " + size(13) + " committed bytes)" : "NOT-AT-EDGE"));
        try {
            List<String> maps = Files.readAllLines(Path.of("/proc/self/maps"));
            for (int i = 0; i < maps.size(); i++) {
                String[] r = maps.get(i).split(" ")[0].split("-");
                long lo = Long.parseUnsignedLong(r[0], 16), hi = Long.parseUnsignedLong(r[1], 16);
                if (addr >= lo && addr < hi) {
                    out("maps: " + maps.get(i) + "   <- contains src");
                    if (i + 1 < maps.size()) out("maps: " + maps.get(i + 1) + "   <- next mapping");
                    out("src end 0x" + Long.toHexString(addr + size(13)) + (addr + size(13) == hi ? " == end of this mapping" : " != end of mapping 0x" + Long.toHexString(hi)));
                }
            }
        } catch (Exception e) { out("maps: " + e); }
    }
}
