#!/usr/bin/env python3
"""Rewrites src/test/resources/keto/parity-allowlist.txt from KetoParityTest's dump of every difference.

Regen (one line, from radar-auth/):
  KETO_PARITY_REGEN=1 ../gradlew :radar-auth:test --tests '*KetoParityTest' --rerun && python3 src/test/tools/gen_parity_allowlist.py

Each difference gets a reason (see classify_*); a difference no rule explains stops the run: that is a
model bug to fix in the oracle or projector, never in this script. Per reason, a greedy cover of
exact cubes (a permission set x scope set x caller set x ... product) is written, so every line
explains only differences of its reason; KetoParityTest also fails a line that is stale or too wide.
"""
import collections, itertools, os, sys
import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
BUILD = os.environ.get("KETO_PARITY_OUT", os.path.join(HERE, "..", "..", "..", "build"))
OUT = os.path.join(HERE, "..", "resources", "keto", "parity-allowlist.txt")
AX = ["permission", "scope", "caller", "organization", "project", "subject", "source", "user"]

dims = {}
for l in open(os.path.join(BUILD, "keto-parity-dims.tsv")):
    f = l.rstrip("\n").split("\t")
    dims[f[0]] = f[1:]
shape = tuple(len(dims[a]) for a in AX)
idx = {a: {v: i for i, v in enumerate(dims[a])} for a in AX}
AD = np.zeros(shape, bool)  # token allows, Keto denies
DA = np.zeros(shape, bool)  # token denies, Keto allows
for l in open(os.path.join(BUILD, "keto-parity-unexpected.tsv")):
    d, p, s, c = l.rstrip("\n").split("\t")
    cl, o, pr, su, sr, u = c.split("/")
    t = (idx["permission"][p], idx["scope"][s], idx["caller"][cl], idx["organization"][o],
         idx["project"][pr], idx["subject"][su], idx["source"][sr], idx["user"][u])
    (AD if d == "allow>deny" else DA)[t] = True

# ---- the fixture's stored ancestry (KetoParityTest.World) and per-cell features ------------------
grid = {a: np.indices(shape)[i] for i, a in enumerate(AX)}
def val(a): return np.array(dims[a], dtype=object)[grid[a]]
perm, scope, caller, org, proj, subj, src, user = (val(a) for a in AX)
srcn = np.array([v.split(".")[0] for v in dims["source"]], dtype=object)[grid["source"]]
op = np.array([v.rsplit("_", 1)[-1] for v in dims["permission"]], dtype=object)[grid["permission"]]
ent = np.array([v.split("_")[0] for v in dims["permission"]], dtype=object)[grid["permission"]]
def is_(a, *vs): return np.isin(a, vs)
named = lambda a: a != "-"

proj_org = {"p1": "o1", "p2": "o1", "p3": "o2"}
active = {"s1": "p1", "s2": "p2"}
subj_projects = {"s1": {"p1"}, "s2": {"p1", "p2"}}  # active and former
src_subject = {"srcS1": "s1", "srcUn": None}
src_project = "p1"
orgs_of = lambda ps: {proj_org[p] for p in ps}

# R51: a named ancestor that is not the stored one (the oracle's ancestry checks)
bad = np.zeros(shape, bool)
for s_, p_, o_, r_ in itertools.product(dims["subject"], dims["project"], dims["organization"], dims["source"]):
    r = r_.split(".")[0]
    inc = False
    if r != "-" and s_ != "-" and src_subject[r] != s_: inc = True
    if s_ != "-" and p_ != "-" and p_ not in subj_projects[s_]: inc = True
    if p_ != "-" and o_ != "-" and proj_org[p_] != o_: inc = True
    if r != "-" and s_ == "-" and p_ != "-" and p_ != src_project: inc = True
    if r != "-" and s_ == "-" and p_ == "-" and o_ != "-" and proj_org[src_project] != o_: inc = True
    if r == "-" and s_ != "-" and p_ == "-" and o_ != "-" and o_ not in orgs_of(subj_projects[s_]): inc = True
    if inc:
        bad |= (subj == s_) & (proj == p_) & (org == o_) & (src == r_)

staff = is_(caller, "oa1", "adm1", "own1", "aff1", "ana1")
participant = is_(caller, "s1", "s2")
read = op == "READ"
# scope's field named by the entity (Keto checks the scope's object only if the entity names it)
scope_named = (
    ((scope == "ORGANIZATION") & (named(org) | named(proj)))
    | ((scope == "PROJECT") & named(proj))
    | ((scope == "SUBJECT") & named(subj))
    | (is_(scope, "SOURCE", "MEASUREMENT") & (named(src) | named(subj)))
    | ((scope == "USER") & named(user))
)
natural = (scope == ent) | ((ent == "MEASUREMENT") & (scope == "MEASUREMENT"))

