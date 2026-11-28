#!/usr/bin/env bash
# build.sh: build NL2KIF.
#
# Usage: ./build.sh [OPTIONS]
#   (no options)     compile the Java sources into build/, if they changed since the last build
#   --force          compile even if nothing changed
#   --clean          remove build/ (and nl2kif.jar) first
#   --grammar        also (re)build sumo.grammar from SUMO
#   --sumo DIR       the SUMO checkout to build the grammar from
#                    (default: $SUMO_DIR, else ~/.nl2kif/sumo, else ../sumo)
#   --development    include SUMO's development/ .kif files: builds sumo-dev.grammar (start.sh
#                    --development uses it, with a sigma-rs database of the same files)
#   --jar            also make nl2kif.jar (java -jar nl2kif.jar translate sumo.grammar ...)
#   --test           also run the regression tests (tests/nl2kif-tests.txt -> status.html); the
#                    question-answer tests use the toy provers in tools/, so no sigma-rs is needed
#   --selftest       also run the template round trips (slower)
#   -h, --help       this help
# Environment: JAVA_OPTS (e.g. -Xmx4g for the grammar build), SUMO_DIR, NL2KIF_HOME.
#
# The grammar records the .kif files it was built from; it is rebuilt when they
# changed (a git pull in SUMO) or --development was switched, so NL2KIF and sigma-rs
# (which nl2kif loads from the same record) always have the same files.
# The build is current when build/.compiled holds the checksum of the sources
# (not their times: unzip keeps an archive's old file times). start.sh and
# wiki2kif.sh use the same stamp, so they skip compiling after ./build.sh.

set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BUILD="$HERE/build"
SRC="$HERE/src/englishtokif"
GRAMMAR="$HERE/sumo.grammar"
NL2KIF_HOME="${NL2KIF_HOME:-$HOME/.nl2kif}"
JAVA_OPTS="${JAVA_OPTS:-}"

if [ -t 1 ]; then B=$'\e[1m' G=$'\e[32m' R=$'\e[31m' Y=$'\e[33m' N=$'\e[0m'; else B="" G="" R="" Y="" N=""; fi
step() { echo "${B}==> $*${N}"; }
ok()   { echo "    ${G}✓${N} $*"; }
warn() { echo "    ${Y}warning:${N} $*" >&2; }
die()  { echo "${R}error:${N} $1" >&2; shift; for h in "$@"; do echo "  -> $h" >&2; done; exit 1; }
usage() { sed -n '2,21p' "$0" | sed 's/^# \{0,1\}//'; }

FORCE=0 CLEAN=0 DO_GRAMMAR=0 DO_JAR=0 DO_TEST=0 DO_SELFTEST=0 SUMO_ARG="" DEVELOPMENT=0
while [ $# -gt 0 ]; do
  case "$1" in
    --force) FORCE=1 ;;
    --clean) CLEAN=1 ;;
    --grammar) DO_GRAMMAR=1 ;;
    --sumo) [ $# -ge 2 ] || die "--sumo needs a directory"; SUMO_ARG="$2"; DO_GRAMMAR=1; shift ;;
    --jar) DO_JAR=1 ;;
    --development) DEVELOPMENT=1 ;;
    --test) DO_TEST=1 ;;
    --selftest) DO_SELFTEST=1 ;;
    -h|--help) usage; exit 0 ;;
    *) die "unknown option $1" "see ./build.sh --help" ;;
  esac
  shift
done

# ---------------------------------------------------------------- the JDK
command -v javac >/dev/null 2>&1 || die "no Java compiler (javac) found: NL2KIF needs a JDK, 17 or later" \
  "install one (e.g. sudo apt install openjdk-17-jdk, or brew install openjdk@17), or run ./start.sh, which offers to"
JV="$(javac -version 2>&1 | sed -n 's/^javac \([0-9]*\).*/\1/p' | head -n1)"
[ -n "$JV" ] && [ "$JV" -ge 17 ] 2>/dev/null || die "javac ${JV:-of unknown version} is too old: NL2KIF needs JDK 17 or later" \
  "install a newer JDK and make sure 'javac -version' shows it"
[ -d "$SRC" ] || die "no sources at $SRC" "run build.sh from the nl2kif folder it is in"

# ---------------------------------------------------------------- compile
if [ "$CLEAN" = 1 ]; then
  step "Cleaning"
  rm -rf "$BUILD" "$HERE/nl2kif.jar"
  ok "removed build/ and nl2kif.jar"
fi

step "Compiling NL2KIF"
SUM="$(cat "$SRC"/*.java | cksum | cut -d' ' -f1)"
if [ "$FORCE" = 0 ] && [ -f "$BUILD/englishtokif/Main.class" ] && [ "$(cat "$BUILD/.compiled" 2>/dev/null)" = "$SUM" ]; then
  ok "up to date ($(ls "$SRC"/*.java | wc -l | tr -d ' ') sources)"
