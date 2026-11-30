#!/bin/sh
# Reproducer for the C2 over-read with -XX:ObjectAlignmentInBytes=16. Needs x86_64 and JDK 25+.
#   docker run --rm -v "$PWD":/w -w /w amazoncorretto:25.0.5 sh run.sh
# Part 1 shows the over-read (bytes from past the source array in the destination's padding).
# Part 2 places the source array right before unmapped memory, so the over-read crashes the JVM.
W=$(mktemp -d)
java -version 2>&1
grep -m1 'model name' /proc/cpuinfo
javac -nowarn -d "$W" OverRead.java HeapEdge.java 2>&1 | grep -v -i warning
J() { java -cp "$W" "$@" 2>&1 | grep -v -E '^WARNING:'; }
NI=-XX:CompileCommand=quiet,dontinline,OverRead::f   # f() compiled on its own, the shape seen inside TLS code

echo; echo "== Part 1: over-read"
for flags in "-XX:ObjectAlignmentInBytes=8" "-XX:ObjectAlignmentInBytes=16" \
             "-XX:ObjectAlignmentInBytes=16 -XX:-ReduceBulkZeroing" "-XX:ObjectAlignmentInBytes=16 -Xint"; do
  printf '%-55s inlined:     ' "$flags"; J $flags -Xmx1g OverRead
  printf '%-55s not inlined: ' "$flags"; J $flags $NI -Xmx1g OverRead
done

echo; echo "== Part 2: crash (Epsilon GC; src byte[13] is the last 32 bytes before an uncommitted PROT_NONE tail)"
EPS="-XX:+UnlockExperimentalVMOptions -XX:+UseEpsilonGC -Xms256m -Xmx258m -XX:-EpsilonElasticTLAB -XX:TLABSize=4m -XX:-ResizeTLAB -XX:-CreateCoredumpOnCrash"
for flags in "-XX:ObjectAlignmentInBytes=8" "-XX:ObjectAlignmentInBytes=16" "-XX:ObjectAlignmentInBytes=16 -XX:-ReduceBulkZeroing"; do
  echo "-- $flags"
  E=$W/hs_err_$(echo "$flags" | tr -c 'a-zA-Z0-9' _).log
  J $EPS $flags -XX:ErrorFile="$E" HeapEdge | grep -E '^(PLACEMENT|copier: f\(\))'
  if [ -f "$E" ]; then
    echo "   CRASH. Key lines from the hs_err file:"
    { grep -E '^# +(SIGSEGV|v |J )|^siginfo' "$E"; sed -n '/^Registers:/,/^$/p' "$E" | head -5; } | sed 's/^/   /'
  else
    echo "   no crash"
  fi
done
