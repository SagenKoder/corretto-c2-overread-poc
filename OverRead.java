import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.util.Arrays;
import com.sun.management.HotSpotDiagnosticMXBean;
import sun.misc.Unsafe;

// Shows that C2 reads past the end of the source array in Arrays.copyOfRange(byte[13], 8, 13)
// when -XX:ObjectAlignmentInBytes=16.
//
// C2 copies the destination's whole aligned data area (16 bytes for a byte[5] with 16-byte
// alignment) instead of the 5 bytes asked for. The last 8 of those bytes come from past the end
// of the source object. They land in the destination's padding, which Java code cannot see,
// so we read the padding with Unsafe. With correct code the padding is always zero.
public class OverRead {
    static final Unsafe U;
    static { try { Field f = Unsafe.class.getDeclaredField("theUnsafe"); f.setAccessible(true); U = (Unsafe) f.get(null); } catch (Exception e) { throw new RuntimeException(e); } }
    static final long BASE = U.arrayBaseOffset(byte[].class);
    static final int ALIGN = Integer.parseInt(ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class)
            .getVMOption("ObjectAlignmentInBytes").getValue());
    // Data area of a byte[5]: object size rounded up to the alignment, minus the header.
    static final int DATA_AREA = (int) (((BASE + 5 + ALIGN - 1) / ALIGN) * ALIGN - BASE);
    static final int ITERATIONS = 2_000_000, WARMUP = 1_000_000;
    static final Object[] SINK = new Object[1024];   // keeps src alive, so it is a real heap object

    // The same copy as sun.security.ssl.Authenticator$TLS13Authenticator.acquireAuthenticationBytes.
    static byte[] f(byte[] block) { return Arrays.copyOfRange(block, 8, 13); }

    public static void main(String[] a) {
        long leaks = 0, sample = 0;
        for (int i = 0; i < ITERATIONS; i++) {
            byte[] src = new byte[13];
            long[] neighbour = { 0x4141414141414141L };   // allocated right after src
            for (int j = 0; j < 13; j++) src[j] = (byte) (0x10 + j);
            SINK[i & 1023] = src; SINK[(i + 512) & 1023] = neighbour;
            byte[] dst = f(src);
            for (int j = 0; j < 5; j++) if (dst[j] != src[8 + j]) throw new AssertionError("wrong copy");
            long pad = 0;
            for (int k = 5; k < DATA_AREA; k++) pad |= (U.getByte(dst, BASE + k) & 0xffL) << (8 * (k - 5));
            if (pad != 0 && i >= WARMUP) { leaks++; sample = pad; }
        }
        System.out.printf("ObjectAlignmentInBytes=%d: %d of %d calls after warm-up had non-zero padding%s -> %s%n",
            ALIGN, leaks, ITERATIONS - WARMUP, leaks == 0 ? "" : String.format(" (sample 0x%016x)", sample),
            leaks == 0 ? "OK" : "OVER-READ");
    }
}
