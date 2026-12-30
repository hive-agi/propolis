#!/usr/bin/env bash
# ClojureScript gate, on Node.
#   1. Compiles and runs test-portable/propolis/portable_gate.cljc.
#   2. Compiles and loads every .cljc namespace under src, so a JVM-only call
#      in one of them goes red here. conformance/catalog is Clojure-only by its
#      own docstring.
# A compiler warning fails the gate. Run it from the repository root.
set -uo pipefail

cljs='org.clojure/clojurescript {:mvn/version "1.12.134"}'
# The compiled main.js looks for its files under the current folder, so this
# path is relative.
out=target/cljs-gate
rm -rf "$out"
mkdir -p "$out/gen/propolis"

{
  echo '(ns propolis.every-namespace'
  echo '  (:require'
  (cd src && find . -name '*.cljc' ! -path './propolis/conformance/catalog.cljc' | sort \
    | sed -e 's#^\./##' -e 's#\.cljc$##' -e 's#/#.#g' -e 's#_#-#g' -e 's#.*#   [&]#')
  echo '   ))'
  echo '(println "LOADED")'
} > "$out/gen/propolis/every_namespace.cljs"
count=$(grep -c '^   \[' "$out/gen/propolis/every_namespace.cljs")
[ "$count" -gt 0 ] || { echo "no .cljc namespace found under src"; exit 1; }

cp=$(clojure -Sdeps "{:deps {$cljs}}" -Spath) || exit 1
cp="$cp:test-portable:$out/gen"

compile() { # name, main namespace
  java -Xmx2g -cp "$cp" clojure.main -m cljs.main --target node \
    --output-dir "$out/$1" --output-to "$out/$1/main.js" -c "$2" > "$out/$1.log" 2>&1
  local rc=$? warnings
  # "methods" is on the compiler's list of reserved words. It renames the
  # Closure namespace of propolis.mcp.methods and propolis.acp.v1.methods and
  # says so on every compile; callers do not see the new name.
  warnings=$(grep WARNING "$out/$1.log" | grep -cv 'contains a reserved JavaScript keyword')
  echo "$1: compile exit $rc, $warnings warnings"
  if [ "$rc" -ne 0 ]; then tail -60 "$out/$1.log"; return 1; fi
  if [ "$warnings" -ne 0 ]; then grep -A8 WARNING "$out/$1.log"; return 1; fi
}

rc=0

if compile portable-gate propolis.portable-gate; then
  node "$out/portable-gate/main.js" > "$out/run.txt" 2>&1 || rc=1
  cat "$out/run.txt"
  grep -qE '^Ran [1-9][0-9]* tests' "$out/run.txt" || { echo "no test ran"; rc=1; }
else rc=1; fi

if compile every-namespace propolis.every-namespace; then
  node "$out/every-namespace/main.js" | grep -qx LOADED \
    && echo "every-namespace: $count namespaces loaded" \
    || { echo "every-namespace: not loaded"; rc=1; }
else rc=1; fi

[ "$rc" -eq 0 ] && echo "cljs-gate: OK" || echo "cljs-gate: FAILED"
exit $rc
