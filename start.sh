#!/usr/bin/env bash
# start.sh -- set up and start NL2KIF with its helpers:
#   1. checks for a Java JDK (17 or later) and git/curl,
#   2. compiles NL2KIF if the sources changed since the last build,
#   3. builds the SUMO grammar if there is none (cloning SUMO if needed),
#   4. checks the Frontier model LLM, which simplifies sentences by default: asks the
#      first time whether it may be used (and for an API key), then queries how much of its
#      token budget is used, with a notice at 50%, 75% and 90% and the time it resets (at
#      95% the local model is used instead); then starts the Ollama server and pulls the
#      local LLM model, the fallback (for --llm),
#   5. installs sigma-rs if needed and loads SUMO into its database (for --validate),
#   6. starts the NL2KIF translator, with every helper that is working.
#
# Anything that can be fetched without administrator rights (SUMO, the Ollama
# model, sigma-rs) is fetched automatically. Installing a JDK or Ollama itself
# needs sudo; the script asks first (or does it unasked with --yes). A helper
# that cannot be set up is left out with a warning and a suggestion, and
# NL2KIF starts without it -- unless --require-all is given.
#
# Usage: ./start.sh [OPTIONS] [-- TRANSLATE-OPTIONS-AND-SENTENCES...]
#   --model NAME      Ollama model for sentence simplification (default: llama3.1:8b)
#   --no-llm          don't simplify sentences with any LLM (neither Frontier model LLM nor Ollama)
#   --no-frontier     don't use the Frontier model LLM: only the local Ollama model
#   --frontier-model M  the Frontier model LLM's model name (default: NL2KIF_FRONTIER_MODEL, else NL2KIF's built-in default)
#   --no-sigma        don't use sigma-rs validation
#   --check-consistency  also ask sigma-rs's prover about contradictions with SUMO
#   --chat            start chat mode instead: statements are asserted to sigma-rs,
#                     questions are answered by its theorem prover (needs sigma-rs)
#   --yes             install system packages (JDK, Ollama) without asking
#   --require-all     stop with an error if Ollama or sigma-rs can't be set up
#   --setup-only      set everything up, then exit without starting the translator
#   --settings-file F with --setup-only: write what was set up to F, as shell variables
#                     (NL2KIF_GRAMMAR, NL2KIF_LLM, NL2KIF_USE_FRONTIER, NL2KIF_SIGMA_BIN, ...), for
#                     scripts such as wiki2kif.sh
#   --rebuild         recompile NL2KIF and rebuild the grammar
#   --development     also load SUMO's development/ .kif files, into both NL2KIF's grammar
#                     (sumo-dev.grammar) and sigma-rs (SUMO-dev.lmdb); off by default
#   --keep-ollama     leave an Ollama server this script started running on exit
#   -v N, --verbosity N  how much to report (also -v, -vv, -vvv): 0 (default) the steps, with
#                     a spinner during long ones; 1 adds timings and details of each step;
#                     2 shows the commands run and their output as it happens; 3 also traces
#                     this script (set -x). The level is passed on to NL2KIF.
#   -h, --help        this help
# Everything after "--" goes to "nl2kif translate", for example:
#   ./start.sh -- --tense now -n 3
#   ./start.sh -- "John walks to a store."
#
# Environment overrides:
#   NL2KIF_HOME   state and logs (default ~/.nl2kif), and the answer to whether Frontier model LLM may be used
#                 (frontier.properties) and its API key (anthropic-api-key), if kept there
#   ANTHROPIC_API_KEY  the API key for Frontier model LLM (else NL2KIF_HOME/anthropic-api-key)
#   SUMO_DIR      a SUMO checkout (default $NL2KIF_HOME/sumo, cloned if missing)
#   OLLAMA_HOST   the Ollama server (default http://127.0.0.1:11434)
#   SIGMA_BIN     the sigma-rs `sumo` binary (default: found on PATH or in ~/.sigmakee/bin)
#   SIGMA_DB      sigma-rs's SUMO database (default $NL2KIF_HOME/sigma/SUMO.lmdb)
#   NL2KIF_SIGMA_HOME  the SIGMA_HOME sigma-rs runs with (default $NL2KIF_HOME/sigma/home, so a
#                 SigmaKEE config.xml in ~/.sigmakee/KBs is not read; nl2kif doesn't need one)
#   JAVA_OPTS     options for the JVM (e.g. -Xmx4g)

set -uo pipefail

# ---------------------------------------------------------------- settings

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
NL2KIF_HOME="${NL2KIF_HOME:-$HOME/.nl2kif}"
export NL2KIF_HOME                       # NL2KIF keeps the answer about Frontier model LLM there
FRONTIER_MODEL="${NL2KIF_FRONTIER_MODEL:-}"   # empty: NL2KIF's default model
USE_FRONTIER=1 FRONTIER_STATE="off (--no-frontier)"
LOG_DIR="$NL2KIF_HOME/logs"
SUMO_DIR="${SUMO_DIR:-$NL2KIF_HOME/sumo}"
SUMO_REPO="https://github.com/ontologyportal/sumo"
GRAMMAR="$HERE/sumo.grammar"
BUILD="$HERE/build"
MODEL="${NL2KIF_MODEL:-llama3.1:8b}"
OLLAMA_URL="${OLLAMA_HOST:-http://127.0.0.1:11434}"
case "$OLLAMA_URL" in http://*|https://*) ;; *) OLLAMA_URL="http://$OLLAMA_URL" ;; esac
SIGMA_DB_GIVEN="${SIGMA_DB:-}"
SIGMA_DB="${SIGMA_DB:-$NL2KIF_HOME/sigma/SUMO.lmdb}"
DEVELOPMENT=0
SIGMA_BIN="${SIGMA_BIN:-}"
NL2KIF_SIGMA_HOME="${NL2KIF_SIGMA_HOME:-$NL2KIF_HOME/sigma/home}"
JAVA_OPTS="${JAVA_OPTS:-}"

