import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;

// Tiny throughput harness (no JMH): one benchmark per JVM fork, warm-up + measured iterations,
// results escape into SINK so C2 cannot scalar-replace the allocations.
//   Bench <name> <warmIters> <measIters> <iterMillis> <cfg> <fork>
public class Bench {
    static final Object[] SINK = new Object[1024];
    static int idx;
    static byte[][] SRC;
    static String STR;
    static byte[] UTF8;
    static final Object O = new Object();

    interface Op { void run(); }

    static Op op(String name) {
        String kind = name.substring(0, name.indexOf('_'));
        int n = Integer.parseInt(name.substring(name.indexOf('_') + 1));
        switch (kind) {
            case "copyOfRange": {   // TLS shape: new byte[n] from offset 8 to the end of the source
                SRC = new byte[8][]; for (int i = 0; i < 8; i++) { SRC[i] = new byte[n + 8]; Arrays.fill(SRC[i], (byte) i); }
                return () -> { int i = idx++; SINK[i & 1023] = Arrays.copyOfRange(SRC[i & 7], 8, 8 + n); };
            }
            case "copyOf": {        // truncating copy: new byte[n] + arraycopy from 0
                SRC = new byte[8][]; for (int i = 0; i < 8; i++) { SRC[i] = new byte[n + 8]; Arrays.fill(SRC[i], (byte) i); }
                return () -> { int i = idx++; SINK[i & 1023] = Arrays.copyOf(SRC[i & 7], n); };
            }
            case "clone": {
                SRC = new byte[8][]; for (int i = 0; i < 8; i++) { SRC[i] = new byte[n]; Arrays.fill(SRC[i], (byte) i); }
                return () -> { int i = idx++; SINK[i & 1023] = SRC[i & 7].clone(); };
            }
            case "arrayListGrow":
                return () -> { ArrayList<Object> l = new ArrayList<>(); for (int k = 0; k < n; k++) l.add(O); SINK[idx++ & 1023] = l; };
            case "stringBuilder":
                return () -> { int i = idx++; StringBuilder sb = new StringBuilder();
                    sb.append("invoice ").append(i).append(" customer=").append(i * 31 % 9973).append(" amount=")
                      .append(i % 100000).append('.').append(i % 100).append(" currency=NOK status=OPEN due=2026-12-31 ref=")
                      .append(Integer.toHexString(i)).append(" note=ok");
                    SINK[i & 1023] = sb.toString(); };
            case "utf8RoundTrip": {
                StringBuilder sb = new StringBuilder();
                while (sb.length() < n) sb.append("Faktura for blåbær og rømme, kunde Ærlig Øvrebø AS, beløp 1234,50 kr. ");
                STR = sb.substring(0, n);
                return () -> { int i = idx++; byte[] b = STR.getBytes(StandardCharsets.UTF_8); SINK[i & 1023] = new String(b, StandardCharsets.UTF_8); };
            }
            default: throw new IllegalArgumentException(name);
        }
    }

    static double iter(Op o, long millis) {
        long ops = 0, t0 = System.nanoTime(), t, end = t0 + millis * 1_000_000L;
        do { for (int k = 0; k < 100; k++) o.run(); ops += 100; t = System.nanoTime(); } while (t < end);
        return (double) (t - t0) / ops;
    }

    public static void main(String[] a) {
        Op o = op(a[0]);
        int warm = Integer.parseInt(a[1]), meas = Integer.parseInt(a[2]); long ms = Long.parseLong(a[3]);
        for (int i = 0; i < warm; i++) System.out.printf("PERF bench=%s cfg=%s fork=%s iter=%d val=%.3f unit=ns_op warmup=1%n", a[0], a[4], a[5], -1 - i, iter(o, ms));
        for (int i = 0; i < meas; i++) System.out.printf("PERF bench=%s cfg=%s fork=%s iter=%d val=%.3f unit=ns_op%n", a[0], a[4], a[5], i, iter(o, ms));
    }
}
