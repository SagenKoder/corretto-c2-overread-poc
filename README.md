# C2 arraycopy reads past the source array with `-XX:ObjectAlignmentInBytes=16`

With `-XX:ObjectAlignmentInBytes=16`, C2 compiles `Arrays.copyOfRange(src, from, to)` into a new
primitive array as a 64-bit block copy whose length comes from the **destination's aligned
allocation size**. With 16-byte alignment that can be 8 bytes more than the source has left after
`from`, so the copy reads up to 8 bytes past the end of the source object.

- Normally the extra bytes land in the destination's padding, where Java code cannot see them.
- When the source is the last object before unmapped or uncommitted memory, the read faults and the
  JVM crashes with `SIGSEGV` in `StubRoutines::jlong_disjoint_arraycopy`.

We found it through a production crash in the JDK's own TLS 1.3 code:
`Authenticator$TLS13Authenticator.acquireAuthenticationBytes` runs `Arrays.copyOfRange(block, 8, 13)`
on a 13-byte array for every record. It is not specific to TLS.

## Affected

Every JDK we tested, from 8 to 28-ea (GitHub-hosted x86_64 runners on 2026-11-30, one aarch64 host on 2026-12-01):

| JDK | Crash test, 16-byte alignment | Over-read detector, 16-byte alignment | 8-byte alignment or `-XX:-ReduceBulkZeroing` |
|---|---|---|---|
| Temurin 1.8.0_514 | n/a (no Epsilon GC) | 3/3 runs | never |
| Temurin 11.0.33.1 | n/a (Epsilon placement differs) | 2/3 runs | never |
| Temurin 17.0.21.1 | 3/3 crashed | 1/3 runs | never |
| Temurin 21.0.13.1 | 3/3 crashed | 1/3 runs | never |
| Corretto 25.0.5.1.2 | 9/9 crashed | 0/9 runs | never |
| Temurin 25.0.5.1+2 | 9/9 crashed | 3/9 runs | never |
| Temurin 26.0.2.1+1 | 9/9 crashed | 5/9 runs | never |
| Corretto 25.0.5.1, aarch64 | 1/1 crashed | 0/1 runs | never |
| Temurin 27.0.1.1+4, aarch64 | 1/1 crashed | 0/1 runs (run crashed) | never |
| OpenJDK 28-ea+26, aarch64 | 1/1 crashed | 0/1 runs (run crashed) | never |

The bug is in upstream HotSpot C2, not in a vendor patch, and it is not specific to one CPU type:

- x86_64: seen on Intel and AMD CPUs, with both the AVX-512 and the AVX2 versions of the copy stub.
- aarch64 (Arm Neoverse-N1, 2026-12-01): the crash test crashed on Corretto 25.0.5.1, Temurin 27.0.1.1
  and 28-ea+26, in `~StubRoutines::arrayof_jlong_disjoint_arraycopy` with `si_addr` = `src + 32`.
  No crash with 8-byte alignment or `-XX:-ReduceBulkZeroing`.

### History

- The sizing `countx = (dest_size - dest_off) >> LogBytesPerLong`, with `dest_size = AllocSize` for
  the no-tail case, is already in the first open-source HotSpot import (openjdk/jdk `8153779ad32`,
  2007-12-01, then in `opto/library_call.cpp`). The same lines are in `jdk8-b120`.
- JDK-7173584 (`a56ade07c7b`, 2014, JDK 9) moved the code to `macroArrayCopy.cpp` unchanged.
  `git log -S'Node* countx = dest_size'` finds no other change up to current master.
- The over-read became possible with JDK-6916623 (`cc18a50e59c`, 2010-05-27, first in `jdk7-b99`),
  which added `-XX:ObjectAlignmentInBytes`. Before that, alignment was fixed at 8 bytes, which equals
  the copy step, so the rounded destination size could not exceed the source. (Inferred from the
  code, not tested on a pre-2010 JDK.)

So the bug has been reachable since about JDK 7 (2010), whenever `ObjectAlignmentInBytes` is 16 or more.

## Reproduce

On any x86_64 or aarch64 Linux host with Docker (about two minutes):

