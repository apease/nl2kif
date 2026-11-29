#!/usr/bin/env bash
# run-tests.sh: compile NL2KIF and its unit tests, run every unit test, and report the results.
#
#   ./run-tests.sh                 run all the tests (one test class per class of src/englishtokif)
#   ./run-tests.sh Parser Main     run the tests of the named classes only
#   ./run-tests.sh -h              this help
#
# The tests use JUnit 4 (lib/junit-4.13.2.jar and lib/hamcrest-core-1.3.jar; if they are
# missing they are downloaded from Maven Central), the project's sumo.grammar, and the mock
# programs in tools/ (which need python3) in place of sigma-rs, Vampire and a language model.
# A line is printed for each test as it ends, then a table for each test class and the
# totals. The report is also written to build/test-report.txt. The exit status is 0 if every
# test passed, else 1.
set -u
cd "$(dirname "$0")"

if [ "${1:-}" = "-h" ] || [ "${1:-}" = "--help" ]; then
  sed -n '2,13p' "$0" | sed 's/^# \{0,1\}//'
  exit 0
fi

die() { echo "run-tests.sh: $*" >&2; exit 2; }

command -v javac >/dev/null 2>&1 || die "no Java compiler (javac) found: NL2KIF needs a JDK, 17 or later"
JV="$(javac -version 2>&1 | sed -n 's/^javac \([0-9]*\).*/\1/p' | head -n1)"
[ -n "$JV" ] && [ "$JV" -ge 17 ] 2>/dev/null || die "javac ${JV:-of unknown version} is too old: NL2KIF needs JDK 17 or later"
command -v python3 >/dev/null 2>&1 || echo "warning: python3 not found: the tests that use the mock sigma-rs and Vampire will fail" >&2
[ -f sumo.grammar ] || die "sumo.grammar not found: build it first (./build.sh)"

# JUnit 4 and Hamcrest
JUNIT=lib/junit-4.13.2.jar
HAMCREST=lib/hamcrest-core-1.3.jar
fetch() {   # fetch JAR URL
  [ -f "$1" ] && return 0
  mkdir -p lib
  echo "downloading $1 ..."
  if command -v curl >/dev/null 2>&1; then curl -fsSL -o "$1" "$2"
  elif command -v wget >/dev/null 2>&1; then wget -q -O "$1" "$2"
  else false; fi || { rm -f "$1"; die "could not download $2: put the jar in lib/ by hand"; }
}
fetch "$JUNIT" https://repo1.maven.org/maven2/junit/junit/4.13.2/junit-4.13.2.jar
fetch "$HAMCREST" https://repo1.maven.org/maven2/org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3.jar

# compile the program and the tests
mkdir -p build build/test-classes
echo "compiling src/englishtokif ..."
javac -encoding UTF-8 -Xlint:none -d build src/englishtokif/*.java 2> build/compile.log \
  || { cat build/compile.log; die "the program does not compile"; }
echo "compiling test/englishtokif ..."
rm -rf build/test-classes && mkdir -p build/test-classes
javac -encoding UTF-8 -Xlint:none -cp "build:$JUNIT" -d build/test-classes test/englishtokif/*.java 2> build/test-compile.log \
  || { cat build/test-compile.log; die "the tests do not compile"; }

# run them
CP="build:build/test-classes:$JUNIT:$HAMCREST"
if [ $# -gt 0 ]; then ARGS=(-c "$@"); else ARGS=(-a src/englishtokif test/englishtokif); fi
java -cp "$CP" englishtokif.TestReport "${ARGS[@]}" 2>build/test-stderr.log | tee build/test-report.txt
STATUS=${PIPESTATUS[0]}
echo "report written to build/test-report.txt (the tests' standard error: build/test-stderr.log)"
exit "$STATUS"
