#!/usr/bin/env bash
# wiki2kif.sh: translate a Simple English Wikipedia page into SUO-KIF with nl2kif.
#
# Usage: ./wiki2kif.sh [-o FILE.kif] [--json SAVED.json] [URL] [-- TRANSLATE-OPTIONS...]
#   URL         a page such as https://simple.wikipedia.org/wiki/Mars (asked for if not given)
#   -o FILE     where to write the SUO-KIF (default: the page's title, e.g. Mars.kif)
#   --json FILE read a saved MediaWiki API answer instead of fetching the page (offline use)
#   --keep-going  don't stop at the reference sections (References, Other websites, ...)
#   --development use SUMO's development/ .kif files too (sumo-dev.grammar, and sigma-rs's
#                 SUMO-dev.lmdb when sigma-rs is used), as start.sh --development does
#   -h, --help  this help
# Everything after "--" goes to "nl2kif translate", for example
#   ./wiki2kif.sh https://simple.wikipedia.org/wiki/Mars -- --llm ollama:llama3.1:8b
#   ./wiki2kif.sh https://simple.wikipedia.org/wiki/Mars -- --validate --sigma ~/.sigmakee/bin/sumo
#
# The page's plain text comes from the MediaWiki API (action=query&prop=extracts&explaintext).
# It is split into sentences; headings and the reference sections are skipped. Each sentence
# is cleaned for the translator (footnote marks and parenthetical asides removed) and
# translated. The .kif file gives every original sentence as a comment, then its
# translation, or comments saying why there is none (words not in the lexicon, no
# construction that covers it, ProcessTypes rejections, sigma-rs errors).
#
# Needs: curl, python3, and NL2KIF built (./start.sh --setup-only does it).
# Environment: NL2KIF_HOME (default ~/.nl2kif) for logs; GRAMMAR (default ./sumo.grammar).

set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
GRAMMAR_GIVEN="${GRAMMAR:-}"
GRAMMAR="${GRAMMAR:-$HERE/sumo.grammar}"
NL2KIF_HOME="${NL2KIF_HOME:-$HOME/.nl2kif}"
LOG_DIR="$NL2KIF_HOME/logs"
UA="nl2kif-wiki2kif/1.0 (https://github.com/apease/nl2kif)"

die() { echo "error: $1" >&2; shift; for h in "$@"; do echo "  -> $h" >&2; done; exit 1; }
usage() { sed -n '2,24p' "$0" | sed 's/^# \{0,1\}//'; }

OUT="" JSON="" URL="" KEEP_GOING=0 DEVELOPMENT=0
EXTRA=()
while [ $# -gt 0 ]; do
  case "$1" in
    -o) [ $# -ge 2 ] || die "-o needs a file name"; OUT="$2"; shift 2 ;;
    --json) [ $# -ge 2 ] || die "--json needs a file"; JSON="$2"; shift 2 ;;
    --keep-going) KEEP_GOING=1; shift ;;
    --development) DEVELOPMENT=1; shift ;;
    -h|--help) usage; exit 0 ;;
    --) shift; EXTRA=("$@"); break ;;
    -*) die "unknown option $1" "see ./wiki2kif.sh --help" ;;
    *) URL="$1"; shift ;;
  esac
done

command -v python3 >/dev/null 2>&1 || die "python3 is needed to read the page" "install Python 3"
if [ "$DEVELOPMENT" = 1 ]; then GRAMMAR="${GRAMMAR_GIVEN:-$HERE/sumo-dev.grammar}"; fi
# sigma-rs, if used, must have the grammar's files: its database for this set of files
if printf '%s\n' ${EXTRA[@]+"${EXTRA[@]}"} | grep -qx -- '--sigma\|--validate' && ! printf '%s\n' ${EXTRA[@]+"${EXTRA[@]}"} | grep -qx -- '--sigma-db'; then
  EXTRA+=(--sigma-db "$NL2KIF_HOME/sigma/SUMO$([ "$DEVELOPMENT" = 1 ] && echo -dev).lmdb")
fi
command -v java >/dev/null 2>&1 || die "java is needed to run nl2kif" "run ./start.sh --setup-only, which installs or explains what is missing"
[ -f "$GRAMMAR" ] || die "the grammar $GRAMMAR has not been built" \
  "run ./build.sh$([ "$DEVELOPMENT" = 1 ] && echo " --development") (or set GRAMMAR=/path/to/sumo.grammar)"
