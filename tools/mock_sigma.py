#!/usr/bin/env python3
"""A stand-in for the sigma-rs `sumo` CLI, for testing nl2kif's --validate,
--check-consistency and chat mode without sigma-rs and SUMO installed. It
imitates the output format of `sumo --version`, `sumo validate FORMULA`,
`sumo load`, `sumo ask CONJECTURE` and `sumo audit BUNDLE.kif.tq [--json]`
with toy rules. Its verdicts mean nothing about SUMO.

Toy rules:
  validate  error for an unbalanced formula, or for IntentionalPsychologicalProcess with Rock;
            warning for a few unknown symbols
  load      remembers the loaded files in DB/mock-facts.json (per file, replacing earlier contents)
  ask       a tiny prover: the conjecture's atoms must unify with atoms of the loaded statements
            (variables in the statements act as constants); "?X" conjecture variables are reported
            as bindings. A conjecture mentioning Juggling times out under --timeout 30 or less.
            -f files given to ask are read too, for that question only.
  audit     a contradiction when one constant is both a Man and a Woman, or a Primate is not a Mammal
Usage: java ... translate sumo.grammar --validate --sigma tools/mock_sigma.py"""
import json, os, re, sys, time

args = sys.argv[1:]
flags_with_value = {"--db", "--config", "--kb", "-f", "--file", "-d", "--dir", "--git", "--branch", "-k", "--keep", "--vampire",
                    "--timeout", "--backend", "-W", "--warning", "--session", "--proof", "--want-proof"}
pos, i, opts = [], 0, {}
while i < len(args):
    a = args[i]
    if a in flags_with_value:
        opts.setdefault(a, []).append(args[i + 1]); i += 2; continue
    if a.startswith("-") and not a.startswith("(") and a != "-":
        opts.setdefault(a, []).append(True); i += 1; continue
    pos.append(a); i += 1
if "--version" in opts:
    print("sumo 0.0.0-mock (mock build, commit 00000000, nl2kif tools/mock_sigma.py)"); sys.exit(0)
cmd, rest = pos[0], pos[1:]
if os.environ.get("MOCK_SIGMA_DELAY"): time.sleep(float(os.environ["MOCK_SIGMA_DELAY"]))   # to try spinners
db = (opts.get("--db") or [os.path.expanduser("~/.nl2kif/mock-sigma.lmdb")])[0]
store = os.path.join(db, "mock-facts.json")

def facts():
    try: return json.load(open(store))
    except Exception: return {}

def kif_lines(text):
    """The toy reads one formula per line: complete ones, not format/termFormat/documentation."""
    out = []
    for l in text.splitlines():
        l = l.strip()
        if not l.startswith("(") or l.startswith(("(format ", "(termFormat ", "(documentation ")): continue
        if l.replace('"(', '').replace(')"', '').count("(") != l.count(")"): continue
        if re.sub(r'"[^"]*"', '""', l).count("(") != re.sub(r'"[^"]*"', '""', l).count(")"): continue
        out.append(l)
    return out

def statements():
    out = []
    for text in facts().values():
        out += kif_lines(text)
    return out

def parse(s):
    toks = re.findall(r'"[^"]*"|\(|\)|[^\s()]+', s)
    def rd(i):
        if toks[i] == "(":
            l, i = [], i + 1
            while toks[i] != ")":
                x, i = rd(i); l.append(x)
            return l, i + 1
        return toks[i], i + 1
    return rd(0)[0]

def atoms(t, out):
    if isinstance(t, list) and t:
        h = t[0]
        if h in ("and", "or", "=>", "<=>", "not"):
            for x in t[1:]: atoms(x, out)
        elif h in ("exists", "forall"): atoms(t[2], out)
        elif h == "holdsDuring": atoms(t[2], out)
        else: out.append(t)
    return out

def show(t): return t if isinstance(t, str) else "(" + " ".join(show(x) for x in t) + ")"