VERBOSITY=0
SETTINGS_FILE=""
USE_LLM=1 USE_SIGMA=1 ASSUME_YES=0 REQUIRE_ALL=0 SETUP_ONLY=0 REBUILD=0 KEEP_OLLAMA=0 CONSISTENCY=0 CHAT=0
TRANSLATE_ARGS=()
while [ $# -gt 0 ]; do
  case "$1" in
    --model) [ $# -ge 2 ] || { echo "start.sh: --model needs a model name" >&2; exit 2; }; MODEL="$2"; shift ;;
    --no-llm) USE_LLM=0 USE_FRONTIER=0 FRONTIER_STATE="off (--no-llm)" ;;
    --no-frontier) USE_FRONTIER=0 ;;
    --frontier-model) [ $# -ge 2 ] || { echo "start.sh: --frontier-model needs a model name" >&2; exit 2; }; FRONTIER_MODEL="$2"; shift ;;
    --no-sigma) USE_SIGMA=0 ;;
    --check-consistency) CONSISTENCY=1 ;;
    --chat) CHAT=1 ;;
    --yes|-y) ASSUME_YES=1 ;;
    --require-all) REQUIRE_ALL=1 ;;
    --setup-only) SETUP_ONLY=1 ;;
    --settings-file) [ $# -ge 2 ] || die "--settings-file needs a file name"; SETTINGS_FILE="$2"; shift ;;
    --development) DEVELOPMENT=1 ;;
    --rebuild) REBUILD=1 ;;
    --keep-ollama) KEEP_OLLAMA=1 ;;
    -v|--verbosity|--verbose)
      if [ $# -ge 2 ] && [[ "$2" =~ ^[0-3]$ ]]; then VERBOSITY="$2"; shift; else VERBOSITY=1; fi ;;
    --verbosity=[0-3]) VERBOSITY="${1#--verbosity=}" ;;
    -vv) VERBOSITY=2 ;;
    -vvv) VERBOSITY=3 ;;
    -h|--help) sed -n '2,/^$/p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    --) shift; TRANSLATE_ARGS=("$@"); break ;;
    *) echo "start.sh: unknown option '$1' (options for the translator go after --; see ./start.sh --help)" >&2; exit 2 ;;
  esac
  shift
done

[ "$SETUP_ONLY" = 1 ] && KEEP_OLLAMA=1     # the translator will be started later: keep the server
[ "$VERBOSITY" -ge 3 ] && { PS4='+ start.sh:${LINENO}: '; set -x; }
mkdir -p "$LOG_DIR" || { echo "start.sh: cannot create $LOG_DIR" >&2; exit 1; }

# ---------------------------------------------------------------- output helpers

if [ -t 2 ]; then B=$'\033[1m' BLUE=$'\033[1;34m' GREEN=$'\033[1;32m' YELLOW=$'\033[1;33m' RED=$'\033[1;31m' R=$'\033[0m'
else B="" BLUE="" GREEN="" YELLOW="" RED="" R=""; fi
step() { printf '\n%s==>%s %s%s%s\n' "$BLUE" "$R" "$B" "$*" "$R" >&2; }
ok()   { printf '    %s✓%s %s\n' "$GREEN" "$R" "$*" >&2; }
info() { printf '    %s\n' "$*" >&2; }
warn() { printf '    %swarning:%s %s\n' "$YELLOW" "$R" "$*" >&2; }
hint() { printf '      %s→%s %s\n' "$YELLOW" "$R" "$*" >&2; }
die()  { # die MESSAGE [SUGGESTION...]
  printf '\n%serror:%s %s\n' "$RED" "$R" "$1" >&2; shift
  for s in "$@"; do printf '  %s→%s %s\n' "$YELLOW" "$R" "$s" >&2; done
  exit 1
}
have() { command -v "$1" >/dev/null 2>&1; }
# confirm QUESTION: yes with --yes; asks on a terminal; no otherwise
confirm() {
  [ "$ASSUME_YES" = 1 ] && return 0
  [ -t 0 ] || return 1
  local a; printf '    %s [y/N] ' "$1" >&2; read -r a || return 1
  case "$a" in [yY]*) return 0 ;; *) return 1 ;; esac
}
# optional_failed WHAT: a helper could not be set up
optional_failed() {
  if [ "$REQUIRE_ALL" = 1 ]; then die "$1 could not be set up, and --require-all was given." \
    "Fix the problem above, or run without --require-all to start NL2KIF without it."; fi
  warn "continuing without $1"
}
detail() { [ "$VERBOSITY" -ge 1 ] && printf '    %s\n' "$*" >&2; return 0; }   # verbosity 1+

