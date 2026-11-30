import java.lang.management.ManagementFactory;
import java.lang.ref.Reference;
import java.util.ArrayList;
import java.util.HashMap;

// Synthetic object graph: N entries of HashMap<String, Val> + ArrayList<Val>, each Val holding
// 2 refs, an int, a long, a short String and a small byte[]. Retained heap measured after System.gc().
public class MemGraph {
    static final class Val {
        final int id; final long ts; final String name; final Val prev; final Object tag; final byte[] payload;
        Val(int id, long ts, String name, Val prev, Object tag, byte[] payload) { this.id = id; this.ts = ts; this.name = name; this.prev = prev; this.tag = tag; this.payload = payload; }
    }

    static long used() throws InterruptedException {
        for (int i = 0; i < 3; i++) { System.gc(); Thread.sleep(200); }
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }

    public static void main(String[] a) throws Exception {
        int n = Integer.parseInt(a[0]);
        Object[] tags = new Object[16]; for (int i = 0; i < 16; i++) tags[i] = "tag-" + i;
        long before = used();
        HashMap<String, Val> map = new HashMap<>();
        ArrayList<Val> list = new ArrayList<>();
        Val prev = null;
        for (int i = 0; i < n; i++) {
            Val v = new Val(i, 1_700_000_000_000L + i, "n" + (i % 100_000), prev, tags[i & 15], new byte[16 + (i % 3) * 8]);
            map.put("cust-" + i, v); list.add(v); prev = (i % 8 == 0) ? null : v;
        }
        long after = used();
        System.out.printf("MEM entries=%d retainedBytes=%d bytesPerEntry=%.1f%n", n, after - before, (after - before) / (double) n);
        Reference.reachabilityFence(map); Reference.reachabilityFence(list);
    }
}
