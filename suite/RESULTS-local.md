# C2 over-read in `Arrays.copyOfRange(byte[13], 8, 13)` with `-XX:ObjectAlignmentInBytes=16`: local reproduction

> Lab notes from an independent local reproduction (AVX2 host). The EC2 runs on the production CPU are in [RESULTS-ec2.md](RESULTS-ec2.md). The short version is in the top-level README.

Date: 2026-11-30.
- Everything below ran **on this machine only**: docker containers on this host, no servers, no AWS, no Slack.
- JVM: Corretto **25.0.5.1.2**. `java -version` shows "Corretto-25.0.5.1.2 (build 25.0.5.1+2-LTS)", from the `amazoncorretto:25.0.5` image and from the corretto.aws tarball (sha256 8d2be3f0…9644).
- Suite sources: `suite/run-all.sh`, `suite/src/` and `HeapEdge.java` (repo root). Raw logs are not published; paths to `logs/` below refer to the original run.

## Bottom line

> **`-XX:-ReduceBulkZeroing` is a WORKAROUND, not a fix.**
> - It avoids the C2 bug by switching off the one C2 optimisation whose source read is sized by the *destination's* rounded object size (`generate_block_arraycopy`).
> - The real fix has to be a HotSpot C2 change: bound the block copy by the copy length or by the source object, not by the destination's `AllocSize`. That needs a bug report to Corretto/OpenJDK.
> - I found no matching JBS issue (section C).

