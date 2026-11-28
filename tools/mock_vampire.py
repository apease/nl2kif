#!/usr/bin/env python3
"""A stand-in for the Vampire prover, for testing nl2kif's question answering
(--question_answering answer_literal) without Vampire and SUMO installed.

It reads a TPTP problem written by tools/mock_sigma.py (`ask ... -k FILE`),
which keeps each formula's KIF in a comment, proves the conjecture with the
toy prover in tools/mock_sigma.py, and prints what Vampire prints:
  % SZS status Theorem for PROBLEM
  % SZS answers Tuple [[s__Scotland]|_] for PROBLEM      (with --question_answering answer_literal)
  % SZS output start Proof for PROBLEM
  fof(f1,axiom,...,file('PROBLEM',kb_1)).
  fof(f2,plain,...,inference(skolemisation,[status(esa),new_symbols(skolem,[sK0,sK1])],[f1])).
  ...
  % SZS output end Proof for PROBLEM
An answer that is an existentially quantified variable of a statement comes
out as a Skolem constant (sK0), introduced by a skolemisation step whose
premise is that statement. MOCK_VAMPIRE_FORMAT=new prints answers as
[[X->s__Scotland]|_], as newer Vampires do. Its verdicts mean nothing about SUMO.
Usage: vampire [--question_answering answer_literal] [-t SECS] [--proof tptp] FILE"""
import os, re, subprocess, sys, tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
args = sys.argv[1:]
if "--version" in args:
    print("Vampire 0.0.0-mock (tools/mock_vampire.py)"); sys.exit(0)
qa = False
timeout = 60
i, files = 0, []
while i < len(args):
    a = args[i]
    if a in ("--question_answering", "-qa"): qa = args[i + 1] in ("answer_literal", "plain"); i += 2; continue
    if a in ("-t", "--time_limit"): timeout = int(re.sub(r"\D", "", args[i + 1]) or 60); i += 2; continue
    if a.startswith("-"): i += 2 if i + 1 < len(args) and not args[i + 1].startswith("-") and not os.path.exists(args[i + 1]) else 1; continue
    files.append(a); i += 1
if not files:
    print("% User error: no input file"); sys.exit(1)
problem = files[-1]
name = os.path.splitext(os.path.basename(problem))[0]
axioms, conj = [], None
for line in open(problem):
    if line.startswith("% kif axiom: "): axioms.append(line[len("% kif axiom: "):].strip())
    elif line.startswith("% kif conjecture: "): conj = line[len("% kif conjecture: "):].strip()
if conj is None:
    print("% SZS status InputError for " + name); sys.exit(1)

sys.path.insert(0, HERE)
# the toy prover's KIF reader and TPTP rendering, without running it as a script
src = open(os.path.join(HERE, "mock_sigma.py")).read()
ns = {"re": re}
exec(src[src.index("def parse(s):"):src.index("if cmd == \"validate\":")], ns)        # parse, atoms, show
exec(src[src.index("def tptp(t):"):src.index("if cmd == \"ask\" and")], ns)
parse, show, tptp = ns["parse"], ns["show"], ns["tptp"]

with tempfile.NamedTemporaryFile("w", suffix=".kif", delete=False) as f:
    f.write("\n".join(axioms) + "\n")
    facts = f.name
r = subprocess.run([sys.executable, os.path.join(HERE, "mock_sigma.py"), "--db", facts + ".nodb", "-f", facts,
                    "ask", conj, "--timeout", str(max(timeout, 31))], capture_output=True, text=True)
os.unlink(facts)
out = r.stdout
m = re.search(r"^Result:\s*(\S+)", out, re.M)
verdict = m.group(1).lower() if m else "error"
if verdict.startswith("timeout"):
    print("% Time limit reached!"); print("% SZS status Timeout for " + name); sys.exit(1)
if not verdict.startswith("proved"):
    print("% Refutation not found, non-redundant clauses discarded")
    print("% SZS status CounterSatisfiable for " + name); sys.exit(1)

bindings = {}
for b in re.finditer(r"^\s+(\?\w+)\s*=\s*(.+?)\s*$", out[m.end():], re.M):
    bindings[b.group(1)] = b.group(2)
used = [u for u in re.findall(r"^\s+\d+\.\s+(\(.*\))\s+\[axiom\]\s*$", out, re.M)]

# Skolem constants: the toy prover names a statement's ?T "skT"; Vampire numbers them sK0, sK1, ...
skolems = {}
def sk(v):
    if v not in skolems: skolems[v] = "sK" + str(len(skolems))
    return skolems[v]

def outer_vars(t):
    vs = []
    while isinstance(t, list) and t and t[0] == "exists":
        vs += t[1]; t = t[2]
    return vs, t

def subst(t, m):
    if isinstance(t, str): return m.get(t, t)
    return [subst(x, m) for x in t]

def tptp_sk(t):
    s = tptp(t)
    for v, k in skolems.items(): s = s.replace("s__" + k, k)        # Skolem constants are not SUMO symbols
    return s

proof, n = [], 0
def step(fof): proof.append(fof)
used_axioms = [a for a in axioms if a in used] or axioms
for ax in used_axioms:
    n += 1
    ax_id = "f" + str(n)
    step(f"fof({ax_id},axiom,{tptp(parse(ax))},file('{problem}',kb_{axioms.index(ax) + 1})).")
    vs, body = outer_vars(parse(ax))
    if vs:
        m2 = {v: sk(v) for v in vs}
        new = [m2[v] for v in vs]
        n += 1
        step(f"fof(f{n},plain,{tptp_sk(subst(body, m2))},inference(skolemisation,[status(esa),new_symbols(skolem,[{','.join(new)}])],[{ax_id}])).")
n += 1; cid = n
step(f"fof(f{cid},conjecture,{tptp(parse(conj))},file('{problem}',query)).")
n += 1
step(f"fof(f{n},negated_conjecture,~({tptp(parse(conj))}),inference(negated_conjecture,[status(cth)],[f{cid}])).")
n += 1
step(f"fof(f{n},plain,$false,inference(resolution,[],[f{n - 1}])).")

def value(v):
    v = v.strip()
    tm = re.fullmatch(r"sk(\w+)", v)
    if tm: return sk("?" + tm.group(1))
    return tptp_sk(parse(v)) if v.startswith("(") else ("s__" + v if not v.startswith('"') else v)

print("% Refutation found. Thanks to Tanya!")
print("% SZS status Theorem for " + name)
if qa and bindings:
    qvars = outer_vars(parse(conj))[0]
    vals = [value(bindings[q]) if q in bindings else "_" for q in qvars]
    if os.environ.get("MOCK_VAMPIRE_FORMAT") == "new":
        tup = ",".join("V__" + q[1:] + "->" + v for q, v in zip(qvars, vals))
    else:
        tup = ",".join(vals)
    print(f"% SZS answers Tuple [[{tup}]|_] for {name}")
print("% SZS output start Proof for " + name)
for s in proof: print(s)
print("% SZS output end Proof for " + name)
sys.exit(0)
