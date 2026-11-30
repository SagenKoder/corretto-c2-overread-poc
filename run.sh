#!/bin/sh
# Reproducer for the C2 over-read with -XX:ObjectAlignmentInBytes=16. Needs x86_64 and JDK 25+.
#   docker run --rm -v "$PWD":/w -w /w amazoncorretto:25.0.5 sh run.sh
# Part 1 places the source array right before unmapped memory, so the over-read crashes the JVM.
# Part 2 detects the over-read without a crash (bytes from past the source in the destination's padding).
W=$(mktemp -d)
java -version 2>&1
grep -m1 'model name' /proc/cpuinfo
javac -nowarn -d "$W" OverRead.java 2>&1 | grep -v -i warning
javac -nowarn -d "$W" HeapEdge.java >/dev/null 2>&1 || echo "HeapEdge.java needs JDK 11+ (Epsilon GC): skipping Part 1"
J() { java -cp "$W" "$@" 2>&1 | grep -v -E '^WARNING:'; }
NI=-XX:CompileCommand=quiet,dontinline,OverRead::f   # f() compiled on its own, the shape seen inside TLS code

if [ -f "$W/HeapEdge.class" ]; then
echo; echo "== Part 1: crash (Epsilon GC; src byte[13] is the last 32 bytes before an uncommitted PROT_NONE tail)"
EPS="-XX:+UnlockExperimentalVMOptions -XX:+UseEpsilonGC -Xms256m -Xmx258m -XX:-EpsilonElasticTLAB -XX:TLABSize=4m -XX:-ResizeTLAB -XX:-CreateCoredumpOnCrash"
for flags in "-XX:ObjectAlignmentInBytes=8" "-XX:ObjectAlignmentInBytes=16" "-XX:ObjectAlignmentInBytes=16 -XX:-ReduceBulkZeroing"; do
  echo "-- $flags"
  E=$W/hs_err_$(echo "$flags" | tr -c 'a-zA-Z0-9' _).log
  J $EPS $flags -XX:ErrorFile="$E" HeapEdge | grep -E '^(PLACEMENT|copier: f\(\))'
  if [ -f "$E" ]; then
    echo "   CRASH. Key lines from the hs_err file:"
    grep -E '^# +(SIGSEGV|v |J )|^siginfo' "$E" | sed 's/^/   /'
  else
    echo "   no crash"
  fi
done
fi

echo; echo "== Part 2: over-read detector"
for flags in "-XX:ObjectAlignmentInBytes=8" "-XX:ObjectAlignmentInBytes=16" \
             "-XX:ObjectAlignmentInBytes=16 -XX:-ReduceBulkZeroing" "-XX:ObjectAlignmentInBytes=16 -Xint"; do
  printf '%-55s inlined:     ' "$flags"; J $flags -Xmx1g OverRead
  printf '%-55s not inlined: ' "$flags"; J $flags $NI -Xmx1g OverRead
done