1. **Over-read, prod flags** (`-Xms1g -Xmx35g -XX:+UseG1GC -XX:ObjectAlignmentInBytes=16 -XX:+DisableExplicitGC -XX:-OmitStackTraceInFastThrow`).
   - The TLS shape (f() compiled with `block`'s length unknown) leaks in **80/80** JVM runs, on 999,999 of 1,000,000 post-warm-up calls each.
   - **With `-XX:-ReduceBulkZeroing`: 0/160 runs, and 0 leaked calls out of 320M**, warm-up included.
   - `-Xint`: 0/10. All 8-byte-alignment configs (35g/31g/32g): 0/240.
2. **Crash, forced heap edge** (Epsilon; the byte[13] is the last object before a reserved, PROT_NONE tail).
   - align16: **36/36 crashed**, every one SIGSEGV SEGV_ACCERR in `v ~StubRoutines::jlong_disjoint_arraycopy`, si_addr = src+32.
   - Same placement, no crash: align8 **0/18**, align16 + `-XX:-ReduceBulkZeroing` **0/18**.
3. **Crash, natural, real G1** with prod flags except `-XX:-DisableExplicitGC`.
   - align16: 2/2 JVMs crashed after about 21 s. Each was SEGV_ACCERR in `jlong_disjoint_arraycopy` on a byte[13] that was the last object of a 100%-full Old region, directly below an uncommitted region. That is the prod signature.
   - align16 + -RBZ: no crash and 0 leaked copies in 1.9e9 copies. align8: no crash.
4. **TLS path**: C2 inlines `Arrays.copyOfRange` with the `System.arraycopy` intrinsic into `TLS13Authenticator.acquireAuthenticationBytes`, both inside `GcmReadCipher.decrypt` and inside `GcmWriteCipher.encrypt`.
5. **Cost of `-XX:-ReduceBulkZeroing`**: local AVX2 host, 6 forks per cell, 95% CI.
   - TLS 1.3 loopback throughput: **no measurable change** (1 KB records +0.2% ± 6.9%, 16 KB records +0.8% ± 3.4%).
   - Pure allocate+copy microbenchmarks: **+13–20% slower** on several sizes, and **+44%** for a `String`↔UTF-8 round trip.
   - Other cases are within noise. Details and caveats in section 4.
6. **31g vs 32g**: `-Xmx32g` with default alignment does **not** have the bug (alignment 8). But compressed oops turn **off**, and the same synthetic graph needs about **+25% heap** compared with `-Xmx31g`. For comparison, align16 at 35g needs +12% compared with align8 at 31g.

### Limits of this machine
- **CPU.**
  - AMD EPYC under KVM (family 23 model 1), **AVX2, no AVX-512** (`lscpu` in `logs/env/host.txt`).
  - JVM CPU line: `CPU: total 32 (initial active 4) ... avx, avx2, aes, clmul, bmi1, bmi2, adx, sha, fma ...`, with `UseAVX=2 MaxVectorSize=32`.
  - The host has **32 vCPUs**, not 4. `nproc` says 4 only because `OMP_NUM_THREADS=4` is set. Every run was pinned with docker `--cpuset-cpus`: 4 CPUs for the first matrix and crash run, 8 CPUs (2 × 4-CPU perf slots via taskset) for the full run.
- **What the AVX2-only CPU limits.**
  - `-XX:UseAVX=3` is refused ("UseAVX=3 is not supported on this CPU, setting it to UseAVX=2"), and `ArrayOperationPartialInlineSize` stays 0 when UseAVX<3 (vm_version_x86.cpp:1689-1716). So the **APIS=0 / UseAVX=2 / UseAVX=3 variants are the same code as the default here**. Only inlined vs not-inlined actually varies.
  - The **AVX-512 masked `jlong_disjoint_arraycopy` stub** that prod (Zen 4) ran (`generate_disjoint_copy_avx3_masked`, stubGenerator_x86_64_arraycopy.cpp:2136) **never ran here**. Our crashes are in the AVX2 version of the stub (118 bytes, `vmovdqu ymm` plus a scalar qword loop).
  - So this host does not prove:
    - (a) that the AVX-512 stub faults the same way. Prod's hs_err (RDI=src+24, RDX=2) already shows that it does.
    - (b) how the variants behave on AVX-512.
    - (c) the perf cost on Zen 4/5, where the zeroing (ClearArray) and copy code are AVX-512.
  - The EC2 bundle runs (m7a/m8a) are meant to answer (a)–(c).

## 1. Over-read matrix (PoC detector)

**Detector.** `src/OverRead2.java` uses the same loop and detection logic as `OverRead.java` in this repo: 2M iterations, a leak = nonzero padding in the new byte[5] with i > 1M. The one change is that the alignment is read from the running VM (`HotSpotDiagnosticMXBean.getVMOption("ObjectAlignmentInBytes")`) instead of `-Dalign`. It also counts leaks during warm-up and checks that the copied bytes are correct. Each run is a separate JVM.

- Prod flags (config a) = `-Xms1g -Xmx35g -XX:+UseG1GC -XX:ObjectAlignmentInBytes=16 -XX:+DisableExplicitGC -XX:-OmitStackTraceInFastThrow`.
- Variants: `ni` = `-XX:CompileCommand=dontinline,OverRead2::f`, `apis0` = `-XX:+UnlockDiagnosticVMOptions -XX:ArrayOperationPartialInlineSize=0`, `avx2/avx3` = `-XX:UseAVX=2/3`.
- **On this CPU, apis0/avx2/avx3 run the same code as the default** (see the Limits note above).

Two independent local samples (10 JVM runs per cell each): run 1 pinned to 4 CPUs (`logs/local-4cpu-matrix-crash/`), run 2 pinned to 8 CPUs (`run-local-full/logs/matrix/`). Totals over both samples:

| variant (align16, -Xmx35g prod flags) | **a: current flags**: runs leaking after warm-up | a: runs with any leak | **b: + -XX:-ReduceBulkZeroing**: runs leaking | b: leaked calls |
|---|---|---|---|---|
| inl (f inlined) | 2/20 | 8/20 | 0/20 | 0 |
| **ni (f not inlined = TLS shape)** | **20/20** (999,999/1M calls each) | 20/20 | 0/20 | 0 |
| apis0 | 3/20 | 10/20 | 0/20 | 0 |
| apis0_ni | **20/20** | 20/20 | 0/20 | 0 |
| avx2 | 1/20 | 8/20 | 0/20 | 0 |
| avx2_ni | **20/20** | 20/20 | 0/20 | 0 |
| avx3 (→2 on this CPU) | 0/20 | 11/20 | 0/20 | 0 |
| avx3_ni | **20/20** | 20/20 | 0/20 | 0 |
| **total** | 86/160 | 117/160 | **0/160** | **0 of 320M calls** |

| control | runs leaking |
|---|---|
| c: prod flags + -Xint | 0/10 |
| d: align8, -Xmx35g (cOops off), 8 variants × 5 × 2 | 0/80 |
| e: align8, -Xmx31g (cOops on), same | 0/80 |
| f: align8, -Xmx32g (cOops off), same | 0/80 |

The AL2023 bundle smoke test (1 run per cell, 8 CPUs) agrees: `logs/al2023-bundle-smoketest/SUMMARY.txt`.

The stray bytes are always `sample=0x0000000001000000`: byte 8 of the destination = 0x01, the low byte of the next object's mark word (the `neighbour` long[]). That is exactly the 8 bytes after the 32-byte source.

**Flags per config** (PrintFlagsFinal / `-Xlog:gc+init`; logs in `logs/*/flags-*.txt`, `gcinit-*.txt`):

| config | UseCompressedOops | compressed oops mode | UseCompressedClassPointers | ObjectAlignmentInBytes | ReduceBulkZeroing | G1HeapRegionSize |
|---|---|---|---|---|---|---|
| a align16 -Xmx35g (prod) | true | Zero based (shift 4) | true | 16 | true | 32M |
| b = a + -XX:-ReduceBulkZeroing | true | Zero based | true | 16 | **false** | 32M |
| c = a + -Xint | true | Zero based | true | 16 | true | 32M |
| d align8 -Xmx35g | **false** | Disabled | true | 8 | true | 32M |
| e align8 -Xmx31g | true | Non-zero disjoint base | true | 8 | true | 16M |
| f align8 -Xmx32g | **false** | Disabled | true | 8 | true | 16M |

UseCompactObjectHeaders=false everywhere. MaxVectorSize=32, UseAVX=2 on this host.

## 2. Crash reproduction

### 2a. Forced heap edge (Epsilon). Reproduced, deterministic.

**Flags**: `-XX:+UnlockExperimentalVMOptions -XX:+UseEpsilonGC -Xms256m -Xmx258m -XX:-EpsilonElasticTLAB -XX:TLABSize=4m -XX:-ResizeTLAB` plus the alignment under test. Code: `HeapEdge.java` (repo root).

**Why the placement is deterministic.** I checked this against `EpsilonHeap::allocate_work` and `allocate_new_tlab` (gc/epsilon/epsilonHeap.cpp:105-174 and 176-258):
- The heap is committed to 256 MB, with a 2 MB reserved, uncommitted tail.
- Fillers larger than EpsilonMaxTLABSize (4 MB) never take a TLAB (`compute_size` returns 0).
- For the final `new byte[13]` the fresh thread requests a 4 MB TLAB. That is larger than all unused space (32 B + 2 MB tail), so Epsilon refuses to expand (line 139-147) and the TLAB refill fails. The byte[13] is then bump-allocated outside any TLAB, into the last 32 committed bytes.
- `Runtime.freeMemory()` was 32 before the allocation and 0 after.
- `/proc/self/maps` read from Java shows `efe00000-ffe00000 rw-p` (contains src) followed by `ffe00000-100000000 ---p`.

**Sequence.** The copier thread warms up f() until C2 has compiled it (PrintCompilation shows `HeapEdge::f` at level 4 before the hand-off), grabs a fresh 4 MB TLAB, and then calls `f(src)` once.

| config | result |
|---|---|
| align16 (default; f() not inlined; APIS=0; UseAVX=2) | **36/36 crash**: 12/12 in each of three independent executions (local 4-CPU, AL2023 bundle test, local 8-CPU); all SIGSEGV SEGV_ACCERR, si_addr = src+32 |
| align16, heap fully committed (`-Xms256m -Xmx256m`), 1 run per execution | 3/3 crash, SEGV_**MAPERR** at 0x100000000 (nothing mapped after the heap) |
| align8, same placement (default and not inlined) | **0/18** crash; f() returned, dst padding 0 |
| align16 + `-XX:-ReduceBulkZeroing`, same placement (default and not inlined) | **0/18** crash; f() returned, dst padding 0 |

**hs_err key lines** (`logs/local-4cpu-matrix-crash/crash/hs_err_e16_tail_r1.log`):
```
# Problematic frame:
# v  ~StubRoutines::jlong_disjoint_arraycopy 0x00007f7d2bb8c936
siginfo: si_signo: 11 (SIGSEGV), si_code: 2 (SEGV_ACCERR), si_addr: 0x00000000ffe00000     <- = src+32 = end of committed heap
RDX=0xffffffffffffffff  RDI=0x00000000ffe00000  R8=0x00000000ffdffff8                       <- R8 = src+24 (stub argument)
=>0x00007f7d2bb8c936:   48 8b 44 d7 08 ...   (mov rax,[rdi+rdx*8+8]: AVX2-path tail loop)
Heap: Epsilon ... space 262144K, 100% used [0x00000000efe00000, 0x00000000ffe00000, 0x00000000ffe00000)
efe00000-ffe00000 rw-p   /   ffe00000-100000000 ---p
CPU: ... avx, avx2, aes, clmul, bmi1, bmi2 ... (no avx512)
```

**Register difference from prod.** Prod had RDI=src+24 and RDX=2. This AVX2 stub starts with `lea rdi,[rdi+rdx*8-8]; neg rdx`, so at the fault RDI is end_from = src+32 and RDX = -1 (the second qword). The entry values are still visible: R8 = src+24 = 0xffdffff8, count 2. Prod's AVX-512 masked stub leaves RDI and RDX unchanged. Both describe the same 2-qword read from src+24.

### 2b. G1 "natural heap edge" stress (real G1, prod flags except `-XX:-DisableExplicitGC`)

**Design** (`src/StressG1.java`):
- N threads (one per CPU) keep a churning live set of byte[13] blocks in per-thread tables. Blocks survive, so G1 copies them into survivor and old regions.
- The live set oscillates between LOW and HIGH GB. At each LOW phase the driver calls `System.gc()`; that is the only reason for `-XX:-DisableExplicitGC`. G1 also shrank the heap at Remark on its own, without System.gc (gc log: "Attempt heap shrinking ... Shrink the heap" at GC(4), GC(11), GC(19)).
- All threads constantly call `copyOfRange(block, 8, 13)` on random live blocks.
- The JVM is restarted after every crash until the time box ends.

Result (`logs/al2023-bundle-smoketest/logs/stress/`): 8 threads, live set 0.5–3 GB, period 30 s, 1 min per config.

| config | JVM runs | crashes | details |
|---|---|---|---|
| align16 (current) | 2 | **2** | both after about 21 s; SIGSEGV **SEGV_ACCERR** in `v ~StubRoutines::jlong_disjoint_arraycopy`; si_addr 0x984000000 / 0x956000000 = start of an uncommitted region (maps `982000000-984000000 rw-p`, then `984000000-a8e000000 ---p`); the block that faulted was the last object of **Old region 289 / 266, 100% used**; ~99.95% of the 2.5e8 copies in the first 10 s showed leaked bytes |
| align16 + -XX:-ReduceBulkZeroing | 1 | 0 | 60 s, 1.89e9 copies, **0 leaked** |
| align8 | 1 | 0 | 60 s, 2.50e9 copies (the leak counter does not apply at align8: no padding after 8 data bytes) |

**Pilot** (`logs/g1-stress-pilot/`, `-Xmx12g`, 8 threads, same flags otherwise): it crashed after 0.73 s with SEGV_MAPERR at 0x1000000000, the end of the reserved heap.
- During an evacuation that ran out of free regions, the top 4 regions of the reserved heap (1532–1535) were committed one at a time ("Attempt heap expansion (region allocation request failed)" in gc.log). This is `expand_on_preferred_node` picking the highest uncommitted region.
- Those regions became Old and were filled to 100%. The last byte[13] ended at the end of the heap.

**The G1 mechanism behind these crashes** (source in section B):
- With align16 there is no LAB end reserve, so G1 GC copying can fill an Old region exactly to its last byte.
- Two things can then leave the next region uncommitted:
  - heap shrinking, at Remark or after a full GC. The full GC does not move nearly fully-live regions (g1FullGCPrepareTask.inline.hpp:43-52, 105-110); here region 289 stayed put while everything around it was uncommitted;
  - single-region expansion at the top of the heap.
- Then any read past the last object faults.

**Caveats**:
- The controls ran 60 s each, about 3× the observed time-to-crash. "No crash" there is suggestive, not proof. The proof is the zero leaked copies and the matrix and Epsilon results.
- `System.gc()` made the shrink happen fast; G1 also shrank on its own at Remark in the same runs.
- The EC2 runs no longer include this test.

## 3. TLS path check (real JDK code)

**Setup** (`src/TlsLoop.java`):
- An in-process TLS 1.3 SSLEngine loopback with an EC P-256 self-signed key generated by keytool.
- Protocol TLSv1.3, suite `TLS_AES_128_GCM_SHA256` (verified from the session).
- 1 KB records for 15 s under config a with `-XX:+UnlockDiagnosticVMOptions -XX:+PrintCompilation -XX:+PrintInlining`.
- Full log: `logs/*/tls-printinlining.log`; extract: `tls-inlining-extract.txt`.

C2 compiles `TLS13Authenticator::acquireAuthenticationBytes` both standalone (level 4) and inlined into both record ciphers. `copyOfRange` is inlined and `System.arraycopy` is intrinsified, which is the same IR shape as the PoC's not-inlined f(): `block` is a field of unknown length.
```
 1470 1112   4   sun.security.ssl.Authenticator$TLS13Authenticator::acquireAuthenticationBytes (44 bytes)
  @ 134 sun.security.ssl.Authenticator$TLS13Authenticator::acquireAuthenticationBytes (44 bytes) inline (hot) ... SSLCipher$T13GcmWriteCipherGenerator$GcmWriteCipher::encrypt
    @ 8 java.util.Arrays::copyOfRange (82 bytes) inline (hot)
      @ 76 java.lang.System::arraycopy (0 bytes) (intrinsic)
  @ 298 sun.security.ssl.Authenticator$TLS13Authenticator::acquireAuthenticationBytes (44 bytes) inline (hot) ... SSLCipher$T13GcmReadCipherGenerator$GcmReadCipher::decrypt
    @ 8 java.util.Arrays::copyOfRange (82 bytes) inline (hot)
      @ 76 java.lang.System::arraycopy (0 bytes) (intrinsic)
```
- The JDK source matches: Authenticator.java:269-293 (`BLOCK_SIZE = 13`, `Arrays.copyOfRange(block, 8, 13)`), and Arrays.java:3841-3853 (`new byte[newLength]` + `System.arraycopy(original, from, copy, 0, Math.min(original.length - from, newLength))`). That is a tightly coupled allocation whose copy fills the whole destination, the "no tail" case, which goes straight to `generate_block_arraycopy`.
- DTLS 1.3 has the same code (Authenticator.java:393).
- The TLS 1.2 authenticators use `block.clone()`, which is safe (section B).
- **Not shown:** a crash through the real TLS code. The TLS `block` is a long-lived field array, and I did not try to place it at a heap edge. The G1 stress test does the same copy on blocks with the same shape and lifetime.

## 4. Cost of `-XX:-ReduceBulkZeroing` (A = current prod flags, D = A + `-XX:-ReduceBulkZeroing`, E = align8 `-Xmx31g`)

**Method.** No JMH, because the target machines must not need Maven. I used my own harness, `src/Bench.java` and `TlsLoop.java`:
- One benchmark per JVM fork; 5 warm-up × 250 ms, then 10 measured × 250 ms (TLS: 8 warm-up + 10 measured × 500 ms).
- Results escape into a static ring buffer, so allocations cannot be scalar-replaced.
- 6 forks per cell. A, D and E forks are interleaved, and two 4-CPU slots (taskset) ran at the same time on the 8 CPUs given to the container.
- Value = per-fork mean; table = mean ± sd over forks.
- Difference vs A with a 95% CI (Welch t). "within noise" means the CI includes 0.
- Prod flags as in A: `-Xms1g -Xmx35g` G1, align16. E uses `-Xms1g -Xmx31g`.
- Host load average about 2 on 32 CPUs (other tenants), as recorded in `perf/loadavg-*.txt`.
- AVX2-only CPU: Zen 4/5 numbers can differ.

Benchmarks:
- `copyOfRange_N` = `Arrays.copyOfRange(byte[N+8], 8, N+8)`. This is the TLS shape, and it uses exactly the path that -RBZ changes.
- `copyOf_N` = `Arrays.copyOf(byte[N+8], N)`, a truncating copy.
- `clone_N` = `byte[N].clone()`.
- `arrayListGrow_1000` = new ArrayList + 1000 adds.
- `stringBuilder_100` = StringBuilder with about 100 chars + toString.
- `utf8RoundTrip_200` = `getBytes(UTF_8)` + `new String(bytes, UTF_8)` on 200 chars with æøå.
- `tls_N` = TLS 1.3 AES-128-GCM loopback throughput, one direction, N-byte records.

| benchmark | unit | A mean ± sd (n) | D mean ± sd (n) | E mean ± sd (n) | D vs A, 95% CI | E vs A, 95% CI |
|---|---|---|---|---|---|---|
| copyOfRange_5 | ns_op | 10.96 ± 0.53 (6) | 11.12 ± 0.63 (6) | 9.232 ± 0.3 (6) | +1.5% ± 6.9% within noise | -15.7% ± 5.5% faster |
| copyOfRange_16 | ns_op | 10.49 ± 0.5 (6) | 12.1 ± 0.98 (6) | 10.66 ± 1 (6) | +15.4% ± 8.8% **slower** | +1.6% ± 10.5% within noise |
| copyOfRange_64 | ns_op | 14.33 ± 0.47 (6) | 16.5 ± 0.82 (6) | 12.88 ± 0.31 (6) | +15.2% ± 5.6% **slower** | -10.1% ± 3.8% faster |
| copyOfRange_1024 | ns_op | 143.7 ± 15 (6) | 159.4 ± 8.8 (6) | 145.5 ± 14 (6) | +11.0% ± 11.6% within noise | +1.3% ± 13.2% within noise |
| copyOfRange_65536 | ns_op | 1.682e+04 ± 1.5e+03 (6) | 1.679e+04 ± 1.4e+03 (6) | 1.707e+04 ± 3.4e+03 (6) | -0.2% ± 11.4% within noise | +1.5% ± 22.0% within noise |
| copyOf_5 | ns_op | 11.09 ± 0.65 (6) | 11 ± 0.88 (6) | 9.603 ± 0.75 (6) | -0.8% ± 9.1% within noise | -13.4% ± 9.0% faster |
| copyOf_16 | ns_op | 11.1 ± 0.94 (6) | 11.53 ± 0.98 (6) | 10.66 ± 0.56 (6) | +3.8% ± 11.0% within noise | -4.0% ± 9.4% within noise |
| copyOf_64 | ns_op | 15.02 ± 2 (6) | 16.53 ± 1.1 (6) | 13.3 ± 0.57 (6) | +10.1% ± 14.1% within noise | -11.4% ± 13.8% within noise |
| copyOf_1024 | ns_op | 143.6 ± 13 (6) | 172.1 ± 27 (6) | 132.4 ± 8.6 (6) | +19.9% ± 17.2% **slower** | -7.8% ± 10.1% within noise |
| copyOf_65536 | ns_op | 2.399e+04 ± 1.8e+04 (6) | 2.398e+04 ± 1.7e+04 (6) | 1.723e+04 ± 3.7e+03 (6) | -0.0% ± 95.8% within noise | -28.2% ± 81.7% within noise |
| clone_16 | ns_op | 10.07 ± 1.1 (6) | 11.25 ± 1.2 (6) | 10.11 ± 1.5 (6) | +11.6% ± 14.6% within noise | +0.4% ± 17.4% within noise |
| clone_1024 | ns_op | 143.4 ± 13 (6) | 163 ± 15 (6) | 134.7 ± 4.2 (6) | +13.7% ± 11.8% **slower** | -6.0% ± 9.7% within noise |
| arrayListGrow_1000 | ns_op | 5247 ± 3.4e+02 (6) | 5943 ± 1.7e+02 (6) | 5182 ± 4.6e+02 (6) | +13.3% ± 7.0% **slower** | -1.2% ± 10.1% within noise |
| stringBuilder_100 | ns_op | 161.5 ± 15 (6) | 164.6 ± 25 (6) | 132.8 ± 6 (6) | +1.9% ± 16.8% within noise | -17.8% ± 10.2% faster |
| utf8RoundTrip_200 | ns_op | 504.5 ± 8.6 (6) | 725.5 ± 11 (6) | 515.6 ± 12 (6) | +43.8% ± 2.1% **slower** | +2.2% ± 2.7% within noise |
| tls_1024 | MB_s | 423.5 ± 19 (6) | 424.2 ± 25 (6) | 430.4 ± 18 (6) | +0.2% ± 6.9% within noise | +1.6% ± 5.7% within noise |
| tls_16384 | MB_s | 1246 ± 24 (6) | 1257 ± 38 (6) | 1225 ± 38 (6) | +0.8% ± 3.4% within noise | -1.7% ± 3.5% within noise |

**Reading the table:**
- **TLS 1.3 throughput: no measurable cost.** 1 KB records: +0.2% ± 6.9%; 16 KB records: +0.8% ± 3.4%. Both are within noise; D is not slower.
- **Allocation + copy microbenchmarks: up to about 15–20% slower, and `new String(bytes, UTF_8)`/`getBytes` round trip +44% ± 2%.** These are significant at 95%:
  - copyOfRange_16/64 +15%
  - copyOf_1024 +20%
  - clone_1024 +14%
  - ArrayList growth +13%
  - utf8 round trip +44%
- Within noise: copyOfRange_5/1024/65536, copyOf_5/16/64/65536, clone_16, StringBuilder.toString.
- The expected mechanism: without ReduceBulkZeroing, each new array is zeroed in full and then overwritten by the copy, so its memory is written twice.
- These are worst-case microbenchmarks in which the copy is the whole workload. The effect in a real service is diluted by everything else; the TLS loopback, which includes AES-GCM, shows none.
- E (align8, 31g) is faster than A on the smallest copies (-10 to -18%) because its objects are smaller. That is a cost of align16, not of the workaround.
- All of this is on an AVX2 host. On Zen 4/5 the zeroing and copy stubs are AVX-512, so the EC2 numbers are the ones to trust for prod.

## 5. "If we added 32 GB, would the issue be there?" and the memory cost

**Short answer.** No. `-Xmx32g` with default alignment has ObjectAlignmentInBytes=8, so the rounded copy never goes past the source:
- matrix: 0/40 runs per sample;
- Epsilon placement test: align8, no crash;
- G1 stress test: align8, no crash.

But 32g turns compressed oops **off** (PrintFlagsFinal `UseCompressedOops=false`, gc+init "Compressed Oops: Disabled"). Every reference becomes 8 bytes, so the same data takes about 25% more heap than at 31g.

**Synthetic graph** (`src/MemGraph.java`), measured after `System.gc()` ×3 with G1 and `-Xms1g`:
- 1.5M entries `HashMap<String "cust-i", Val>` + an `ArrayList<Val>`;
- each Val has int, long, a fresh short String, 2 refs (prev, shared tag) and a byte[16|24|32].

| config | UseCompressedOops | bytes/entry (2 runs) | vs align8 -Xmx31g |
|---|---|---|---|
| align16, `-Xmx35g` (**current prod**) | true (zero based) | 261.5 / 261.5 | **+12.5%** |
| align16, `-Xmx31g` | true | 267.0 / 266.9 | +14.9% (G1 16 MB regions: the 8 MB HashMap table becomes a humongous object that occupies a whole region) |
| align8, `-Xmx31g` | true | 232.6 / 232.1 | baseline |
| align8, `-Xmx32g` | **false** | 290.0 / 289.9 | **+24.8%** |

Logs: `logs/local-8cpu-full/mem-*.log`; the bundle smoke test gives the same numbers within 0.3%.

**Why** (per-entry object sizes; the measured numbers match this model within about 3%):
- HashMap.Node: 32 B in all three configs, except 40 B without compressed oops.
- Val: 40 B (align8, cOops), 48 B (align16), 56 B (no cOops).
- key and name Strings: 24 → 32 B with align16.
- small byte[]s: rounded up to 16 B steps with align16.
- table and list slots: 4 B → 8 B without cOops.

This is synthetic. Real heaps with fewer small objects will see smaller percentages.

Capacity view for this graph:
- `-Xmx35g` align16: 35 GB / 261 B ≈ 134 M entries.
- `-Xmx31g` align8: 31 GB / 232.5 B ≈ 133 M entries.
- `-Xmx32g` align8 (no cOops): 32 GB / 290 B ≈ 110 M entries.

So **32g holds about 18% less of this data than 31g**, and 35g/align16 is roughly equal to 31g/align8.

## A. The PoC in this repo (OverRead.java) — what it tests and its gaps

- **Code**: `OverRead.java` loops 2,000,000 times: `src = new byte[13]`, `neighbour = new long[]{0x4141..}` (allocated right after src), `dst = f(src)` with `f = Arrays.copyOfRange(block, 8, 13)`. It reads dst's padding bytes 5..DATA_AREA with `Unsafe.getByte`; a nonzero padding with `i > 1_000_000` counts as a leak. `DATA_AREA` comes from `-Dalign=` (must be kept in sync by hand with `-XX:ObjectAlignmentInBytes`).
- **run.sh**: one JVM per config, `-Xmx2g`, inside `amazoncorretto:25` docker: align8, align16, align16+APIS=0, align16+UseAVX=2, align16+`-ReduceBulkZeroing`, align16+`-Xint`; and not-inlined (`dontinline,OverRead::f`) for align8 / align16 / APIS=0 / -RBZ.
- **README results**: GitHub-hosted runners (Intel Xeon 6975P-C and 8573C, AMD EPYC 9V74 (Zen 4, AVX-512), EPYC 7763 (Zen 3, AVX2)), Corretto 25.0.5.1.2, Temurin 25.0.5.1+2 and 26.0.2.1+1, 6 runners per image. Leaks only with align16 and C2. 1–3 runs per CPU/config ("1 of 2 runs", "1 of 3 runs").
- **Gaps**:
  1. CPU: no EPYC 9R14. The README's 9V74 is also Zen 4, but it leaked there only with APIS=0 and f() not inlined, in 1 of 3 runs.
  2. Heap layout: it shows the over-read (the bytes after the source end up in dst's padding). It does not show a crash; that needs the source to be the last object before unreadable memory.
  3. TLS path: it tests a copy with the same shape, not the JDK's TLS code.
  4. Statistics: 1–3 runs per cell, `-Xmx2g` instead of the prod heap.
  5. Its "inlined" variant mostly tests something else. When f() is inlined into `main`, C2 knows `src.length == 13`, the copy length becomes the constant 5, and `ArrayCopyNode::Ideal` (arraycopynode.cpp:584-630) can turn it into plain loads and stores with no stub. That is my reading of why the inlined variant rarely leaks. In TLS, `block` is a field of unknown length, so the **not-inlined** variant is the one that matches TLS.

## B. Source analysis (Corretto 25.0.5.1.2 = github.com/corretto/corretto-25 tag 25.0.5.1.2; files in jdk-src/)

The over-read is in `PhaseMacroExpand::generate_block_arraycopy` (`opto/macroArrayCopy.cpp:991-1061`):
`countx = (dest_size - dest_off) >> 3` (lines 1052-1054), then a T_LONG disjoint stub copy from `src + abase + src_pos` (line 1058).
`dest_size` is the destination's `AllocSize`, the object size rounded to `ObjectAlignmentInBytes`. For `copyOfRange(byte[13], 8, 13)` with align16 that is 32 bytes, so 2 longs are copied from src+24. The source object ends at src+32, so 8 bytes are read past it. With align8, dest_size is 24, so 1 long (src+24..31) is copied and stays inside the 32-byte source.
General condition: under align16, `src_pos*elemsize ≡ 8 (mod 16)` and a copy that reaches the source's last 16-byte granule over-reads 8 bytes. Under align8, with an 8-aligned base of 16 bytes, it can never over-read.

**`-XX:-ReduceBulkZeroing` closes every path to it:**
- `generate_block_arraycopy` has exactly one call site, `macroArrayCopy.cpp:567`, inside `if (!(*ctrl)->is_top() && dest_needs_zeroing)` (line 529), and only for `alloc != nullptr && basic_elem_type != T_OBJECT` (line 559).
- `dest_needs_zeroing = true` is only set at line 426. That is inside `if (ReduceBulkZeroing && !(UseTLAB && ZeroTLAB) && ... && alloc != nullptr ...)` (lines 403-408). Otherwise line 432 sets `alloc = nullptr`.
- All three callers of `generate_arraycopy` go through this gate: macroArrayCopy.cpp:1278 (copyOf/copyOfRange/clone of Object[]: T_OBJECT, excluded anyway), 1334 (generic, alloc=nullptr) and 1430 (System.arraycopy into a tightly coupled new array, which is the TLS case).
- The small-copy partial inlining (masked vector copy, `generate_partial_inlining_block`, lines 204-270) applies only to subword types (line 1216), and it uses the real `copy_length`. The block copy is T_LONG, so it always calls a stub.

**Other paths, checked:**
- **Array/instance clone (C2)**: `LibraryCallKit::copy_to_clone` (library_call.cpp:5140-5165) also depends on ReduceBulkZeroing, but it copies the **source's own** size. For arrays that is `new_array`'s non-padded size (graphKit.cpp:3905-3910) rounded up to 8 (barrierSetC2.cpp:725-738), which stays within the source. For instances it is the same klass, so the same size. No over-read.
- **Object[] copyOf / copyOfRange intrinsic**: T_OBJECT, so no block upgrade (line 559). It copies the exact length.
- **String intrinsics with tightly coupled allocation** (library_call.cpp:1451, 1571, 1638): exact `length` passed to the stub.
- **ArrayCopyNode::Ideal** (arraycopynode.cpp:547-640): only constant counts ≤ ArrayCopyLoadStoreMaxElem(8), element by element.
- **C1**: clone = `NewTypeArray(length)` + arraycopy of `length` elements (c1_GraphBuilder.cpp:4413-4440). `emit_arraycopy` passes the element count `length` to the stub (c1_LIRAssembler_x86.cpp:2702-2707). No rounding.
- **Interpreter / -Xint**: native System.arraycopy, exact (0 leaks in the matrix).

**Stub selection.** `jlong_disjoint_arraycopy` uses `generate_disjoint_copy_avx3_masked` when `supports_avx512vlbw() && supports_bmi2() && MaxVectorSize >= 32` (stubGenerator_x86_64_arraycopy.cpp:2136-2137); otherwise it uses the AVX2/scalar loop. On this host it is the AVX2 one (118 bytes, `vmovdqu ymm` + `mov rax,[rdi+rdx*8+8]` tail loop). In that loop `end_from` aliases RDI and the count RDX is negated. That is why our hs_err shows RDI=src+32 and RDX=-1 (the entry values src+24 and 2 are still in R8 and on the stack), while prod (AVX-512 masked stub) showed RDI=src+24, RDX=2.

**Why G1 can put a byte[13] exactly at the end of committed memory with align16 (found during the stress test, then read in the source):**
- `CollectedHeap::_lab_alignment_reserve = min_size > MinObjAlignment ? align_object_size(min_size) : 0` (collectedHeap.cpp:292-293). With align16, `min_dummy_object_size` (2 words) is not > MinObjAlignment (2 words), so PLABs and GC alloc regions keep **no end reserve**. Copied objects can fill a region up to its last byte. With align8 the reserve is 2 words.
- When an evacuation runs out of free regions, `G1CollectedHeap::new_region(..., do_expand=true)` calls `expand_single_region` (g1CollectedHeap.cpp:166-198), and that calls `G1HeapRegionManager::expand_on_preferred_node` (g1HeapRegionManager.cpp:395-420). It scans all regions and keeps the **last** uncommitted one unless one matches the preferred NUMA node. `OldGCAllocRegion` is constructed without a node index (g1AllocRegion.hpp:249-253), so it gets the default `G1NUMA::AnyNodeIndex` (g1AllocRegion.hpp:231-232) and nothing matches, and it commits the **highest** uncommitted region. In our pilot run, regions 1532–1535 (the top of the reserved heap) were committed this way, became Old, and were filled to 100%. The last byte[13] ended at the end of the reservation.

## C. Is -XX:-ReduceBulkZeroing a supported configuration?
- It is a `product` flag (c2_globals.hpp:278: "When bulk-initializing, try to avoid needless zeroing"), not diagnostic or experimental.
- jtreg tests in the 25.0.5.1.2 tree run with it: `compiler/arraycopy/TestReduceBulkZeroingDisabled.java` (`-Xcomp -XX:-ReduceBulkZeroing`, bug 8155241), `TestCloneAccess.java` (two @run lines with -RBZ, 8248791), `TestCloneAccessStressGCM.java` (8235332/8248226), `TestInstanceCloneAsLoadsStores.java`, `TestEliminateArrayCopy.java` (both with `-XX:-ReduceInitialCardMarks -XX:-ReduceBulkZeroing`). Copies are in jdk-src/tests/.
- Caveat, stated plainly: it is a rarely used configuration, and C2 bugs found only with it have happened before. JBS: JDK-8155241 (JDK 9), JDK-8248226/8248791/8253114 (JDK 16 / 11.0.10). JDK-8332673 is open, but for JDK 8 only. No open JDK 25 bug was found that is specific to -RBZ.
- Related open C2 bugs in the same code area (none matches our case): JDK-8397474 (open, 2026-11-16) "C2 corrupts Arrays.copyOf results with compact object headers". It goes away with `-XX:-UseCompactObjectHeaders`; compact headers are off in our prod flags (UseCompactObjectHeaders=false). JDK-8387065, a duplicate of JDK-8387073 (fixed in 27), lists `-XX:-ReduceBulkZeroing` as a workaround.
- No JBS issue was found for this over-read. I searched text for "ObjectAlignmentInBytes" (since 2025-06), "generate_block_arraycopy" and "jlong_disjoint_arraycopy" (since 2025). A security-restricted report would not show up in such searches.

## Files

- `run-all.sh` and `src/{OverRead2,StressG1,TlsLoop,Bench,MemGraph}.java` plus `../HeapEdge.java`: the whole suite. Run as root on x86_64 Linux: `bash run-all.sh` (downloads Corretto 25.0.5.1.2 unless `JAVA_HOME` is set; choose phases with `PHASES="env matrix crash tls perf mem stress"`).
- The Corretto 25.0.5.1.2 sources quoted above are at https://github.com/corretto/corretto-25 tag 25.0.5.1.2.