```
git clone https://github.com/SagenKoder/hotspot-c2-arraycopy-overread && cd hotspot-c2-arraycopy-overread
docker run --rm -v "$PWD":/w -w /w amazoncorretto:25.0.5 sh run.sh
```

Any JDK 25+ image works, for example `eclipse-temurin:26-jdk`. Without Docker: `sh run.sh` with
JDK 25+ `java` and `javac` on the `PATH`.

[`run.sh`](run.sh) has two parts. Part 2 is the reliable one.

**Part 1: crash, deterministic** ([`HeapEdge.java`](HeapEdge.java)). With Epsilon GC and
`-Xms256m -Xmx258m` the source `byte[13]` is placed in the last 32 committed bytes of the heap, right
before a `---p` (PROT_NONE) mapping. Then a C2-compiled `f(src) = Arrays.copyOfRange(src, 8, 13)`
copies from it.

- Expected: `f() RETURNED (no crash)` for every configuration.
- Actual with `-XX:ObjectAlignmentInBytes=16`:
  ```
  # v  ~StubRoutines::jlong_disjoint_arraycopy
  siginfo: si_signo: 11 (SIGSEGV), si_code: 2 (SEGV_ACCERR), si_addr: 0x00000000ffe00000
  ```
  `si_addr` is `src + 32`, the first byte after the source object. JDK 26 names the frame
  `~StubRoutines::Stub Generator jlong_disjoint_arraycopy_stub`.
- With 8-byte alignment, or with 16-byte alignment and `-XX:-ReduceBulkZeroing`: no crash, and the
  destination's padding is 0.

**Part 2: over-read detector** ([`OverRead.java`](OverRead.java)). Calls `f(src)` 2,000,000 times on
a fresh `byte[13]` and reads the padding of the new `byte[5]` with `Unsafe`. With correct code the
padding is always zero.

- A leak prints `OVER-READ` with sample `0x0000000001000000`: the mark word of the next object, the
  8 bytes after the source.
- It shows the bug without a crash, but whether a run leaks depends on how C2 compiles the loop
  (inlining, stub choice), so it varies by CPU and run. On AMD EPYC 9R14 and 9R45 the "not inlined"
  case leaked in 20 of 20 runs. On GitHub-hosted runners it leaks in some runs only.
- It never leaked with 8-byte alignment, `-Xint` or `-XX:-ReduceBulkZeroing`.

## Root cause

`src/hotspot/share/opto/macroArrayCopy.cpp` (jdk25u):

1. `PhaseMacroExpand::generate_arraycopy`: with `ReduceBulkZeroing` (and not `UseTLAB && ZeroTLAB`),
   an arraycopy into a tightly coupled new array sets `dest_needs_zeroing = true`.
2. When the copy fills the whole destination (no tail), it calls
   `generate_block_arraycopy(..., dest_size = alloc->in(AllocateNode::AllocSize), ...)`.
3. `generate_block_arraycopy` copies `countx = (dest_size - dest_off) >> LogBytesPerLong` longs from
   `src + src_off`. `dest_size` is the destination's size rounded up to `MinObjAlignmentInBytes`.

With 8-byte alignment, a block copy that starts at an 8-aligned source offset and is sized by the
destination's rounded size never passes the end of the 8-aligned source object.

With 16-byte alignment the destination size is rounded to 16. For `copyOfRange(byte[13], 8, 13)`:

| | 8-byte alignment | 16-byte alignment |
|---|---|---|
| source `byte[13]` | 16 header + 13 = 29 → 32 bytes | 29 → 32 bytes |
| destination `byte[5]` | 16 + 5 = 21 → 24 bytes | 21 → **32** bytes |
| block copy | 1 long from `src+24` (`src+24 … src+31`) | **2 longs** from `src+24` (`src+24 … src+39`) |
| past the source end | 0 bytes | **8 bytes** |

In general: under 16-byte alignment, a source offset ≡ 8 (mod 16) bytes whose copy reaches the
source's last 16-byte granule reads 8 bytes past the source object.

Possible fixes: size the block copy from the copy length or the source bounds, or take the
`dest_size` shortcut only when `MinObjAlignmentInBytes == BytesPerLong`.