# compile when the sources changed since the last build (by checksum: unzip keeps old file times),
# with the same stamp as start.sh
SOURCES_SUM="$(cat "$HERE"/src/englishtokif/*.java | cksum | cut -d' ' -f1)"
if [ ! -f "$HERE/build/englishtokif/Main.class" ] || [ "$(cat "$HERE/build/.compiled" 2>/dev/null)" != "$SOURCES_SUM" ]; then
  echo "compiling NL2KIF..." >&2
  mkdir -p "$HERE/build"
  javac -encoding UTF-8 -d "$HERE/build" "$HERE"/src/englishtokif/*.java || die "compiling NL2KIF failed" "run ./start.sh --rebuild for details"
  echo "$SOURCES_SUM" > "$HERE/build/.compiled"
fi

if [ -z "$URL" ] && [ -z "$JSON" ]; then
  [ -t 0 ] || die "no URL given" "./wiki2kif.sh https://simple.wikipedia.org/wiki/PAGE"
  read -r -p "URL of a Simple English Wikipedia page: " URL
fi

# the wiki's address and the page title, from the URL
WORK="$(mktemp -d "${TMPDIR:-/tmp}/wiki2kif.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT
if [ -n "$URL" ]; then
  python3 - "$URL" > "$WORK/page" <<'PY' || die "that does not look like a Wikipedia page URL: $URL" "give one such as https://simple.wikipedia.org/wiki/Mars"
import sys, urllib.parse as u
url = sys.argv[1].strip()
if "://" not in url: url = "https://" + url
p = u.urlparse(url)
host = p.netloc.lower()
if not host.endswith("wikipedia.org"): sys.exit(1)
title = None
if p.path.startswith("/wiki/"): title = p.path[len("/wiki/"):]
else: title = (u.parse_qs(p.query).get("title") or [None])[0]
if not title: sys.exit(1)
title = u.unquote(title).replace("_", " ").split("#")[0].strip()
if not title: sys.exit(1)
print(host); print(title)
PY
  HOST="$(sed -n 1p "$WORK/page")"; TITLE="$(sed -n 2p "$WORK/page")"
  case "$HOST" in
    simple.wikipedia.org|simple.m.wikipedia.org) HOST=simple.wikipedia.org ;;
    *) echo "note: $HOST is not Simple English Wikipedia; its longer sentences translate less often" >&2
       HOST="${HOST/.m.wikipedia.org/.wikipedia.org}" ;;
  esac
fi

# the page's plain text
if [ -n "$JSON" ]; then
  [ -f "$JSON" ] || die "no such file: $JSON"
  cp "$JSON" "$WORK/page.json"
else
  command -v curl >/dev/null 2>&1 || die "curl is needed to fetch the page" "install curl, or save the page and use --json FILE"
  API="https://$HOST/w/api.php"
  echo "fetching \"$TITLE\" from $HOST..." >&2
  if ! curl -fsSL --retry 2 -A "$UA" -G "$API" \
        --data-urlencode "action=query" --data-urlencode "prop=extracts" --data-urlencode "explaintext=1" \
        --data-urlencode "exsectionformat=wiki" --data-urlencode "redirects=1" --data-urlencode "format=json" \
        --data-urlencode "formatversion=2" --data-urlencode "titles=$TITLE" -o "$WORK/page.json"; then
    ENC="$(python3 -c 'import sys,urllib.parse as u; print(u.quote(sys.argv[1]))' "$TITLE")"
    die "could not fetch the page from $API" "check your internet connection and the URL" \
        "or open $API?action=query&prop=extracts&explaintext=1&exsectionformat=wiki&redirects=1&format=json&formatversion=2&titles=$ENC" \
        "in a browser, save it as page.json, and run ./wiki2kif.sh --json page.json"
  fi
fi

# sentences: ORIGINAL<TAB>CLEANED, one per line; the first line is the page's title
python3 - "$WORK/page.json" "$KEEP_GOING" > "$WORK/sentences.tsv" <<'PY' || exit 1
import json, re, sys
try:
    data = json.load(open(sys.argv[1], encoding="utf-8"))
except Exception as e:
    sys.stderr.write(f"error: the page's text is not readable JSON: {e}\n"); sys.exit(1)
pages = (data.get("query") or {}).get("pages") or []
if isinstance(pages, dict): pages = list(pages.values())
if not pages or pages[0].get("missing") or pages[0].get("invalid"):
    t = pages[0].get("title", "?") if pages else "?"
    sys.stderr.write(f"error: there is no Wikipedia page called \"{t}\"\n  -> check the URL's spelling\n"); sys.exit(1)
page = pages[0]
title, text = page.get("title", ""), page.get("extract") or ""
if not text.strip():
    sys.stderr.write(f"error: the page \"{title}\" has no text\n"); sys.exit(1)
keep_going = sys.argv[2] == "1"
STOP = {"references", "other websites", "related pages", "sources", "notes", "further reading",
        "external links", "see also", "gallery", "bibliography", "footnotes", "citations"}
ABBREV = r"(?:Mr|Mrs|Ms|Dr|Prof|St|Mt|Jr|Sr|Inc|Ltd|Co|Corp|vs|etc|e\.g|i\.e|No|Jan|Feb|Mar|Apr|Jun|Jul|Aug|Sep|Sept|Oct|Nov|Dec|U\.S|U\.K|approx|ca|c)"
paragraphs = []
for line in text.splitlines():
    l = line.strip()
    if not l: continue
    h = re.fullmatch(r"=+\s*(.*?)\s*=+", l)
    if h:                                         # a section heading
        if h.group(1).lower() in STOP and not keep_going: break
        continue
    if not re.search(r"[.!?]\"?$", l) and len(l.split()) < 8: continue      # a caption or list label
    paragraphs.append(l)
def split(par):
    # protect abbreviations and initials ("J. R. R. Tolkien") from the sentence split
    p = re.sub(r"\b(" + ABBREV + r")\.", lambda m: m.group(1) + "\u0001", par)
    p = re.sub(r"\b([A-Z])\.(?=\s+[A-Z])", "\\1\u0001", p)
    p = re.sub(r"(\d)\.(\d)", "\\1\u0002\\2", p)
    parts = re.split(r"(?<=[.!?])[\"”’]?\s+(?=[A-Z0-9\"“‘(])", p)
    return [x.replace("\u0001", ".").replace("\u0002", ".").strip() for x in parts if x.strip()]
def clean(s):
    c = re.sub(r"\[\d+\]|\[citation needed\]", "", s)           # footnote marks
    for _ in range(3): c = re.sub(r"\s*\([^()]*\)", "", c)       # parenthetical asides: "(born 1950)", pronunciations
    c = c.replace("“", '"').replace("”", '"').replace("’", "'").replace("‘", "'").replace("–", "-").replace("—", " - ")
    c = re.sub(r"\s+([,.;:!?])", r"\1", c)
    return re.sub(r"\s+", " ", c).strip()
print(title)
n = 0
for par in paragraphs:
    for s in split(par):
        orig = re.sub(r"\s+", " ", s).replace("\t", " ")
        print(orig + "\t" + clean(orig)); n += 1
sys.stderr.write(f"{n} sentences in \"{title}\"\n")
if n == 0: sys.exit(1)
PY

PAGE_TITLE="$(head -n 1 "$WORK/sentences.tsv")"
tail -n +2 "$WORK/sentences.tsv" > "$WORK/input.tsv"
if [ -z "$OUT" ]; then
  base="$(printf '%s' "$PAGE_TITLE" | sed 's/[[:space:]]\{1,\}/_/g; s/[^A-Za-z0-9_.-]//g')"
  [ -n "$base" ] || base="page"
  OUT="$base.kif"
fi
mkdir -p "$(dirname "$OUT")" "$LOG_DIR"
OUT="$(cd "$(dirname "$OUT")" && pwd)/$(basename "$OUT")"        # nl2kif runs in its own directory
LOG="$LOG_DIR/wiki2kif-$(printf '%s' "${OUT##*/}" | sed 's/\.kif$//').log"
SOURCE="${URL:-$JSON} (\"$PAGE_TITLE\")"

echo "$(java -cp "$HERE/build" englishtokif.Main --version 2>/dev/null | grep '^nl2kif' || echo 'nl2kif (version unknown: an old build?)')" >&2
echo "translating $(wc -l < "$WORK/input.tsv" | tr -d ' ') sentences of \"$PAGE_TITLE\" into $OUT ..." >&2
cd "$HERE"
java -cp "$HERE/build" englishtokif.Main translate "$GRAMMAR" --no-transcript --kif-out "$OUT" \
     --source "$SOURCE" --log "$LOG" ${EXTRA[@]+"${EXTRA[@]}"} < "$WORK/input.tsv" > "$WORK/translate.out" \
  || { tail -n 20 "$WORK/translate.out" >&2; die "nl2kif failed; its messages are above, and the log is $LOG"; }
if [ ! -s "$OUT" ] || ! grep -q '^; sentence 1: ' "$OUT"; then
  echo "--- nl2kif's output:" >&2; tail -n 20 "$WORK/translate.out" >&2
  die "nl2kif did not write $OUT" "rebuild it (./start.sh --rebuild) and try again; the log is $LOG"
fi
echo "wrote $OUT ($(tail -n 1 "$OUT" | sed 's/^; //')); details of each translation: $LOG" >&2