SPIN_PID=""
# spin PID LABEL: a spinner with elapsed time while PID runs (on a terminal); returns PID's status
spin() {
  local pid="$1" label="$2" frames='|/-\' i=0 start=$SECONDS
  SPIN_PID="$pid"
  if [ -t 2 ]; then
    while kill -0 "$pid" 2>/dev/null; do
      printf '\r    [%s] %s (%d s)' "${frames:i++%4:1}" "$label" $((SECONDS - start)) >&2
      sleep 0.2
    done
    printf '\r%*s\r' $(( ${#label} + 20 )) '' >&2
  fi
  wait "$pid"; local rc=$?
  SPIN_PID=""
  return $rc
}
# run_logged LABEL LOGFILE CMD...: run CMD with its output appended to LOGFILE, showing a spinner;
# at verbosity 2+ the command and its output are shown as it runs instead
run_logged() {
  local label="$1" log="$2" start=$SECONDS rc; shift 2
  if [ "$VERBOSITY" -ge 2 ]; then
    info "running: $*"
    "$@" 2>&1 | tee -a "$log" | sed 's/^/        /' >&2
    rc=${PIPESTATUS[0]}
  else
    "$@" >> "$log" 2>&1 &
    spin $! "$label"; rc=$?
  fi
  detail "$label: $((SECONDS - start)) s (log: $log)"
  return $rc
}

tail_log() { [ -f "$1" ] && { info "last lines of $1:"; tail -n "${2:-8}" "$1" | sed 's/^/        /' >&2; }; }

OS="$(uname -s)"
pkg_hint() { # pkg_hint DEBIAN-PKG FEDORA-PKG BREW-PKG
  case "$OS" in
    Darwin) echo "brew install $3   (Homebrew: https://brew.sh)" ;;
    *) if have apt-get; then echo "sudo apt-get install -y $1"
       elif have dnf; then echo "sudo dnf install -y $2"
       elif have pacman; then echo "sudo pacman -S $1"
       else echo "install $1 with your system's package manager"; fi ;;
  esac
}

# ---------------------------------------------------------------- 1. tools

step "Checking tools"
for t in git curl; do
  have "$t" || die "'$t' is not installed; it is needed to fetch SUMO, Ollama models and sigma-rs." "$(pkg_hint "$t" "$t" "$t")"
done
ok "git and curl"

java_major() { "$1" -version 2>&1 | grep -v '^Picked up' | head -n1 | sed -E 's/^[a-z]+ "?([0-9]+).*/\1/'; }
if ! have javac || [ "$(java_major javac)" -lt 17 ] 2>/dev/null; then
  if have javac; then warn "javac $(java_major javac) is too old: NL2KIF needs JDK 17 or later"
  else warn "no Java compiler (javac) found: NL2KIF needs a JDK, 17 or later"; fi
  installed=0
  if [ "$OS" = Linux ] && have apt-get && confirm "Install OpenJDK 21 with 'sudo apt-get install openjdk-21-jdk-headless'?"; then
    sudo apt-get update -qq && sudo apt-get install -y openjdk-21-jdk-headless && installed=1
  elif [ "$OS" = Linux ] && have dnf && confirm "Install OpenJDK 21 with 'sudo dnf install java-21-openjdk-devel'?"; then
    sudo dnf install -y java-21-openjdk-devel && installed=1
  elif [ "$OS" = Darwin ] && have brew && confirm "Install OpenJDK 21 with 'brew install openjdk@21'?"; then
    brew install openjdk@21 && export PATH="$(brew --prefix openjdk@21)/bin:$PATH" && installed=1
  fi
  [ "$installed" = 1 ] && have javac && [ "$(java_major javac)" -ge 17 ] || die "A JDK 17 or later is required." \
    "$(pkg_hint openjdk-21-jdk-headless java-21-openjdk-devel openjdk@21)" \
    "or download one from https://adoptium.net, then make sure 'javac -version' works in this shell" \
    "if a JDK is installed but not found, put its bin directory on PATH (or set JAVA_HOME and add \$JAVA_HOME/bin to PATH)"
fi
have java || die "'javac' was found but 'java' was not." "Put the JDK's bin directory on PATH."
ok "Java $(java_major javac) ($(command -v javac))"
detail "$(javac -version 2>&1 | grep -v '^Picked up'); $(git --version); $(curl --version | head -n1 | cut -d' ' -f1-2)"
detail "NL2KIF in $HERE; state and logs in $NL2KIF_HOME"

# ---------------------------------------------------------------- 2. compile NL2KIF

step "Compiling NL2KIF"
[ -d "$HERE/src/englishtokif" ] || die "No NL2KIF sources at $HERE/src/englishtokif." \
  "Run start.sh from the unpacked nl2kif folder (it uses the folder it is in)."
STAMP="$BUILD/.compiled"
# the sources' checksum, not their times: unzip keeps the archive's (older) file times
SOURCES_SUM="$(cat "$HERE"/src/englishtokif/*.java | cksum | cut -d' ' -f1)"
need_compile=0
if [ "$REBUILD" = 1 ] || [ ! -f "$STAMP" ] || [ ! -f "$BUILD/englishtokif/Main.class" ]; then need_compile=1
elif [ "$(cat "$STAMP" 2>/dev/null)" != "$SOURCES_SUM" ]; then need_compile=1; fi
if [ "$need_compile" = 1 ]; then
  mkdir -p "$BUILD"
  : > "$LOG_DIR/compile.log"
  if run_logged "compiling NL2KIF" "$LOG_DIR/compile.log" javac -encoding UTF-8 -d "$BUILD" "$HERE"/src/englishtokif/*.java; then
    echo "$SOURCES_SUM" > "$STAMP"; ok "compiled into $BUILD"
  else
    tail_log "$LOG_DIR/compile.log" 15
    die "Compiling NL2KIF failed (full output in $LOG_DIR/compile.log)." \
      "Check that 'javac -version' says 17 or later: older compilers reject records and switch expressions." \
      "If you edited a source file, fix the error shown above."
  fi
else
  ok "up to date"
fi
run_nl2kif() {
  local v=(); [ "$VERBOSITY" -gt 0 ] && v=(--verbosity "$VERBOSITY")
  java $JAVA_OPTS -cp "$BUILD" englishtokif.Main "$@" ${v[@]+"${v[@]}"}
}

# ---------------------------------------------------------------- SUMO checkout (shared by steps 3 and 5)

SUMO_READY=0
ensure_sumo() {
  [ "$SUMO_READY" = 1 ] && return 0
  if [ -f "$SUMO_DIR/Merge.kif" ]; then SUMO_READY=1; return 0; fi
  if [ -e "$SUMO_DIR" ] && [ -n "$(ls -A "$SUMO_DIR" 2>/dev/null)" ]; then
    warn "$SUMO_DIR exists but has no Merge.kif, so it is not a SUMO checkout"
    hint "set SUMO_DIR to a SUMO checkout, or move $SUMO_DIR away so start.sh can clone SUMO there"
    return 1
  fi
  info "cloning SUMO from $SUMO_REPO into $SUMO_DIR (about 200 MB)..."
  mkdir -p "$(dirname "$SUMO_DIR")"
  : > "$LOG_DIR/sumo-clone.log"
  if run_logged "cloning SUMO" "$LOG_DIR/sumo-clone.log" git clone --depth 1 "$SUMO_REPO" "$SUMO_DIR"; then
    SUMO_READY=1; ok "SUMO cloned ($(git -C "$SUMO_DIR" rev-parse --short HEAD))"
  else
    tail_log "$LOG_DIR/sumo-clone.log"
    warn "could not clone SUMO"
    hint "check your internet connection and that $SUMO_REPO opens in a browser"
    hint "or clone it yourself and run: SUMO_DIR=/path/to/sumo ./start.sh"
    rm -rf "$SUMO_DIR"
    return 1
  fi
}

# ---------------------------------------------------------------- 3. grammar

# NL2KIF and sigma-rs always load the same .kif files: SUMO's top level, and with
# --development also SUMO's development/ folder (a grammar and a database of its own)
DEV_ARG=()
if [ "$DEVELOPMENT" = 1 ]; then
  GRAMMAR="$HERE/sumo-dev.grammar"
  [ -n "$SIGMA_DB_GIVEN" ] || SIGMA_DB="$NL2KIF_HOME/sigma/SUMO-dev.lmdb"
  DEV_ARG=(--development)
fi

step "Checking the SUMO grammar$([ "$DEVELOPMENT" = 1 ] && echo " (with SUMO's development/ files)")"
STALE=""
if [ "$REBUILD" = 0 ] && [ -s "$GRAMMAR" ]; then
  # rebuilt when SUMO's files changed (git pull), or --development was switched
  STALE="$(java $JAVA_OPTS -cp "$BUILD" englishtokif.Main kb-check "$GRAMMAR" ${DEV_ARG[@]+"${DEV_ARG[@]}"} 2>/dev/null | grep '^stale' || true)"
  [ -n "$STALE" ] && { info "the grammar is out of date:"; echo "$STALE" | head -n 5 | sed 's/^stale: /      /'; }
fi
if [ "$REBUILD" = 1 ] || [ ! -s "$GRAMMAR" ] || [ -n "$STALE" ]; then
  ensure_sumo || die "The grammar ($GRAMMAR) is missing and SUMO is not available to build it." \
    "Fix the SUMO problem above, or copy a sumo.grammar into $HERE."
  info "building $GRAMMAR from $SUMO_DIR (this takes a minute)..."
  : > "$LOG_DIR/grammar-build.log"
  if run_logged "building the grammar" "$LOG_DIR/grammar-build.log" \
        java $JAVA_OPTS -cp "$BUILD" englishtokif.Main build "$GRAMMAR.tmp" "$SUMO_DIR" "$HERE/data/extra-formats.kif" \
        "$HERE/data/extra-terms.kif" "$HERE/data/tense.kif" "$HERE/data/example.kif" ${DEV_ARG[@]+"${DEV_ARG[@]}"}; then
    mv "$GRAMMAR.tmp" "$GRAMMAR"; ok "grammar built ($(du -h "$GRAMMAR" | cut -f1))"
  else
    rm -f "$GRAMMAR.tmp"
    tail_log "$LOG_DIR/grammar-build.log" 12
    die "Building the grammar failed (full output in $LOG_DIR/grammar-build.log)." \
      "If it ran out of memory, give Java more: JAVA_OPTS=-Xmx4g ./start.sh" \
      "If a .kif file failed to parse, update SUMO: git -C $SUMO_DIR pull"
  fi
else
  ok "$(basename "$GRAMMAR") ($(du -h "$GRAMMAR" | cut -f1))"
fi

# ---------------------------------------------------------------- 4. Ollama

OLLAMA_PID=""
cleanup() {
  [ -n "$SPIN_PID" ] && kill "$SPIN_PID" 2>/dev/null
  if [ -n "$OLLAMA_PID" ] && [ "$KEEP_OLLAMA" = 0 ] && kill -0 "$OLLAMA_PID" 2>/dev/null; then
    info "stopping the Ollama server this script started (pid $OLLAMA_PID; --keep-ollama leaves it running)"
    kill "$OLLAMA_PID" 2>/dev/null
  fi
}
trap cleanup EXIT
trap 'exit 130' INT TERM

OLLAMA_HOSTPORT="${OLLAMA_URL#*://}"; OLLAMA_HOSTPORT="${OLLAMA_HOSTPORT%%/*}"
ollama_up() { curl -sf --max-time 3 --noproxy "${OLLAMA_HOSTPORT%%:*}" "$OLLAMA_URL/api/tags" >/dev/null 2>&1; }

# does the running server have the model? (its API, so the ollama program isn't needed)
ollama_api_has_model() {
  local name="$MODEL"; case "$name" in *:*) ;; *) name="$name:latest" ;; esac
  curl -sf --max-time 5 --noproxy "${OLLAMA_HOSTPORT%%:*}" "$OLLAMA_URL/api/tags" 2>/dev/null \
    | grep -q "\"name\"[[:space:]]*:[[:space:]]*\"$name\""
}

setup_ollama() {
  step "Starting Ollama (LLM sentence simplifier, model $MODEL)"
  # a server that is already running with the model is all that is needed
  if ollama_up && ollama_api_has_model; then
    ok "server already running at $OLLAMA_URL, with model $MODEL"
    return 0
  fi
  if ! have ollama; then
    warn "Ollama is not installed"
    local installed=0
    if [ "$OS" = Linux ] && confirm "Install Ollama with its official installer (curl -fsSL https://ollama.com/install.sh | sh; uses sudo)?"; then
      # in the foreground, with its output: the installer may ask for the sudo password
      (curl -fsSL https://ollama.com/install.sh | sh) 2>&1 | tee "$LOG_DIR/ollama-install.log" | sed 's/^/      /' >&2
      [ "${PIPESTATUS[0]}" = 0 ] && installed=1
      [ "$installed" = 1 ] || tail_log "$LOG_DIR/ollama-install.log"
    elif [ "$OS" = Darwin ] && have brew && confirm "Install Ollama with 'brew install ollama'?"; then
      brew install ollama && installed=1
    fi
    if [ "$installed" = 0 ] || ! have ollama; then
      case "$OS" in
        Darwin) hint "install it from https://ollama.com/download (or: brew install ollama), then rerun start.sh" ;;
        Linux)  hint "install it with: curl -fsSL https://ollama.com/install.sh | sh   (or rerun: ./start.sh --yes)" ;;
        *)      hint "install it from https://ollama.com/download, then rerun start.sh" ;;
      esac
      hint "or start without the simplifier: ./start.sh --no-llm"
      return 1
    fi
    ok "Ollama installed"
  fi
  if ollama_up; then
    ok "server already running at $OLLAMA_URL"
  else
    info "starting 'ollama serve' (log: $LOG_DIR/ollama.log)"
    OLLAMA_HOST="$OLLAMA_HOSTPORT" nohup ollama serve > "$LOG_DIR/ollama.log" 2>&1 &
    OLLAMA_PID=$!
    local i
    local frames='|/-\' t0=$SECONDS
    while [ $((SECONDS - t0)) -lt 30 ]; do
      ollama_up && break
      kill -0 "$OLLAMA_PID" 2>/dev/null || break
      [ -t 2 ] && printf '\r    [%s] waiting for the Ollama server (%d s)' "${frames:$(( (SECONDS - t0) % 4 )):1}" $((SECONDS - t0)) >&2
      sleep 1
    done
    [ -t 2 ] && printf '\r%*s\r' 50 '' >&2
    detail "Ollama answered after $((SECONDS - t0)) s"
    if ! ollama_up; then
      tail_log "$LOG_DIR/ollama.log"
      if grep -qi "address already in use" "$LOG_DIR/ollama.log" 2>/dev/null; then
        hint "another program holds the port of $OLLAMA_URL; stop it, or point OLLAMA_HOST at a running Ollama"
      else
        hint "try running 'ollama serve' in another terminal to see what goes wrong"
        [ "$OS" = Linux ] && hint "if Ollama was installed as a service: sudo systemctl start ollama; journalctl -u ollama"
      fi
      kill "$OLLAMA_PID" 2>/dev/null
      OLLAMA_PID=""
      return 1
    fi
    ok "server started at $OLLAMA_URL (pid $OLLAMA_PID)"
  fi
  # the model
  local name="$MODEL"; case "$name" in *:*) ;; *) name="$name:latest" ;; esac
  if OLLAMA_HOST="$OLLAMA_HOSTPORT" ollama list 2>/dev/null | awk 'NR>1{print $1}' | grep -qxF "$name"; then
    ok "model $MODEL is available"
  else
    info "downloading model $MODEL: several GB the first time (llama3.1:8b is about 4.9 GB)."
    info "Ctrl-C stops it; rerunning start.sh resumes where it left off. To skip the LLM: ./start.sh --no-llm"
    local rc
    if [ -t 2 ]; then
      # show Ollama's own progress bar, and keep a copy in the log
      OLLAMA_HOST="$OLLAMA_HOSTPORT" ollama pull "$MODEL" 2>&1 | tee "$LOG_DIR/ollama-pull.log" >&2
      rc=${PIPESTATUS[0]}
    else
      info "(progress: tail -f $LOG_DIR/ollama-pull.log)"
      OLLAMA_HOST="$OLLAMA_HOSTPORT" ollama pull "$MODEL" > "$LOG_DIR/ollama-pull.log" 2>&1
      rc=$?
    fi
    if [ "$rc" = 0 ]; then
      ok "model $MODEL pulled"
    else
      tail_log "$LOG_DIR/ollama-pull.log" 5
      if grep -qi "file does not exist\|not found\|manifest" "$LOG_DIR/ollama-pull.log" 2>/dev/null; then
        hint "'$MODEL' is not a model Ollama knows; see https://ollama.com/library and use --model NAME"
      elif grep -qi "no space" "$LOG_DIR/ollama-pull.log" 2>/dev/null; then
        hint "the disk is full (df -h shows free space); free some, or choose a smaller model, e.g. --model llama3.2:3b"
      else
        hint "check your internet connection; rerun start.sh to resume the download"
      fi
      return 1
    fi
  fi
  return 0
}

# ---------------------------------------------------------------- 4a. The Frontier model LLM

# setup_frontier: make sure the user has authorized Frontier model LLM (asking, at a terminal, the first
# time), then query its token budget: a notice at 50%, 75% and 90% used, with the reset time;
# at 95% (or with no authorization, key or answer) the local model is used instead
setup_frontier() {
  step "Checking the Frontier model LLM${FRONTIER_MODEL:+ ($FRONTIER_MODEL)}"
  local frontier=(java $JAVA_OPTS -cp "$BUILD" englishtokif.Frontier)
  if ! "${frontier[@]}" -s 2>/dev/null | grep -q "^Frontier model LLM is authorized"; then
    if "${frontier[@]}" -s 2>/dev/null | grep -q "^Frontier model LLM is not authorized"; then
      info "you said Frontier model LLM may not be used; the local model simplifies sentences"
      hint "to change that: java -cp $BUILD englishtokif.Frontier -a   (or ./start.sh --no-frontier to skip this step)"
      FRONTIER_STATE="off: not authorized"; return 1
    fi
    if [ -t 0 ]; then
      "${frontier[@]}" -a "$FRONTIER_MODEL" >&2 || true
    else
      info "Frontier model LLM has not been authorized, and there is no terminal to ask at; the local model is used"
      hint "run ./start.sh in a terminal once, or: java -cp $BUILD englishtokif.Frontier -a"
      FRONTIER_STATE="off: not authorized"; return 1
    fi
  fi
  local out rc line
  out="$("${frontier[@]}" -c "$FRONTIER_MODEL" 2>/dev/null)"; rc=$?
  while IFS= read -r line; do
    [ -z "$line" ] && continue
    case "$line" in notice:*) printf '    %snotice:%s %s\n' "$YELLOW" "$R" "${line#notice: }" >&2 ;; *) info "$line" ;; esac
  done <<< "$(printf '%s\n' "$out" | sed '$d')"
  case $rc in
    0) ok "sentences are simplified with the Frontier model LLM${FRONTIER_MODEL:+ $FRONTIER_MODEL}; the local model is the fallback"
       FRONTIER_STATE="on (Frontier model LLM${FRONTIER_MODEL:+ $FRONTIER_MODEL})"; return 0 ;;
    3) FRONTIER_STATE="off: 95% of Frontier model LLM's token budget is used"; return 1 ;;
    4) hint "to authorize Frontier model LLM or give a key: java -cp $BUILD englishtokif.Frontier -a"
       FRONTIER_STATE="off: not authorized, or no API key"; return 1 ;;
    6) hint "fix the account or key as said above; then ./start.sh uses Frontier model LLM again (nothing else to do)"
       FRONTIER_STATE="off: the account or API key cannot be used (see above)"; return 1 ;;
    *) hint "check the network and the key (java -cp $BUILD englishtokif.Frontier -p \"Hello\")"
       FRONTIER_STATE="off: the budget query failed"; return 1 ;;
  esac
}

if [ "$USE_FRONTIER" = 1 ]; then setup_frontier || USE_FRONTIER=0; fi
if [ "$USE_LLM" = 1 ]; then setup_ollama || { USE_LLM=0; optional_failed "the LLM simplifier"; }; fi
FRONTIER_ARGS=(--no-frontier)
[ "$USE_FRONTIER" = 1 ] && FRONTIER_ARGS=(--frontier-model "$FRONTIER_MODEL")

# ---------------------------------------------------------------- 5. sigma-rs

is_sigma() { "$1" --version 2>/dev/null | grep -q "build, commit"; }   # sigma-rs, not Eclipse SUMO's 'sumo'

find_sigma() {
  local c
  for c in "$SIGMA_BIN" "$(command -v sumo 2>/dev/null)" "${SIGMA_HOME:-$HOME/.sigmakee}/bin/sumo"; do
    [ -n "$c" ] && [ -x "$c" ] && is_sigma "$c" && { SIGMA_BIN="$c"; return 0; }
  done
  return 1
}

# sigma-rs 2.x reads $SIGMA_HOME/KBs/config.xml (SigmaKEE's configuration) on every
# command, even without -c, and stops if it is incomplete ("`sumokbname` (the default
# KB) is required"). nl2kif passes --db and -f and needs none of it, so sigma-rs runs
# with a home of its own. If this sigma-rs insists on a config.xml, a minimal one is written there.
sigma_config_broken() { grep -q "Error parsing config.xml\|invalid configuration" "$1" 2>/dev/null; }

sigma_private_home() {
  local user_cfg="${SIGMA_HOME:-$HOME/.sigmakee}/KBs/config.xml" probe="$LOG_DIR/sigma-config.log"
  mkdir -p "$NL2KIF_SIGMA_HOME/KBs"
  export SIGMA_HOME="$NL2KIF_SIGMA_HOME" NL2KIF_SIGMA_HOME
  "$SIGMA_BIN" --ugly --no-db validate "(instance Human Class)" > "$probe" 2>&1
  if sigma_config_broken "$probe" && [ ! -f "$NL2KIF_SIGMA_HOME/KBs/config.xml" ]; then
    info "sigma-rs wants a config.xml; writing a minimal one in $NL2KIF_SIGMA_HOME/KBs"
    cat > "$NL2KIF_SIGMA_HOME/KBs/config.xml" <<XML
<configuration>
  <preference name="sumokbname" value="SUMO" />
  <preference name="kbDir" value="$SUMO_DIR" />
  <preference name="editDir" value="$(dirname "$SIGMA_DB")" />
  <kb name="SUMO">
    <constituent filename="$SUMO_DIR/Merge.kif" />
    <constituent filename="$SUMO_DIR/Mid-level-ontology.kif" />
  </kb>
</configuration>
XML
    "$SIGMA_BIN" --ugly --no-db validate "(instance Human Class)" > "$probe" 2>&1
  fi
  if sigma_config_broken "$probe"; then
    tail_log "$probe" 5
    sigma_config_hints
    return 1
  fi
  [ -f "$user_cfg" ] && info "(sigma-rs runs with SIGMA_HOME=$NL2KIF_SIGMA_HOME, so your $user_cfg is left alone and not read)"
  return 0
}

sigma_config_hints() {
  hint "sigma-rs could not read the config.xml in $SIGMA_HOME/KBs; nl2kif itself does not need that file"
  hint "edit it to add <preference name=\"sumokbname\" value=\"SUMO\" /> inside <configuration>,"
  hint "  or delete it so it is rewritten, or point NL2KIF_SIGMA_HOME at an empty directory and rerun start.sh"
  hint "or update sigma-rs (~/.sigmakee/bin/sumo update), or run ./start.sh --no-sigma"
}

setup_sigma() {
  step "Setting up sigma-rs (SUO-KIF validation)"
  if [ -n "$SIGMA_BIN" ] && ! { [ -x "$SIGMA_BIN" ] && is_sigma "$SIGMA_BIN"; }; then
    warn "SIGMA_BIN=$SIGMA_BIN is not a sigma-rs 'sumo' binary"
    hint "point SIGMA_BIN at sigma-rs's sumo (normally ~/.sigmakee/bin/sumo), or unset it"
    return 1
  fi
  if ! find_sigma; then
    if have sumo && ! is_sigma "$(command -v sumo)"; then
      info "note: the 'sumo' on your PATH ($(command -v sumo)) is a different program (probably Eclipse SUMO), not sigma-rs"
    fi
    case "$OS" in Linux|Darwin) ;; *)
      hint "sigma-rs has no installer for $OS; get it from https://github.com/ontologyportal/sigma-rs/releases and set SIGMA_BIN"
      return 1 ;;
    esac
    info "installing sigma-rs into ~/.sigmakee with its official installer (log: $LOG_DIR/sigma-install.log)"
    info "(the installer also adds ~/.sigmakee/bin to PATH in your shell startup files)"
    : > "$LOG_DIR/sigma-install.log"
    if run_logged "installing sigma-rs" "$LOG_DIR/sigma-install.log" \
         bash -c 'curl -fsSL https://raw.githubusercontent.com/ontologyportal/sigma-rs/main/install.sh | bash' \
       && find_sigma; then
      ok "sigma-rs installed"
    else
      tail_log "$LOG_DIR/sigma-install.log"
      grep -qi "curl: (\|Could not reach\|Download failed" "$LOG_DIR/sigma-install.log" 2>/dev/null \
        && hint "the download failed: check your internet connection (and any proxy settings), then rerun start.sh"
      hint "see https://github.com/ontologyportal/sigma-rs#install, or build it: cargo build --release --bin sumo"
      hint "then set SIGMA_BIN=/path/to/sumo, or run ./start.sh --no-sigma"
      return 1
    fi
  fi
  ok "$("$SIGMA_BIN" --version 2>/dev/null | head -n1) ($SIGMA_BIN)"

  # sigma-rs's database gets exactly the grammar's SUMO files (nl2kif sync-sigma compares
  # the grammar's record with the database's stamp, and loads the files when they differ)
  ensure_sumo || return 1
  sigma_private_home || return 1
  mkdir -p "$(dirname "$SIGMA_DB")"
  : > "$LOG_DIR/sigma-load.log"
  info "checking that sigma-rs ($SIGMA_DB) has the grammar's .kif files (loading them takes a few minutes the first time; log: $LOG_DIR/sigma-load.log)..."
  if run_logged "loading SUMO into sigma-rs" "$LOG_DIR/sigma-load.log" \
       java $JAVA_OPTS -cp "$BUILD" englishtokif.Main sync-sigma "$GRAMMAR" --sigma "$SIGMA_BIN" --sigma-db "$SIGMA_DB"; then
    ok "$(grep -v '^Picked' "$LOG_DIR/sigma-load.log" | tail -n 1)"
  elif sigma_config_broken "$LOG_DIR/sigma-load.log"; then
    tail_log "$LOG_DIR/sigma-load.log" 5
    sigma_config_hints
    return 1
  else
    tail_log "$LOG_DIR/sigma-load.log" 10
    hint "a SUMO file may not parse with this sigma-rs version: update both (git -C $SUMO_DIR pull; ~/.sigmakee/bin/sumo update)"
    hint "sigma-rs must load the same files as the grammar, so it is not used with only some of them"
    hint "then rerun start.sh; or run ./start.sh --no-sigma"
    return 1
  fi
  # smoke test
  : > "$LOG_DIR/sigma-check.log"
  run_logged "testing sigma-rs validation" "$LOG_DIR/sigma-check.log" "$SIGMA_BIN" --ugly --db "$SIGMA_DB" validate "(instance Human Class)"
  if grep -q "Validated formula" "$LOG_DIR/sigma-check.log"; then
    ok "validation works"
  else
    warn "sigma-rs did not validate a test formula"
    hint "try it yourself: $SIGMA_BIN --db $SIGMA_DB validate \"(instance Human Class)\""
    return 1
  fi
  if [ "$CONSISTENCY" = 1 ]; then
    info "contradiction checks use sigma-rs's default prover; add '-- --prover vampire' (needs vampire on PATH) or '--prover eprover' to choose"
  fi
  return 0
}

if [ "$USE_SIGMA" = 1 ]; then setup_sigma || { USE_SIGMA=0; optional_failed "sigma-rs validation"; }; fi
[ "$CONSISTENCY" = 1 ] && [ "$USE_SIGMA" = 0 ] && warn "--check-consistency needs sigma-rs; it is off"

# ---------------------------------------------------------------- 6. start NL2KIF

if [ "$CHAT" = 1 ]; then
  [ "$USE_SIGMA" = 1 ] || die "Chat mode needs sigma-rs, which is not available (see above)." \
    "Fix the sigma-rs problem above, or set SIGMA_BIN to a working sigma-rs 'sumo' binary." \
    "Without sigma-rs, use the translator: ./start.sh --no-sigma"
  ARGS=(chat "$GRAMMAR" --sigma "$SIGMA_BIN" --sigma-db "$SIGMA_DB" --chat-dir "$NL2KIF_HOME/chat" "${FRONTIER_ARGS[@]}")
  [ "$USE_LLM" = 1 ] && ARGS+=(--llm "ollama:$MODEL" --llm-url "$OLLAMA_URL")
  [ ${#TRANSLATE_ARGS[@]} -gt 0 ] && ARGS+=("${TRANSLATE_ARGS[@]}")
  step "Ready: chat mode"
  info "statements: $NL2KIF_HOME/chat/chat.kif   proofs: $NL2KIF_HOME/chat/proofs/"
  if [ "$SETUP_ONLY" = 1 ]; then info "setup done; to chat, run:"; info "  java -cp $BUILD englishtokif.Main ${ARGS[*]}"; exit 0; fi
  cd "$HERE" || exit 1
  run_nl2kif "${ARGS[@]}"
  exit $?
fi

ARGS=(translate "$GRAMMAR" "${FRONTIER_ARGS[@]}")
[ "$USE_LLM" = 1 ] && ARGS+=(--llm "ollama:$MODEL" --llm-url "$OLLAMA_URL")
if [ "$USE_SIGMA" = 1 ]; then
  ARGS+=(--validate --sigma "$SIGMA_BIN" --sigma-db "$SIGMA_DB")
  [ "$CONSISTENCY" = 1 ] && ARGS+=(--check-consistency)
fi
ARGS+=(--log "$LOG_DIR/translation.log")
[ ${#TRANSLATE_ARGS[@]} -gt 0 ] && ARGS+=("${TRANSLATE_ARGS[@]}")

if [ -n "$SETTINGS_FILE" ]; then        # for scripts: what was set up, as shell variables
  {
    printf 'NL2KIF_GRAMMAR=%q\n' "$GRAMMAR"
    printf 'NL2KIF_BUILD=%q\n' "$BUILD"
    printf 'NL2KIF_USE_LLM=%q\n' "$USE_LLM"
    printf 'NL2KIF_LLM=%q\n' "ollama:$MODEL"
    printf 'NL2KIF_LLM_URL=%q\n' "$OLLAMA_URL"
    printf 'NL2KIF_USE_FRONTIER=%q\n' "$USE_FRONTIER"
    printf 'NL2KIF_FRONTIER_MODEL=%q\n' "$FRONTIER_MODEL"
    printf 'NL2KIF_FRONTIER_STATE=%q\n' "$FRONTIER_STATE"
    printf 'NL2KIF_USE_SIGMA=%q\n' "$USE_SIGMA"
    printf 'NL2KIF_SIGMA_BIN=%q\n' "${SIGMA_BIN:-}"
    printf 'NL2KIF_SIGMA_DB=%q\n' "$SIGMA_DB"
    printf 'NL2KIF_LOG_DIR=%q\n' "$LOG_DIR"
    printf 'NL2KIF_SIGMA_HOME=%q\n' "${NL2KIF_SIGMA_HOME:-}"
  } > "$SETTINGS_FILE"
fi

step "Ready"
info "frontier model:   $FRONTIER_STATE"
info "local LLM:        $([ "$USE_LLM" = 1 ] && echo "on ($MODEL)$([ "$USE_FRONTIER" = 1 ] && echo ", the fallback")" || echo off)"
info "sigma-rs checks:  $([ "$USE_SIGMA" = 1 ] && echo "validation$([ "$CONSISTENCY" = 1 ] && echo " + contradiction check")" || echo off)"
info "transcript:       ~/.nl2kif/transcript.txt   rejection log: $LOG_DIR/translation.log"
if [ "$SETUP_ONLY" = 1 ]; then
  info "setup done; to translate, run:"
  info "  java -cp $BUILD englishtokif.Main ${ARGS[*]}"
  exit 0
fi
[ -t 0 ] && info "type a sentence at the > prompt; Ctrl-D ends"
cd "$HERE" || exit 1
run_nl2kif "${ARGS[@]}"