if cmd == "validate":
    f = rest[0]
    errors, warnings = [], []
    if f.count("(") != f.count(")"):
        errors.append("error[parse]: unbalanced parentheses")
    if "IntentionalPsychologicalProcess" in f and "Rock" in f:
        errors.append("error[E005] domain-mismatch: argument 2 of patient: Rock is not an instance of the expected class (toy rule)")
    for sym in sorted(set(re.findall(r"\b(Now|[A-Z][a-z]+[A-Z]\w*|[A-Z]\w*)\b", f))):
        if sym == "Now" and "data/tense.kif" in opts.get("-f", []): continue
        if sym in ("Now", "NarendraModi", "ManQuickly") or sym in os.environ.get("MOCK_SIGMA_UNKNOWN", "").split(","):
            warnings.append(f"warning[E008] unknown-symbol: '{sym}' is not declared in the KB")
    for d in errors + warnings: sys.stderr.write(d + "\n   --> <formula>\n\n")
    print(f"Validated formula: {f}: {len(errors)} error{'s' if len(errors) != 1 else ''}, "
          f"{len(warnings)} warning{'s' if len(warnings) != 1 else ''}")
    sys.exit(1 if errors else 0)

if cmd == "load":
    os.makedirs(db, exist_ok=True)
    fs = facts()
    for f in opts.get("-f", []):
        text = open(f).read()
        if "--flush" not in opts and text.count("(") != text.count(")"):
            sys.stderr.write(f"error[parse] {f}: unbalanced parentheses; nothing committed\n"); sys.exit(1)
        # a knowledge-base load (--flush: SUMO itself) is recorded but not searched: the toy
        # prover reasons only over statements loaded without --flush (chat statements)
        fs[os.path.abspath(f)] = "" if "--flush" in opts else text
    json.dump(fs, open(store, "w"))
    print(f"Loaded {len(opts.get('-f', []))} file(s) into {db}")
    sys.exit(0)

def tptp(t):
    """A toy KIF -> TPTP (fof) rendering: s__ for symbols, V__ for variables, as SigmaKEE does."""
    if isinstance(t, str):
        if t.startswith("?"): return "V__" + t[1:]
        if t.startswith('"'): return t
        if re.match(r"^-?\d+(\.\d+)?$", t): return t
        return "s__" + t
    h = t[0]
    if h == "and": return "(" + " & ".join(tptp(x) for x in t[1:]) + ")"
    if h == "or": return "(" + " | ".join(tptp(x) for x in t[1:]) + ")"
    if h == "not": return "~(" + tptp(t[1]) + ")"
    if h == "=>": return "(" + tptp(t[1]) + " => " + tptp(t[2]) + ")"
    if h in ("exists", "forall"):
        return ("?" if h == "exists" else "!") + " [" + ",".join(tptp(v) for v in t[1]) + "] : (" + tptp(t[2]) + ")"
    return "s__" + h + "(" + ",".join(tptp(x) for x in t[1:]) + ")"

if cmd == "ask" and "-k" in opts or cmd == "ask" and "--keep" in opts:
    # write the problem instead of proving it; the KIF is kept in comments for tools/mock_vampire.py
    out = (opts.get("-k") or opts.get("--keep"))[0]
    extra = []
    for f in opts.get("-f", []):
        try: extra += kif_lines(open(f).read())
        except OSError: pass
    with open(out, "w") as w:
        w.write("% TPTP written by the sigma-rs stand-in (tools/mock_sigma.py)\n")
        for n, st in enumerate(statements() + extra, 1):
            w.write(f"% kif axiom: {st}\n")
            w.write(f"fof(kb_{n},axiom,{tptp(parse(st))}).\n")
        w.write(f"% kif conjecture: {rest[0]}\n")
        w.write(f"fof(query,conjecture,{tptp(parse(rest[0]))}).\n")
    print(f"TPTP written to {out}")
    sys.exit(0)

