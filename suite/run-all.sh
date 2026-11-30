#!/bin/bash
# C2 rounded-arraycopy over-read suite (Corretto 25.0.5.1.2, x86_64, sized for 16 vCPU / 64 GiB). Run as root:
#   bash run-all.sh     -> raw logs in $OUT/logs, summary (<15 KB) in $OUT/SUMMARY.txt, prints "ALL DONE"
# Env (optional): JAVA_HOME (skip download), OUT (/root/repro), PHASES ("env matrix crash tls perf mem stress"),
#   RUNS_MAIN=10 RUNS_SEC=5 FORKS=8 PERF_E=0 STRESS_MIN=15 STRESS_HIGH_GB=22 STRESS_LOW_GB=2 STRESS_PERIOD=150
set -u
T0=$(date +%s)
HERE=$(cd "$(dirname "$0")" && pwd)
OUT=${OUT:-/root/repro}; L=$OUT/logs; S=$OUT/SUMMARY.txt
PHASES=${PHASES:-env matrix crash tls perf mem stress}
RUNS_MAIN=${RUNS_MAIN:-10}; RUNS_SEC=${RUNS_SEC:-5}; FORKS=${FORKS:-8}; PERF_E=${PERF_E:-0}
STRESS_MIN=${STRESS_MIN:-15}; STRESS_HIGH_GB=${STRESS_HIGH_GB:-22}; STRESS_LOW_GB=${STRESS_LOW_GB:-2}; STRESS_PERIOD=${STRESS_PERIOD:-150}
mkdir -p "$L"
el() { echo $(( $(date +%s) - T0 )); }
log() { echo "[$(date -u +%H:%M:%S) +$(el)s] $*" | tee -a "$L/progress.log"; }
has() { case " $PHASES " in *" $1 "*) return 0;; esac; return 1; }

# ------------------------------------------------------------ Java
URL=https://corretto.aws/downloads/resources/25.0.5.1.2/amazon-corretto-25.0.5.1.2-linux-x64.tar.gz
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then JH=$JAVA_HOME; else
  JH=$(ls -d "$OUT"/jdk/amazon-corretto-25.0.5.1.2* 2>/dev/null | head -1)
  if [ -z "$JH" ]; then
    command -v tar >/dev/null && command -v gzip >/dev/null || dnf install -y -q tar gzip >/dev/null 2>&1
    log "downloading $URL"; mkdir -p "$OUT/jdk"
    curl -fsSL --retry 3 -o "$OUT/jdk/c.tgz" "$URL" || { echo "DOWNLOAD FAILED" | tee "$S"; exit 1; }
    sha256sum "$OUT/jdk/c.tgz" > "$L/corretto.sha256"
    tar -xzf "$OUT/jdk/c.tgz" -C "$OUT/jdk" || { echo "UNTAR FAILED" | tee "$S"; exit 1; }
    rm -f "$OUT/jdk/c.tgz"; JH=$(ls -d "$OUT"/jdk/amazon-corretto-25.0.5.1.2* 2>/dev/null | head -1)
  fi
