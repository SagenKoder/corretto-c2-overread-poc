# C2 over-read reproduction on m7a.4xlarge and m8a.4xlarge (2026-11-30)

Both test machines ran Corretto 25.0.5.1.2 on Amazon Linux 2023 (EC2, 2026-11-30, about 8 minutes of runtime) with `suite/run-all.sh`.

## Change type

`-XX:-ReduceBulkZeroing` is a **workaround**. It avoids the root cause, a HotSpot C2 bug in `PhaseMacroExpand::generate_block_arraycopy`, by switching off the faulty compiler path. The root-cause fix is a JDK change, requested through the Corretto/OpenJDK bug report.

## CPU and copy routine

| | m7a.4xlarge | m8a.4xlarge |
|---|---|---|
| CPU | AMD EPYC 9R14 (Zen 4, family 25 model 17, the same microcode 0xa10115b as the crashed production host) | AMD EPYC 9R45 (Zen 5, family 26 model 2) |
| JVM | UseAVX=3, MaxVectorSize=64 | UseAVX=3, MaxVectorSize=64 |
| `jlong_disjoint_arraycopy` stub | 1926 bytes, AVX-512 masked (the same size as in the production hs_err) | 1926 bytes, AVX-512 masked |
| Faulting instruction in the crash test | `62 f1 fe aa 6f`, an EVEX/AVX-512 masked vmovdqu64 | the same |
| Registers at the crash | RDI = src+24, RDX = 2 (the same as the production crash) | the same |

## Over-read (how many JVM runs leaked; 2 million calls per run)

The main runs use our flags: `-Xms1g -Xmx35g -XX:+UseG1GC -XX:ObjectAlignmentInBytes=16 -XX:+DisableExplicitGC -XX:-OmitStackTraceInFastThrow`.

| Config | m7a (Zen 4) | m8a (Zen 5) |
|---|---|---|
| Our flags, copy as its own method (4 variants) | 20/20 runs, every call after warm-up leaked | 20/20 |
| Our flags, copy inlined (4 variants) | 3/20 runs; 11/20 leaked at least once | 1/20; 8/20 at least once |
| Our flags + `-XX:-ReduceBulkZeroing` (8 variants) | **0/40 runs, 0 leaked calls** | **0/40, 0 leaked calls** |
| `-Xint` | 0/3 | 0/3 |
| 8-byte alignment at 35g, 31g and 32g | 0/72 | 0/72 |

Compressed oops:
- on with 16-byte alignment at 35g, and with -RBZ added (zero-based);
- off with 8-byte alignment at 35g and at 32g;
- on with 8-byte alignment at 31g.

## Forced crash (the byte[13] is the last object before uncommitted PROT_NONE heap)

| Config | m7a | m8a |
|---|---|---|
| 16-byte alignment, 4 variants | 10/12 crashed: SIGSEGV SEGV_ACCERR at the end of the array, in `StubRoutines::jlong_disjoint_arraycopy`. The other runs leaked without crashing. | 9/12 crashed, same frame |
| 8-byte alignment | 0/6 | 0/6 |
| 16-byte alignment + `-XX:-ReduceBulkZeroing` | **0/6, destination padding 0** | **0/6, destination padding 0** |

## Speed: our flags (A) vs A + `-XX:-ReduceBulkZeroing` (D)

Three forks per cell, 95% CI. With n=3 these numbers are rough.

| Benchmark | m7a (app server CPU) D/A | m8a D/A |
|---|---|---|
| copyOf / copyOfRange, 5–64 bytes | +0 to +6%, all within noise | −2.6% to +8% |
| copyOf / copyOfRange, 1 KB | −18% to −26%, D faster | +3% to +4% |
| copyOf / copyOfRange, 64 KB | −7% to −13%, D faster | +16% to +18%, D slower |
| clone 16 B / 1 KB | +15% / −20% | −1% / +2% |
| ArrayList grow to 1000 | −8%, D faster | −18%, D faster |
| StringBuilder, UTF-8 round trip | +1% / −1.5% | −0.6% / +3% |
| TLS 1.3 loopback, 1 KB / 16 KB records | +1.9% / −0.1%, within noise | +5.2% (D faster) / −0.7% |

On the app servers' CPU (Zen 4) there is no consistent slowdown, and several copy paths are faster with the flag. On Zen 5, large-array copies are 16–18% slower. TLS throughput is unchanged on both.

The local runs on an AVX2 host are in [RESULTS-local.md](RESULTS-local.md). A natural G1 crash with prod-like flags was also seen there, in 2 of 2 runs, with no crash when the flag was added.