if cmd == "ask":
    conj = rest[0]
    timeout = int((opts.get("--timeout") or ["30"])[0])
    if "Juggling" in conj and timeout <= 30:
        time.sleep(1); print("Result: Timeout"); print("(no proof: the prover timed out before finding a refutation)"); sys.exit(1)
    t = parse(conj)
    negated = isinstance(t, list) and t[0] == "not"
    goal = atoms(t[1] if negated else t, [])
    kb = []
    def skolem(t): return ("sk" + t[1:]) if isinstance(t, str) and t.startswith("?") else ([skolem(x) for x in t] if isinstance(t, list) else t)
    extra = []
    for f in opts.get("-f", []):
        try: extra += kif_lines(open(f).read())
        except OSError: pass
    def positive(t, out):            # atoms not under a negation
        if isinstance(t, list) and t:
            h = t[0]
            if h == "not": return out
            if h in ("and", "or", "=>", "<=>"):
                for x in t[1:]: positive(x, out)
            elif h in ("exists", "forall"): positive(t[2], out)
            elif h == "holdsDuring": positive(t[2], out)
            else: out.append(t)
        return out
    def negations(t, out):           # the formulas a statement denies
        if isinstance(t, list) and t:
            if t[0] == "not": out.append(t[1]); return out
            if t[0] in ("and", "exists", "forall"):
                for x in t[1:]: negations(x, out)
        return out
    denied = []
    for s in statements() + extra:
        kb += [(skolem(a), s) for a in positive(parse(s), [])]
        denied += [(d, s) for d in negations(parse(s), [])]
    def unify(p, q, env):
        if isinstance(p, str) and p.startswith("?"):
            if p in env: return unify(env[p], q, env)
            e = dict(env); e[p] = q; return e
        if isinstance(p, list) and isinstance(q, list) and len(p) == len(q):
            for x, y in zip(p, q):
                env = unify(x, y, env)
                if env is None: return None
            return env
        return env if p == q else None
    def solve(goals, env, used):
        if not goals: return env, used
        for fact, src in kb:
            e = unify(goals[0], fact, env)
            if e is not None:
                r = solve(goals[1:], e, used + [src])
                if r: return r
        return None
    if negated:                      # (not B): proved when a statement denies something B entails (toy: same atoms)
        r = None
        for d, src in denied:
            datoms = atoms(d, [])
            saved, kb[:] = list(kb), [(a, src) for a in datoms]
            def gen(t): return ("?" + t[2:]) if isinstance(t, str) and t.startswith("sk") else ([gen(x) for x in t] if isinstance(t, list) else t)
            r = solve([skolem(a) for a in goal], {}, []) if datoms else None
            # the denied formula must be implied by the conjecture's body: its atoms, as goals, against the body
            if r is None:
                kb[:] = [(skolem(a), "the conjecture") for a in goal]
                r = solve([gen(skolem(a)) for a in datoms], {}, [])
                if r: r = ({}, [src])
            kb[:] = saved
            if r: break
    else:
        r = solve(goal, {}, [])
    if r:
        env, used = r
        print("Result: Proved")
        qv = re.findall(r"\(exists \(([^)]*)\)", conj)
        for v in (qv[0].split() if qv else []):
            if v in env and not (isinstance(env[v], str) and env[v].startswith("?")): print(f"  {v} = {show(env[v])}")
        print(f"\nConjecture: {conj}\n")
        for n, s in enumerate(dict.fromkeys(used), 1): print(f"  {n}. {s}   [axiom]")
        print(f"  {len(set(used)) + 1}. $false   [resolution]")
        sys.exit(0)
    print("Result: Disproved"); print("(no proof exists: the prover saturated without finding a refutation)"); sys.exit(1)

if cmd == "audit":
    bundle = rest[0]
    text = open(bundle).read()
    sys.stderr.write(f"Audit: {bundle} -- test bundle, 1 sentence(s)\n")
    allstm = statements() + [l for l in text.splitlines() if l.startswith("(") and not l.startswith("(note")]
    contradictions = []
    inst = {}
    for s in allstm:
        for a in atoms(parse(s), []):
            if a[0] == "instance" and isinstance(a[1], str) and not a[1].startswith("?"): inst.setdefault(a[1], set()).add(a[2])
    for c, classes in inst.items():
        if {"Man", "Woman"} <= classes:
            contradictions.append({"axioms": [
                {"file": "Merge.kif", "line": 15062, "kif": "(disjoint Man Woman)"},
                {"file": bundle, "line": 2, "kif": text.splitlines()[1]}], "steps": 4})
    if re.search(r"\(not \(instance \?\w+ Mammal\)\)", text):
        contradictions.append({"axioms": [
            {"file": "Merge.kif", "line": 14862, "kif": "(subclass Primate Mammal)"},
            {"file": bundle, "line": 2, "kif": text.splitlines()[1]}], "steps": 5})
    if "--json" in opts:
        print(json.dumps({"test_bundle": bundle, "sentences": 1, "inconsistent": bool(contradictions),
                          "contradictions": contradictions}, indent=2))
    else:
        print(f"Audit: {bundle} -- test bundle, 1 sentence(s)")
        for n, c in enumerate(contradictions, 1):
            print(f"Contradiction {n}:")
            for a in c["axioms"]: print(f"  {a['file']}:{a['line']}  {a['kif']}")
            print("  ... (toy derivation) ...\n  $false")
    sys.exit(1 if contradictions else 0)

sys.stderr.write(f"mock sumo: unsupported command {cmd}\n"); sys.exit(2)
