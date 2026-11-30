import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.util.Arrays;
import com.sun.management.HotSpotDiagnosticMXBean;
import sun.misc.Unsafe;

// Same detection logic as the colleague's OverRead.java (poc-src). Only change: the object
// alignment is read from the running VM instead of a -Dalign property, and the output line
// carries a few more counters. Nonzero padding in the new byte[5] = bytes C2 copied from
// past the end of the 13-byte source (the next object's mark word, typically 0x01).
public class OverRead2 {
    static Object[] SINK = new Object[1024];
    static final Unsafe U;
    static { try { Field f = Unsafe.class.getDeclaredField("theUnsafe"); f.setAccessible(true); U = (Unsafe) f.get(null); } catch (Exception e) { throw new RuntimeException(e); } }
    static final long BASE = U.arrayBaseOffset(byte[].class);
    static final int ALIGN = Integer.parseInt(ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class)
            .getVMOption("ObjectAlignmentInBytes").getValue());
    // data area of a byte[5] = object size rounded up to the alignment, minus the header
    static final int DATA_AREA = (int) (((BASE + 5 + ALIGN - 1) / ALIGN) * ALIGN - BASE);

    // Same shape as TLS13Authenticator.acquireAuthenticationBytes: copyOfRange(block, 8, 13)
    static byte[] f(byte[] block) { return Arrays.copyOfRange(block, 8, 13); }

    public static void main(String[] a) {
        long leaks = 0, leaksAll = 0, runs = 0, sample = 0, first = -1;
        for (int i = 0; i < 2_000_000; i++) {
            byte[] src = new byte[13];
            long[] neighbour = new long[] { 0x4141414141414141L };   // lands right after src in the TLAB
            for (int j = 0; j < 13; j++) src[j] = (byte) (0x10 + j);
            SINK[i & 1023] = src; SINK[(i + 512) & 1023] = neighbour;
            byte[] dst = f(src);
            long pad = 0;
            for (int k = 5; k < DATA_AREA; k++) pad |= (U.getByte(dst, BASE + k) & 0xffL) << (8 * (k - 5));
            runs++;
            if (pad != 0) { leaksAll++; if (first < 0) first = i; }
            if (pad != 0 && i > 1_000_000) { leaks++; sample = pad; }
            if (neighbour[0] != 0x4141414141414141L) throw new AssertionError();
            for (int k = 0; k < 5; k++) if (dst[k] != (byte) (0x18 + k)) throw new AssertionError("bad copy");
        }
        System.out.printf("RESULT align=%d base=%d dataArea=%d runs=%d leaksAfterWarmup=%d leaksTotal=%d firstLeakIter=%d sample=0x%016x%n",
            ALIGN, BASE, DATA_AREA, runs, leaks, leaksAll, first, sample);
    }
}