fi
J=$JH/bin/java
[ -n "$JH" ] && [ -x "$J" ] || { echo "NO JAVA ($JH)" | tee "$S"; exit 1; }
"$J" -version > "$L/java-version.txt" 2>&1; echo "JAVA_HOME=$JH" >> "$L/java-version.txt"
grep -q "25.0.5.1.2" "$L/java-version.txt" || { echo "WRONG JAVA: $(cat "$L/java-version.txt")" | tee "$S"; exit 1; }
CL=$OUT/classes; mkdir -p "$CL"
"$JH/bin/javac" -nowarn -d "$CL" "$HERE"/src/*.java "$HERE"/../HeapEdge.java > "$L/javac.txt" 2>&1 || { echo "JAVAC FAILED" | tee "$S"; cat "$L/javac.txt"; exit 1; }
JW() { "$J" "$@" 2>&1 | grep -v -E "^WARNING: (sun.misc.Unsafe|A terminally deprecated|Please consider reporting)"; return "${PIPESTATUS[0]}"; }
CPUS=($(awk '/Cpus_allowed_list/{print $2}' /proc/self/status | tr ',' '\n' | awk -F- '{if(NF==1)print $1; else for(i=$1;i<=$2;i++)print i}'))
NCPU=${#CPUS[@]}

PROD="-Xms1g -Xmx35g -XX:+UseG1GC -XX:ObjectAlignmentInBytes=16 -XX:+DisableExplicitGC -XX:-OmitStackTraceInFastThrow"
NI="-XX:CompileCommand=quiet -XX:CompileCommand=dontinline,OverRead2::f"
APIS="-XX:+UnlockDiagnosticVMOptions -XX:ArrayOperationPartialInlineSize=0"
CFGS="a_prod b_prod_noRBZ c_prod_Xint d_a8_35g e_a8_31g f_a8_32g"
cfg() { case $1 in a_prod) echo "$PROD";; b_prod_noRBZ) echo "$PROD -XX:-ReduceBulkZeroing";; c_prod_Xint) echo "$PROD -Xint";;
  d_a8_35g) echo "-Xms1g -Xmx35g -XX:+UseG1GC";; e_a8_31g) echo "-Xms1g -Xmx31g -XX:+UseG1GC";; f_a8_32g) echo "-Xms1g -Xmx32g -XX:+UseG1GC";; esac; }
VARS="inl ni apis0 apis0_ni avx2 avx2_ni avx3 avx3_ni"
var() { case $1 in inl) echo "";; ni) echo "$NI";; apis0) echo "$APIS";; apis0_ni) echo "$APIS $NI";;
  avx2) echo "-XX:UseAVX=2";; avx2_ni) echo "-XX:UseAVX=2 $NI";; avx3) echo "-XX:UseAVX=3";; avx3_ni) echo "-XX:UseAVX=3 $NI";; esac; }
FLAGRE=' (UseCompressedOops|UseCompressedClassPointers|ObjectAlignmentInBytes|ReduceBulkZeroing|G1HeapRegionSize|UseAVX|MaxVectorSize|ArrayOperationPartialInlineSize|MaxHeapSize|UseCompactObjectHeaders|UseNUMA) '

# ------------------------------------------------------------ 0. environment
if has env; then
  log "phase env"
  { date -u; uname -a; (lscpu 2>/dev/null || head -30 /proc/cpuinfo); grep -m1 flags /proc/cpuinfo; echo "nproc=$(nproc) allowed=$NCPU"; free -m; uptime; } > "$L/env-host.txt" 2>&1
  JW -Xlog:os+cpu -version > "$L/env-os-cpu.txt"
  for c in $CFGS; do
    JW $(cfg $c) -XX:+PrintFlagsFinal -version | grep -E "$FLAGRE" > "$L/flags-$c.txt"
    JW $(cfg $c) -Xlog:gc+init -version | grep -E "gc,init" > "$L/gcinit-$c.txt"
  done
  for v in $VARS; do JW $PROD $(var $v) -XX:+PrintFlagsFinal -version | grep -E "warning|$FLAGRE" > "$L/flags-a_prod-$v.txt"; done
  for v in default avx2; do o=; [ $v = avx2 ] && o=-XX:UseAVX=2
    JW $o -XX:+UnlockDiagnosticVMOptions -XX:+PrintStubCode -version | awk '/^StubRoutines::jlong_disjoint_arraycopy /{p=1} p{print} p&&/\[\/MachCode\]/{exit}' > "$L/stubcode-jlong_disjoint_arraycopy-$v.txt"
  done
fi

# ------------------------------------------------------------ 1. over-read matrix (separate JVM per run)
if has matrix; then
  log "phase matrix"; M=$L/matrix; mkdir -p "$M"
  for c in $CFGS; do
    case $c in a_prod|b_prod_noRBZ) n=$RUNS_MAIN; vs=$VARS;; c_prod_Xint) n=$RUNS_SEC; vs=inl;; *) n=$RUNS_SEC; vs=$VARS;; esac
    for v in $vs; do for r in $(seq -w 1 "$n"); do JW $(cfg $c) $(var $v) -cp "$CL" OverRead2 > "$M/${c}__${v}__r${r}.log" 2>&1; done; done
    log "  matrix $c done"
  done
fi

# ------------------------------------------------------------ 2. forced heap-edge crash test (Epsilon)
EPS="-XX:+UnlockExperimentalVMOptions -XX:+UseEpsilonGC -XX:-EpsilonElasticTLAB -XX:TLABSize=4m -XX:-ResizeTLAB -XX:-CreateCoredumpOnCrash -Xlog:gc+init -XX:+PrintCompilation"
HNI="-XX:CompileCommand=quiet -XX:CompileCommand=dontinline,HeapEdge::f"
CRASHES="e16|16|-Xms256m -Xmx258m|
e16_ni|16|-Xms256m -Xmx258m|$HNI
e16_apis0|16|-Xms256m -Xmx258m|$APIS
e16_avx2|16|-Xms256m -Xmx258m|-XX:UseAVX=2
e16_full|16|-Xms256m -Xmx256m|
e8|8|-Xms256m -Xmx258m|
e8_ni|8|-Xms256m -Xmx258m|$HNI
e16_noRBZ|16|-Xms256m -Xmx258m|-XX:-ReduceBulkZeroing
e16_noRBZ_ni|16|-Xms256m -Xmx258m|-XX:-ReduceBulkZeroing $HNI"
if has crash; then
  log "phase crash"; C=$L/crash; mkdir -p "$C"
  while IFS='|' read -r name al heap extra; do
    n=3; [ $name = e16_full ] && n=1
    for r in $(seq 1 $n); do
      ( cd "$C" && JW $EPS -XX:ObjectAlignmentInBytes=$al $heap $extra -XX:ErrorFile="$C/hs_err_${name}_r$r.log" -cp "$CL" HeapEdge > "$C/${name}_r$r.log" 2>&1 < /dev/null; echo "exit=$?" >> "$C/${name}_r$r.log" )
    done
  done <<< "$CRASHES"
fi

KS=$OUT/ks.p12
if has tls || has perf; then [ -f "$KS" ] || "$JH/bin/keytool" -genkeypair -alias k -keyalg EC -groupname secp256r1 -sigalg SHA256withECDSA \
  -dname CN=localhost -validity 3650 -keystore "$KS" -storetype PKCS12 -storepass changeit -keypass changeit > "$L/keytool.txt" 2>&1; fi

# ------------------------------------------------------------ 3. TLS 1.3 path check
if has tls; then
  log "phase tls"
  JW $PROD -XX:+UnlockDiagnosticVMOptions -XX:+PrintCompilation -XX:+PrintInlining -cp "$CL" TlsLoop check "$KS" 1024 15 "$L/tls-result.txt" > "$L/tls-printinlining.log" 2>&1
  { grep -E '^ *[0-9]+ +[0-9]+ .* 4 +sun\.security\.ssl\.(SSLCipher\$T13Gcm(Read|Write)CipherGenerator\$Gcm(Read|Write)Cipher::(decrypt|encrypt)|Authenticator\$TLS13Authenticator::acquireAuthenticationBytes) ' "$L/tls-printinlining.log"
    grep -E -A4 'TLS13Authenticator::acquireAuthenticationBytes \([0-9]+ bytes\) +inline' "$L/tls-printinlining.log" | cut -c1-260; } > "$L/tls-inlining-extract.txt"
fi

# ------------------------------------------------------------ 4. perf: A (current flags) vs D (A + -XX:-ReduceBulkZeroing) [vs E]
PCFG="A D"; [ "$PERF_E" = 1 ] && PCFG="A D E"
pcfg() { case $1 in A) echo "$PROD";; D) echo "$PROD -XX:-ReduceBulkZeroing";; E) echo "-Xms1g -Xmx31g -XX:+UseG1GC -XX:+DisableExplicitGC -XX:-OmitStackTraceInFastThrow";; esac; }
BENCHES="copyOfRange_5 copyOfRange_16 copyOfRange_64 copyOfRange_1024 copyOfRange_65536 copyOf_5 copyOf_16 copyOf_64 copyOf_1024 copyOf_65536 clone_16 clone_1024 arrayListGrow_1000 stringBuilder_100 utf8RoundTrip_200 tls_1024 tls_16384"
pjob() { # bench cfg fork slot -- each slot is pinned to its own 4 CPUs
  local pin=""; [ $NSLOT -gt 1 ] && command -v taskset >/dev/null && pin="taskset -c ${CPUS[$(( $4*4 ))]},${CPUS[$(( $4*4+1 ))]},${CPUS[$(( $4*4+2 ))]},${CPUS[$(( $4*4+3 ))]}"
  case $1 in tls_*) $pin "$J" $(pcfg $2) -cp "$CL" TlsLoop perf "$KS" ${1#tls_} 8 10 500 "$2" "$3" 2>&1;;
             *) $pin "$J" $(pcfg $2) -cp "$CL" Bench "$1" 5 10 250 "$2" "$3" 2>&1;; esac | grep '^PERF' | sed "s/\$/ slot=$4/" >> "$P/$1.s$4.log"; }
if has perf; then
  NSLOT=$(( NCPU / 4 )); [ $NSLOT -gt 4 ] && NSLOT=4; [ $NSLOT -lt 1 ] && NSLOT=1
  log "phase perf (forks=$FORKS cfgs=$PCFG slots=$NSLOT x 4 CPUs, load $(cut -d' ' -f1-3 /proc/loadavg))"
  P=$L/perf; mkdir -p "$P"; cat /proc/loadavg > "$P/loadavg-before.txt"
  for f in $(seq 1 "$FORKS"); do for b in $BENCHES; do for c in $PCFG; do echo "$b $c $f"; done; done; done > "$P/jobs.txt"
  for s in $(seq 0 $((NSLOT-1))); do
    ( i=0; while read -r b c f; do [ $((i % NSLOT)) -eq $s ] && pjob "$b" "$c" "$f" "$s" < /dev/null; i=$((i+1)); done < "$P/jobs.txt" ) &
  done; wait
  cat /proc/loadavg > "$P/loadavg-after.txt"
fi

# ------------------------------------------------------------ 5. memory: retained heap of a synthetic graph
if has mem; then
  log "phase mem"
  for spec in "m_a16_35g:-XX:ObjectAlignmentInBytes=16 -Xmx35g" "m_a8_31g:-Xmx31g" "m_a8_32g:-Xmx32g" "m_a16_31g:-XX:ObjectAlignmentInBytes=16 -Xmx31g"; do
    for r in 1 2; do JW -XX:+UseG1GC -Xms1g ${spec#*:} -XX:+PrintFlagsFinal -cp "$CL" MemGraph 1500000 | grep -E "MEM|UseCompressedOops |ObjectAlignmentInBytes " > "$L/mem-${spec%%:*}-r$r.log"; done
  done
fi

# ------------------------------------------------------------ 6. G1 natural heap-edge stress (prod flags except -XX:-DisableExplicitGC)
SPROD="-Xms1g -Xmx35g -XX:+UseG1GC -XX:-DisableExplicitGC -XX:-OmitStackTraceInFastThrow -XX:-CreateCoredumpOnCrash"
STRESS="s_a16|-XX:ObjectAlignmentInBytes=16
s_a16_noRBZ|-XX:ObjectAlignmentInBytes=16 -XX:-ReduceBulkZeroing
s_a8|"
if has stress; then
  log "phase stress (${STRESS_MIN} min per config, live set ${STRESS_LOW_GB}-${STRESS_HIGH_GB} GB, period ${STRESS_PERIOD}s)"
  while IFS='|' read -r name extra; do
    D=$L/stress/$name; mkdir -p "$D"; end=$(( $(date +%s) + STRESS_MIN*60 )); k=0
    while [ $(( end - $(date +%s) )) -gt 20 ] && [ $k -lt 300 ]; do k=$((k+1)); left=$(( end - $(date +%s) ))
      ( cd "$D" && JW $SPROD $extra -XX:ErrorFile="$D/hs_err_run$k.log" -Xlog:gc,gc+ergo+heap=debug:file="$D/gc_run$k.log":uptime \
          -cp "$CL" StressG1 $left $STRESS_HIGH_GB $STRESS_LOW_GB $STRESS_PERIOD > "$D/run$k.log" 2>&1 < /dev/null; echo "exit=$?" >> "$D/run$k.log" )
    done
    log "  stress $name done ($k JVM runs)"
  done <<< "$STRESS"
fi

# ------------------------------------------------------------ summary
log "writing summary"
{
echo "C2 rounded-arraycopy over-read suite  $(date -u)  elapsed $(el)s  host $(cat /proc/sys/kernel/hostname 2>/dev/null)"
sed -n 2p "$L/java-version.txt"
grep -i -m1 -E '^model name' /proc/cpuinfo; echo "cpus allowed=$NCPU nproc=$(nproc) mem=$(awk '/MemTotal/{print int($2/1048576)"GiB"}' /proc/meminfo)"
echo "avx512 cpu flags: $(grep -m1 flags /proc/cpuinfo | tr ' ' '\n' | grep avx512 | tr '\n' ' ')"
[ -f "$L/env-os-cpu.txt" ] && grep -m1 -o "CPU: total.*" "$L/env-os-cpu.txt" | cut -c1-700
[ -f "$L/flags-a_prod-inl.txt" ] && echo "a_prod JVM flags: $(awk '/UseAVX|MaxVectorSize|ArrayOperationPartialInlineSize|UseNUMA/{printf "%s=%s ", $2, $4}' "$L/flags-a_prod-inl.txt")"
for v in default avx2; do f=$L/stubcode-jlong_disjoint_arraycopy-$v.txt; [ -s "$f" ] || continue
  hex=$(grep -E '^ +0x' "$f" | sed -E 's/^ +0x[0-9a-f]+: //; s/[ |]//g' | tr -d '\n')
  echo "stub jlong_disjoint_arraycopy ($v): $(head -1 "$f" | grep -o '([0-9]* bytes)'); kmovq k,r64 (c4e1fb92) x$(grep -o c4e1fb92 <<< "$hex" | wc -l), AVX2 vmovdqu ymm (c5fe6f) x$(grep -o c5fe6f <<< "$hex" | wc -l)"
done
echo
if [ -d "$L/matrix" ]; then
  echo "== 1. over-read matrix: leakRuns = JVM runs with leaks after warm-up (PoC criterion: i>1M of 2M calls); anyLeak = runs with any leaked call"
  echo "   per run: F = all 999,999 post-warm-up calls leaked, . = none, (n) = n leaked"
  printf "%-13s %-9s %-8s %-7s %-5s %-3s %-3s %s\n" config variant leakRuns anyLeak cOops al AVX "per run"
  for c in $CFGS; do co=$(awk '$2=="UseCompressedOops"{print $4}' "$L/flags-$c.txt" 2>/dev/null); al=$(awk '$2=="ObjectAlignmentInBytes"{print $4}' "$L/flags-$c.txt" 2>/dev/null)
    for v in $VARS; do ls "$L/matrix/${c}__${v}__"r*.log >/dev/null 2>&1 || continue
      ax=$(JW $(cfg $c) $(var $v) -XX:+PrintFlagsFinal -version 2>/dev/null | awk '$2=="UseAVX"{print $4}')
      per=$(for f in "$L/matrix/${c}__${v}__"r*.log; do x=$(grep -o 'leaksAfterWarmup=[0-9]*' "$f" | cut -d= -f2); echo -n "${x:-ERR} "; done)
      tot=$(echo $per | wc -w); lk=$(for x in $per; do [ "$x" != 0 ] && echo x; done | wc -l)
      per=$(for x in $per; do case $x in 999999) echo -n F;; 0) echo -n .;; *) echo -n "($x)";; esac; done)
      any=$(cat "$L/matrix/${c}__${v}__"r*.log | grep -o 'leaksTotal=[0-9]*' | grep -vc 'leaksTotal=0$')
      printf "%-13s %-9s %-8s %-7s %-5s %-3s %-3s %s\n" "$c" "$v" "$lk/$tot" "$any/$tot" "$co" "$al" "$ax" "$per"
    done; done
  for c in $CFGS; do echo "  $c [$(cfg $c)]: $(awk '/G1HeapRegionSize|UseCompressedOops |ReduceBulkZeroing/{printf "%s=%s ", $2, $4}' "$L/flags-$c.txt") $(grep -o 'Compressed Oops: .*' "$L/gcinit-$c.txt")"; done
  grep -h warning "$L"/flags-a_prod-*.txt | sort -u | sed 's/^/  /'; echo
fi
if [ -d "$L/crash" ]; then
  echo "== 2. forced heap-edge crash (Epsilon; byte[13] = last 32 bytes before PROT_NONE tail; _ni = f() not inlined)"
  while IFS='|' read -r name al heap extra; do n=0; nc=0; nr=0; np=0; first=""
    for f in "$L/crash/${name}"_r*.log; do [ -f "$f" ] || continue; n=$((n+1)); r=${f##*_r}; r=${r%.log}; h=$L/crash/hs_err_${name}_r$r.log
      grep -q 'PLACEMENT OK' "$f" && np=$((np+1)); grep -q RETURNED "$f" && nr=$((nr+1))
      if [ -f "$h" ]; then nc=$((nc+1)); [ -n "$first" ] && continue
        fr=$(grep -m1 -A1 'Problematic frame' "$h" | tail -1 | sed -E 's/^# *//; s/ 0x[0-9a-f]+$//')
        si=$(grep -m1 '^siginfo' "$h" | grep -oE 'SEGV_[A-Z]+|si_addr: 0x[0-9a-f]+' | tr '\n' ' ')
        rg=$(grep -E -m3 '^(RAX|RSP|R8 )' "$h" | tr ',' '\n' | grep -E 'RDI|RDX|R8 ' | tr -d ' ' | tr '\n' ' ')
        first="$(grep -o 'src@0x[0-9a-f]*' "$f" | head -1) | $fr | $si| $rg| insn@pc $(awk '/^=>/{sub(/^=>0x[0-9a-f]+: */,""); print; exit}' "$h" | cut -c1-15)"; fi
    done
    [ $n -gt 0 ] && echo "  $name al=$al [$heap $extra]: crashes=$nc/$n placementOK=$np/$n f()returned=$nr/$n $( [ $nr -gt 0 ] && grep -h -o 'dstPadding=0x[0-9a-f]*' "$L/crash/${name}"_r*.log | sort | uniq -c | tr -s ' ' | tr '\n' ' ')"
    [ -n "$first" ] && echo "    $first"
  done <<< "$CRASHES"
  h=$(ls "$L"/crash/hs_err_e16_r*.log 2>/dev/null | head -1)
  if [ -n "$h" ]; then e=$(grep -m1 -oE 'space [0-9]+K.*' "$h" | sed -E 's/.*, 0x0*([0-9a-f]+)\)$/\1/')
    echo "  $(basename "$h"): $(grep -m1 -oE 'space [0-9]+K.*' "$h"); maps at heap end: $(grep -E "^[0-9a-f]+-$e |^$e-" "$h" | tr -s ' ' | tr '\n' ';')"
    echo "  hs_err $(grep -m1 -o 'CPU: total.*' "$h" | cut -c1-600)"; fi
  echo "  (insn@pc: 62.. = EVEX/AVX-512, c4/c5 = VEX, 48 = legacy REX.W mov)"; echo
