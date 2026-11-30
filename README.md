# Corretto 25 C2 over-read proof of concept

Minimal proof that C2 in Corretto 25.0.5.1.2 (x86_64, AVX-512) compiles
`Arrays.copyOfRange(byte[13], 8, 13)` into a new `byte[5]` as a copy of the
destination's whole aligned data area. With `-XX:ObjectAlignmentInBytes=16`
that area is 16 bytes, so C2 reads 8 bytes past the end of the source array.
The stray bytes show up in the destination array's padding, read with Unsafe.

This is the same copy that `TLS13Authenticator.acquireAuthenticationBytes` does.
In production it crashed the JVM (SIGSEGV in `StubRoutines::jlong_disjoint_arraycopy`)
when the source array was the last object before an uncommitted G1 region.

Run: `docker run --rm -v "$PWD":/w -w /w amazoncorretto:25.0.5 sh run.sh`
on an x86_64 host with AVX-512. A non-zero `dst-padding-nonzero` means over-read.

## Results on GitHub-hosted runners (2026-11-30, Corretto 25.0.5.1.2)

"Leak" = the 8 bytes after the source array (the next object's mark word, `0x01`)
appear in the new array's padding on 999,999 of 1,000,000 compiled calls.

| CPU | align 8 | align 16, default flags | align 16 + `-XX:-ReduceBulkZeroing` | `-Xint` |
|---|---|---|---|---|
| Intel Xeon 6975P-C (AVX-512) | clean | **leak** | clean | clean |
| Intel Xeon Platinum 8573C (AVX-512) | clean | **leak** (1 of 2 runs) | clean | clean |
| AMD EPYC 9V74 (AVX-512) | clean | clean; **leak** with `ArrayOperationPartialInlineSize=0` and f() not inlined (1 of 3 runs) | clean | clean |
| AMD EPYC 7763 (AVX2) | clean | **leak** with `UseAVX=2` or `ArrayOperationPartialInlineSize=0` | clean | clean |

Whether a given run leaks depends on C2's inlining and stub choice, which varies run to run.
It never leaked with 8-byte alignment, in the interpreter, or with `-XX:-ReduceBulkZeroing`.

## Upstream OpenJDK too (run 46504484160)

The same test on Eclipse Temurin (plain OpenJDK builds), 6 runners per image:

| JDK | Runs with a leak, 16-byte alignment | Leak with 8-byte alignment / `-Xint` / `-XX:-ReduceBulkZeroing` |
|---|---|---|
| Corretto 25.0.5.1.2 | yes (AMD EPYC 7763, 9V45, 9V74, Intel 8573C) | never |
| Temurin 25.0.5.1+2 | yes (AMD EPYC 9V74, Intel 8573C) | never |
| Temurin 26.0.2.1+1 | yes, also with default flags (AMD EPYC 9V45, 9V74, 7763, Intel 8370C) | never |

So the over-read is in upstream OpenJDK HotSpot C2, not a Corretto change, and it is not fixed in JDK 26.0.2.