def classify_allow_deny():
    r, left = {}, AD.copy()
    def take(name, mask):
        nonlocal left
        m = left & mask
        r[name] = m
        left = left & ~m
    take("R51: ancestry mismatch is a mismatched pair (§6.3): a named organization, project or subject is not the stored ancestor", bad)
    take("user management outside own org/project (§5.1): the user named is not one the caller manages", (is_(caller, "oa1") & is_(user, "sys")) | (is_(caller, "adm1", "own1", "aff1", "ana1") & is_(user, "sys", "oa1")))
    take("R7: personal access only via Subject#self: a participant gets nothing on a Project or Organization object", participant)
    take("R102: a named user does not hide the other named entities: the token oracle checks the user alone, Keto every named entity", staff & named(user) & (named(org) | named(proj) | named(subj) | named(src)))
    take("R30: project role naming only an organization: a project role does not reach an Organization object", is_(caller, "adm1", "own1", "aff1", "ana1") & ((scope == "ORGANIZATION") | (named(org) & ~named(proj) & ~named(subj) & ~named(src) & ~named(user))))
    take("R16: former project keeps reads only: a moved subject's former project does not write", ~read & (subj == "s2"))
    return r, left

def classify_deny_allow():
    r, left = {}, DA.copy()
    def take(name, mask):
        nonlocal left
        m = left & mask
        r[name] = m
        left = left & ~m
    take("R7: a participant reaches only Subject#self, whatever project is named", participant)
    take("R16: the former project's staff keep reads whatever project the caller names", read & (subj == "s2") & named(proj))
    take("R98: mismatched project/subject pair (§6.3): the caller names no project (or subject); Keto uses the stored one, which the caller may access", natural | scope_named)
    take("R28: a scope the entity does not name adds no check", ~scope_named)
    return r, left

# ---- greedy exact cube cover -------------------------------------------------------------------
def cover(mask, allowed):
    """Cubes (one index list per axis), each inside `allowed` and together covering `mask`."""
    todo, cubes = mask.copy(), []
    while todo.any():
        seed = tuple(np.argwhere(todo)[0])
        sets = [[i] for i in seed]
        for _ in range(2):  # two passes let later axes widen after earlier ones
            for a in range(len(AX)):
                for v in range(shape[a]):
                    if v in sets[a]: continue
                    trial = [s + [v] if i == a else s for i, s in enumerate(sets)]
                    if allowed[np.ix_(*trial)].all(): sets = trial
        cubes.append([sorted(s) for s in sets])
        todo[np.ix_(*sets)] = False
    return cubes

def fmt(a, vs):
    names = [dims[AX[a]][v] for v in vs]
    return names[0] if len(names) == 1 else "{" + ",".join(names) + "}"

def line(cube, direction, reason):
    p, s, c, o, pr, su, sr, u = (fmt(i, cube[i]) for i in range(8))
    return f"{p} {s} {c}/{o}/{pr}/{su}/{sr}/{u} # {direction} {reason}"

HEADER = """# GENERATED by src/test/tools/gen_parity_allowlist.py (regen command in its header): do not edit by hand.
# Keto vs token parity allowlist (spec 6.1, 6.3): every case where KetoAuthorizationOracle and
# MPAuthorizationOracle differ, with its reason. KetoParityTest fails on a difference no line
# explains, on a line that explains no difference (stale), and on a line that also matches a case
# where both oracles agree on the line's token side (too wide: a future Keto change could hide there).
#
# Format: <permission> <scope> <case-id> # <direction> <reason>
#   permission, scope: Permission and Permission.Entity names.
#   case-id: caller/organization/project/subject/source/user in KetoParityTest's fixture keys, - for none.
#     Callers: sys (SYS_ADMIN), oa1 (ORGANIZATION_ADMIN o1), adm1/own1/aff1/ana1 (PROJECT_* of p1),
#     s1 (PARTICIPANT p1), s2 (INACTIVE_PARTICIPANT p1, PARTICIPANT p2). Sources srcS1 (of s1) and
#     srcUn (unassigned, p1), each by MP source id (.id) or name (.name).
#   Globs: {a,b} is a choice; deny>allow lines may not use * (R103).
#   direction: allow>deny (token allows, Keto denies) or deny>allow (Keto allows what the token denies:
#     one ruling id per line); a line explains only its direction.
#   reason: starts with one of KetoParityTest.ALLOWED_REASONS / DENY_ALLOW_RULINGS."""


def main():
    out = [HEADER]
    for direction, classify, universe in (("allow>deny", classify_allow_deny, AD), ("deny>allow", classify_deny_allow, DA)):
        reasons, left = classify()
        if left.any():
            for t in np.argwhere(left)[:20]:
                print("UNEXPLAINED", direction, [dims[AX[i]][v] for i, v in enumerate(t)], file=sys.stderr)
            sys.exit(f"{int(left.sum())} {direction} differences no rule explains: a model bug, fix the oracle or projector")
        for reason, mask in reasons.items():
            if not mask.any(): continue
            cubes = cover(mask, mask)
            out.append(f"\n# {direction}, {reason.split(':')[0]}: {int(mask.sum())} cases, {len(cubes)} lines")
            out += [line(c, direction, reason) for c in cubes]
            print(direction, reason[:40], int(mask.sum()), len(cubes), file=sys.stderr)
    open(OUT, "w").write("\n".join(out) + "\n")

if __name__ == "__main__":
    main()
