import java.lang.reflect.Field;
import java.util.Arrays;
import sun.misc.Unsafe;

// Proof: C2 compiles Arrays.copyOfRange(src, 8, 13) into a new byte[5] as a copy of the
// destination's whole aligned data area. With -XX:ObjectAlignmentInBytes=16 that area is
// 16 bytes, so C2 reads 8 bytes past the end of the 13-byte source object.
// We see the stray bytes in the destination's padding (invisible to normal Java code).
public class OverRead {
    static Object[] SINK = new Object[1024];
    static final Unsafe U;
    static { try { Field f = Unsafe.class.getDeclaredField("theUnsafe"); f.setAccessible(true); U = (Unsafe) f.get(null); } catch (Exception e) { throw new RuntimeException(e); } }
    static final long BASE = U.arrayBaseOffset(byte[].class);
    // data area of a byte[5] = object size rounded up to the alignment, minus the header
    static final int ALIGN = Integer.getInteger("align", 8);
    static final int DATA_AREA = (int) (((BASE + 5 + ALIGN - 1) / ALIGN) * ALIGN - BASE);

    // Same shape as TLS13Authenticator.acquireAuthenticationBytes: copyOfRange(block, 8, 13)
    static byte[] f(byte[] block) { return Arrays.copyOfRange(block, 8, 13); }

    public static void main(String[] a) {
        int align = U.addressSize() == 8 ? (int) (U.arrayIndexScale(byte[].class)) : 0;
        long leaks = 0, runs = 0; long sample = 0;
        for (int i = 0; i < 2_000_000; i++) {
            byte[] src = new byte[13];
            long[] neighbour = new long[] { 0x4141414141414141L };   // lands right after src in the TLAB
            for (int j = 0; j < 13; j++) src[j] = (byte) (0x10 + j);
            SINK[i & 1023] = src; SINK[(i + 512) & 1023] = neighbour;
            byte[] dst = f(src);
            // Bytes past dst's 5 real elements, up to 16 bytes of data area. Normally zero.
            long pad = 0;
            for (int k = 5; k < DATA_AREA; k++) pad |= (U.getByte(dst, BASE + k) & 0xffL) << (8 * (k - 5));
            runs++;
            byte b8 = U.getByte(dst, BASE + 8);   // = src data[16]: 3 bytes past src's 13 elements
            if (pad != 0 && i > 1_000_000) { leaks++; sample = pad; }
            if (neighbour[0] != 0x4141414141414141L) throw new AssertionError();
        }
        System.out.printf("alignment=%s  runs=%d  dst-padding-nonzero(after warmup)=%d  sample=0x%016x%n",
            ALIGN + " dataArea=" + DATA_AREA, runs, leaks, sample);
    }
}