else
  mkdir -p "$BUILD"
  rm -f "$BUILD/.compiled"
  if ! javac -encoding UTF-8 -Xlint:none -d "$BUILD" "$SRC"/*.java 2> "$BUILD/compile.log"; then
    grep -v '^Picked up' "$BUILD/compile.log" | head -n 30 >&2
    die "compiling failed (full output in $BUILD/compile.log)"
  fi
  echo "$SUM" > "$BUILD/.compiled"
  ok "compiled $(ls "$SRC"/*.java | wc -l | tr -d ' ') sources into build/"
fi

# ---------------------------------------------------------------- grammar
DEV_ARG=()
if [ "$DEVELOPMENT" = 1 ]; then GRAMMAR="$HERE/sumo-dev.grammar"; DEV_ARG=(--development); fi
STALE=""
if [ "$DO_GRAMMAR" = 0 ] && [ -s "$GRAMMAR" ]; then
  STALE="$(java $JAVA_OPTS -cp "$BUILD" englishtokif.Main kb-check "$GRAMMAR" ${DEV_ARG[@]+"${DEV_ARG[@]}"} 2>/dev/null | grep '^stale' || true)"
fi
if [ "$DO_GRAMMAR" = 1 ] || [ ! -s "$GRAMMAR" ] || [ -n "$STALE" ]; then
  step "Building the SUMO grammar$([ "$DEVELOPMENT" = 1 ] && echo " (with SUMO's development/ files)")"
  [ -n "$STALE" ] && { echo "    it is out of date:"; echo "$STALE" | head -n 5 | sed 's/^stale: /      /'; }
  SUMO_DIR="${SUMO_ARG:-${SUMO_DIR:-}}"
  for gr in "$GRAMMAR" "$HERE/sumo.grammar" "$HERE/sumo-dev.grammar"; do    # the checkout a grammar was built from
    [ -z "$SUMO_DIR" ] && [ -s "$gr" ] || continue
    first="$(awk -F'\t' '$1=="KBFILE" && $2=="sumo" {print $3; exit}' "$gr" 2>/dev/null || true)"
    [ -n "$first" ] && [ -f "$(dirname "$first")/Merge.kif" ] && SUMO_DIR="$(dirname "$first")"
  done
  if [ -z "$SUMO_DIR" ]; then
    for d in "$NL2KIF_HOME/sumo" "$HERE/../sumo" "$HOME/workspace/sumo"; do
      [ -f "$d/Merge.kif" ] && { SUMO_DIR="$d"; break; }
    done
  fi
  if [ -z "$SUMO_DIR" ] || [ ! -f "$SUMO_DIR/Merge.kif" ]; then
    msg="no SUMO checkout found${SUMO_DIR:+ at $SUMO_DIR}"
    if [ "$DO_GRAMMAR" = 1 ]; then
      die "$msg" "give one with --sumo DIR (git clone https://github.com/ontologyportal/sumo)" \
          "or run ./start.sh --setup-only, which clones it into ~/.nl2kif/sumo"
    fi
    warn "$msg, so $GRAMMAR (missing) was not built: use --sumo DIR, or ./start.sh --setup-only"
  else
    [ -d "$SUMO_DIR/WordNetMappings" ] || warn "$SUMO_DIR has no WordNetMappings directory: the grammar will lack WordNet's words"
    echo "    from $SUMO_DIR..."
    if java $JAVA_OPTS -cp "$BUILD" englishtokif.Main build "$GRAMMAR.tmp" "$SUMO_DIR" "$HERE/data/extra-formats.kif" \
         "$HERE/data/extra-terms.kif" "$HERE/data/tense.kif" "$HERE/data/example.kif" ${DEV_ARG[@]+"${DEV_ARG[@]}"} > "$BUILD/grammar.log" 2>&1; then
      mv "$GRAMMAR.tmp" "$GRAMMAR"
      ok "built $(basename "$GRAMMAR") ($(du -h "$GRAMMAR" | cut -f1))"
    else
      rm -f "$GRAMMAR.tmp"
      grep -v '^Picked up' "$BUILD/grammar.log" | tail -n 12 >&2
      die "building the grammar failed (full output in $BUILD/grammar.log)" \
          "if it ran out of memory, give Java more: JAVA_OPTS=-Xmx4g ./build.sh --grammar"
    fi
  fi
fi

# ---------------------------------------------------------------- jar
if [ "$DO_JAR" = 1 ]; then
  step "Making nl2kif.jar"
  command -v jar >/dev/null 2>&1 || die "the jar tool is missing" "it comes with the JDK; check that the JDK's bin directory is on the PATH"
  jar --create --file "$HERE/nl2kif.jar" --main-class englishtokif.Main -C "$BUILD" englishtokif
  ok "nl2kif.jar ($(du -h "$HERE/nl2kif.jar" | cut -f1)): java -jar nl2kif.jar translate sumo.grammar"
fi

# ---------------------------------------------------------------- tests
run_status() {   # label, output page, arguments...
  local label="$1" page="$2"; shift 2
  [ -s "$GRAMMAR" ] || die "the tests need $GRAMMAR" "build it with ./build.sh --grammar"
  step "$label"
  local out="$BUILD/status.log"
  if ! (cd "$HERE" && java $JAVA_OPTS -cp "$BUILD" englishtokif.Main status "$GRAMMAR" "$@" -o "$page") > "$out" 2>&1; then
    grep -v '^Picked up' "$out" | tail -n 12 >&2
    die "the test run failed (full output in $out)"
  fi
  sed -n '/^status page written/,$p' "$out" | sed 's/^/    /'
}
if [ "$DO_TEST" = 1 ]; then
  TOYS=(--sigma "$HERE/tools/mock_sigma.py" --sigma-db "$BUILD/toy-sigma.lmdb" --vampire "$HERE/tools/mock_vampire.py" --prover-timeout 60)
  command -v python3 >/dev/null 2>&1 || { warn "no python3: the question-answer tests' answers are not checked"; TOYS=(); }
  rm -rf "$BUILD/toy-sigma.lmdb"
  run_status "Running the regression tests" "$HERE/status.html" "$HERE/tests/nl2kif-tests.txt" ${TOYS[@]+"${TOYS[@]}"}
fi
if [ "$DO_SELFTEST" = 1 ]; then
  run_status "Running the template round trips" "$HERE/selftest.html" --selftest
fi
echo "${B}done:${N} $(java -cp "$BUILD" englishtokif.Main --version 2>/dev/null | grep '^nl2kif')"