fi
if [ -f "$L/tls-inlining-extract.txt" ]; then
  echo "== 3. TLS 1.3 path (config a, SSLEngine loopback, PrintInlining)"; sed 's/^/  /' "$L/tls-result.txt" 2>/dev/null
  sed -E 's/^ {20,}/    /; s/ {2,}/ /g' "$L/tls-inlining-extract.txt" | grep -E 'acquireAuthenticationBytes|copyOfRange|System::arraycopy' | cut -c1-200 | head -14; echo
fi
if [ -d "$L/perf" ]; then
  echo "== 4. perf: value = per-fork mean of 10 measured iterations; mean+-sd over forks; diff vs A with 95% CI (t~2.1)"
  echo "  loadavg before: $(cut -d" " -f1-3 "$L/perf/loadavg-before.txt")  after: $(cut -d" " -f1-3 "$L/perf/loadavg-after.txt" 2>/dev/null)  pinning: $(command -v taskset >/dev/null && echo taskset, 4 CPUs per slot || echo none)"
  for b in $BENCHES; do ls "$L/perf/$b".s*.log >/dev/null 2>&1 || continue
    cat "$L/perf/$b".s*.log | awk -v B="$b" '{ delete m; for(i=2;i<=NF;i++){split($i,kv,"="); m[kv[1]]=kv[2]} if (m["iter"]>=0) { k=m["cfg"]" "m["fork"]; s[k]+=m["val"]; n[k]++; u=m["unit"] } }
      END { for (k in s) { split(k,q," "); c=q[1]; v=s[k]/n[k]; S[c]+=v; SS[c]+=v*v; N[c]++ }
        for (c in N) { mu[c]=S[c]/N[c]; sd[c]=(N[c]>1)?sqrt((SS[c]-N[c]*mu[c]*mu[c])/(N[c]-1)):0 }
        line=sprintf("  %-18s %-5s", B, u); split("A D E", o, " ")
        for (j=1;j<=3;j++) { c=o[j]; if (!(c in N)) continue; line=line sprintf(" %s=%.4g+-%.2g", c, mu[c], sd[c])
          if (c!="A" && ("A" in N)) { d=(mu[c]/mu["A"]-1)*100; ci=2.1*100*sqrt((sd["A"]/mu["A"])^2/N["A"]+(sd[c]/mu[c])^2/N[c]); line=line sprintf(" [%s/A %+.1f%% +-%.1f%%%s]", c, d, ci, (N["A"]<2||N[c]<2)?" n<2":((d>ci||d<-ci)?" SIGNIF":"")) } }
        print line " n=" N["A"] }'
  done; echo "  (ns_op lower is better, MB_s higher is better; SIGNIF = outside 95% CI)"; echo
