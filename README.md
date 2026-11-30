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