### How the production crash happened

The production `hs_err` (Corretto 25.0.5.1.2, AMD EPYC 9R14, G1, `-Xms1g -Xmx35g
-XX:ObjectAlignmentInBytes=16`) shows exactly this copy:

```
# SIGSEGV (0xb) at pc=..., Problematic frame:
# v  ~StubRoutines::jlong_disjoint_arraycopy
siginfo: si_signo: 11 (SIGSEGV), si_code: 2 (SEGV_ACCERR), si_addr: 0x0000000fe6000000
RDX=0x0000000000000002, RDI=0x0000000fe5fffff8, R9=0x0000000fe5ffffe0
R9  is an oop: [B  length: 13
Compiled method (c2) ... sun.security.ssl.SSLCipher$T13GcmReadCipherGenerator$GcmReadCipher::decrypt
|1106|0x0000000fe4000000, 0x0000000fe6000000, 0x0000000fe6000000|100%| O|
```

- R9 is the source `byte[13]`; RDI = R9 + 24 = `&src[8]`; RDX = 2 longs.
- The source ended at the end of the full old region 1106, and the next region was not committed.

With 16-byte alignment G1 keeps no end reserve in PLABs (`_lab_alignment_reserve` is 0), so an
evacuated object can end exactly at the end of a region. The next region can then be uncommitted
after heap shrinking, or because single-region expansion commits the highest region. A G1 stress
test with the production flags crashed this way in 2 of 2 runs (see [suite](suite/RESULTS-local.md#2b-g1-natural-heap-edge-stress-real-g1-prod-flags-except--xx-disableexplicitgc)).

## Workarounds

- `-XX:-ReduceBulkZeroing` (product flag). It turns off the path that calls
  `generate_block_arraycopy`. In our tests: 0 over-reads in 320 million calls and 0 crashes.
  On AMD EPYC 9R14 there was no consistent slowdown, and TLS 1.3 throughput was unchanged.
- `-XX:ObjectAlignmentInBytes=8` (the default). Compressed oops then stop working above about 32 GB of heap.
- `-XX:+ZeroTLAB` skips the same path, but zeroes whole TLABs. Not measured.

## Test results

**GitHub-hosted runners**: see [Affected](#affected). Earlier detector runs also leaked on Intel Xeon
6975P-C, 8573C and 8370C (AVX-512).

**EC2, Corretto 25.0.5.1.2, production flags** ([details](suite/RESULTS-ec2.md)):

| | m7a.4xlarge, EPYC 9R14 (Zen 4) | m8a.4xlarge, EPYC 9R45 (Zen 5) |
|---|---|---|
| Over-read, f() not inlined | 20/20 runs | 20/20 runs |
| Over-read with `-XX:-ReduceBulkZeroing` | 0/40 runs | 0/40 runs |
| Forced crash, 16-byte alignment | 10/12 crashed | 9/12 crashed |
| Forced crash, 8-byte alignment | 0/6 | 0/6 |
| Forced crash, 16-byte + `-XX:-ReduceBulkZeroing` | 0/6 | 0/6 |

**Local AVX2 host** ([details](suite/RESULTS-local.md)): forced crash 36/36 with 16-byte alignment,
0/18 with 8-byte alignment, 0/18 with `-XX:-ReduceBulkZeroing`.

## Files

| File | What it is |
|---|---|
| [`run.sh`](run.sh) | The reproducer: Part 1 (crash) and Part 2 (over-read) |
| [`HeapEdge.java`](HeapEdge.java) | Deterministic crash: source array at the end of the committed Epsilon heap |
| [`OverRead.java`](OverRead.java) | Over-read detector |
| [`suite/`](suite) | Extended suite: run matrix, G1 stress crash, TLS inlining check, cost of the workaround, memory cost of 8-byte alignment |
| [`suite/RESULTS-ec2.md`](suite/RESULTS-ec2.md) | Results on EPYC 9R14 and 9R45 |
| [`suite/RESULTS-local.md`](suite/RESULTS-local.md) | Local results and a detailed source analysis, including the other copy paths that were checked |