fi
if ls "$L"/mem-*.log >/dev/null 2>&1; then
  echo "== 5. memory (synthetic: 1.5M HashMap<String,Val> + ArrayList; retained heap after System.gc())"
  for f in "$L"/mem-*.log; do echo "  $(basename "$f" .log): cOops=$(awk '$2=="UseCompressedOops"{print $4}' "$f") align=$(awk '$2=="ObjectAlignmentInBytes"{print $4}' "$f") $(grep -o 'MEM.*' "$f")"; done; echo
fi
if [ -d "$L/stress" ]; then
  echo "== 6. G1 natural heap-edge stress [$SPROD] (only -XX:-DisableExplicitGC differs from prod: System.gc() at each LOW phase)"
  while IFS='|' read -r name extra; do D=$L/stress/$name; [ -d "$D" ] || continue
    nr=$(ls "$D"/run*.log 2>/dev/null | wc -l); nc=$(ls "$D"/hs_err_run*.log 2>/dev/null | wc -l)
    cm=$(grep -h -oE 'committedMB=[0-9]+' "$D"/run*.log | cut -d= -f2 | sort -n | sed -n '1p;$p' | tr '\n' '-')
    calls=$(grep -h -oE '^t=.* calls=[0-9]+' "$D"/run*.log | sed 's/.*calls=//' | awk '{s+=$1} END{print s+0}')
    echo "  $name [$extra]: JVM runs=$nr crashes=$nc committedMB min-max=${cm%-} $(grep -h -m1 STRESSRESULT "$D"/run*.log | cut -c14-) $(grep -h -o 'badCopies=[1-9][0-9]*' "$D"/run*.log | head -1)"
    [ $nc -gt 0 ] && { echo "    frames: $(for h in "$D"/hs_err_run*.log; do grep -m1 -A1 'Problematic frame' "$h" | tail -1 | sed -E 's/^# *//; s/ 0x[0-9a-f]+$//'; done | sort | uniq -c | tr -s ' ' | tr '\n' ';')"
      echo "    signals: $(for h in "$D"/hs_err_run*.log; do grep -m1 '^siginfo' "$h" | grep -oE 'SEGV_[A-Z]+'; done | sort | uniq -c | tr -s ' ' | tr '\n' ';')"
      echo "    seconds to crash: $(for h in "$D"/hs_err_run*.log; do grep -m1 -oE 'elapsed time: [0-9.]+' "$h" | cut -d' ' -f3 | cut -d. -f1; done | sort -n | tr '\n' ' ' | cut -c1-300)"
      for h in $(ls "$D"/hs_err_run*.log | head -3); do echo "    $(basename "$h"): $(grep -m1 '^siginfo' "$h" | grep -oE 'si_addr: 0x[0-9a-f]+') | $(grep -m1 -oE 'garbage-first heap.*' "$h" | cut -c1-110) | region of si_addr-1: $(a=$(grep -m1 -oE 'si_addr: 0x[0-9a-f]+' "$h" | cut -d' ' -f2); awk -F'|' -v A="$a" '/^\| *[0-9]+\|0x/{split($3,r,","); gsub(/ /,"",r[3]); if (r[3]==A) {print $2 "|" $5 "|" $4; exit}}' "$h" | tr -s ' ')"; done; }
  done <<< "$STRESS"; echo
fi
echo "raw logs: $L"
} > "$S" 2>&1
log "done; summary $(wc -c < "$S") bytes"
echo "ALL DONE"
