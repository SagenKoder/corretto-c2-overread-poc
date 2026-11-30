#!/bin/sh
# Runs inside amazoncorretto:25 (Corretto 25.0.5.1.2). Compiles OverRead.java and runs it
# with different JVM settings. "dst-padding-nonzero" > 0 means C2 read past the source array.
set -e
java -version 2>&1
mkdir -p /tmp/c && cp OverRead.java /tmp/c/ && cd /tmp/c
javac OverRead.java 2>/dev/null || javac OverRead.java
run() { echo "== $*"; java "$@" -Xmx2g OverRead 2>&1 | grep -v -i warning; }
run -Dalign=8  -XX:ObjectAlignmentInBytes=8
run -Dalign=16 -XX:ObjectAlignmentInBytes=16
run -Dalign=16 -XX:ObjectAlignmentInBytes=16 -XX:+UnlockDiagnosticVMOptions -XX:ArrayOperationPartialInlineSize=0
run -Dalign=16 -XX:ObjectAlignmentInBytes=16 -XX:UseAVX=2
run -Dalign=16 -XX:ObjectAlignmentInBytes=16 -XX:-ReduceBulkZeroing
run -Dalign=16 -XX:ObjectAlignmentInBytes=16 -Xint
echo "--- f() compiled on its own (not inlined), like copyOfRange inside a bigger method"
NI=-XX:CompileCommand=quiet,dontinline,OverRead::f
run $NI -Dalign=8  -XX:ObjectAlignmentInBytes=8
run $NI -Dalign=16 -XX:ObjectAlignmentInBytes=16
run $NI -Dalign=16 -XX:ObjectAlignmentInBytes=16 -XX:+UnlockDiagnosticVMOptions -XX:ArrayOperationPartialInlineSize=0
run $NI -Dalign=16 -XX:ObjectAlignmentInBytes=16 -XX:-ReduceBulkZeroing
