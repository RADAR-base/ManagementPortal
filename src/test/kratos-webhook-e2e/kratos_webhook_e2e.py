"""Run with run.sh. Task 6 real-service test: real Kratos v1.3.0 (committed ory_stack.yml hooks, via a fault-injecting proxy),
real MP war built from the branch HEAD, Postgres. Compose project kauth-t6-test, ports 47250-47259.
usage: t6_test.py <keyfile> <mp.log> [section ...]   sections: 1 2 3 4 5   (6 is run by startup.sh)"""
import base64, json, re, subprocess, sys, threading, time, urllib.error, urllib.parse, urllib.request
import hashlib, os
import http.client as hclient, http.cookiejar as cookiejar

MPH, MPP = "127.0.0.1", 47251
MP = f"http://{MPH}:{MPP}/managementportal"
PX = "http://127.0.0.1:47254"
KP = "http://localhost:47252"
KA = "http://127.0.0.1:47253"
KEY = open(sys.argv[1]).read().strip()
MPLOG = sys.argv[2]
SECTIONS = sys.argv[3:] or ["1", "2", "3", "4", "5"]
results = []
KEYH = "Authorization"
PW = "Kauth-t6-pw-9f3!xQ"


def check(name, got, expect, finding=None):
    ok = got == expect
    results.append((name, ok, finding))
    print(f"[{'PASS' if ok else 'FAIL'}] {name}: got {got!r}, expect {expect!r}" + (f"  <== {finding}" if not ok and finding else ""), flush=True)
    return ok


def info(msg):
    print(f"[INFO] {msg}", flush=True)


def sql(q, db="managementportal"):
    return subprocess.run(["docker", "exec", "-i", "kauth-t6-test-pg-1", "psql", "-U", "radarbase", "-d", db, "-At", "-c", q],
                          capture_output=True, text=True).stdout.strip()


def http(method, url, body=None, headers=None, opener=None, timeout=200):
    data = json.dumps(body).encode() if body is not None else None
    h = {"Content-Type": "application/json", "Accept": "application/json", **(headers or {})}
    r = urllib.request.Request(url, data=data, method=method, headers=h)
    try:
        resp = (opener or urllib.request.build_opener()).open(r, timeout=timeout)
        return resp.status, resp.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()


def raw(method, path, headers, body=b""):
    """Raw HTTP to MP so header-name case and odd values are sent exactly as given."""
    c = hclient.HTTPConnection(MPH, MPP, timeout=60)
    try:
        c.putrequest(method, path, skip_accept_encoding=True)
        for k, v in headers:
            c.putheader(k, v)
        c.putheader("Content-Length", str(len(body)))
        c.endheaders(body)
        r = c.getresponse()
        return r.status, r.read().decode(errors="replace")
    except Exception as e:
        return "ERR", type(e).__name__
    finally:
        c.close()


def admin_token():
    data = urllib.parse.urlencode({"grant_type": "password", "username": "admin", "password": "admin"}).encode()
    r = urllib.request.Request(MP + "/oauth/token", data=data, headers={
        "Authorization": "Basic " + base64.b64encode(b"ManagementPortalapp:secret").decode()})
    return json.load(urllib.request.urlopen(r))["access_token"]


def identities(email):
    s, b = http("GET", f"{KA}/admin/identities?credentials_identifier={urllib.parse.quote(email)}")
    return json.loads(b)


def csrf(flow):
    return next(n["attributes"]["value"] for n in flow["ui"]["nodes"] if n["attributes"].get("name") == "csrf_token")


def register(email, project, user_id, extra_traits=None):
    op = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cookiejar.CookieJar()))
    s, b = http("GET", f"{KP}/self-service/registration/browser", opener=op)
    flow = json.loads(b)
    t0 = time.time()
    try:
        s, b = http("POST", f"{KP}/self-service/registration?flow={flow['id']}", {
            "method": "password", "csrf_token": csrf(flow), "password": PW,
            "traits": {"email": email, "projects": [{"id": project, "userId": user_id}], **(extra_traits or {})}}, opener=op)
    except Exception as e:  # Kratos dropped the connection
        s, b = "DISCONNECT", type(e).__name__
    return s, b, op, round(time.time() - t0, 1)


def session_cookie(op):
    for c in [h for h in op.handlers if isinstance(h, urllib.request.HTTPCookieProcessor)][0].cookiejar:
        if c.name == "ory_kratos_session":
            return c.value
    return None


def login_row(login):
    return sql(f"select u.login||':'||u.activated||':'||coalesce(u.identity,'') from radar_user u where u.login='{login}'")


def nsubj(login):
    return sql(f"select count(*) from radar_user where lower(login)=lower('{login}')")


def refusal_ids(body):
    found = []
    def walk(x):
        if isinstance(x, dict):
            if x.get("id") == 4000001:
                found.append(x.get("text"))
            for v in x.values():
                walk(v)
        elif isinstance(x, list):
            for v in x:
                walk(v)
    try:
        walk(json.loads(body))
    except Exception:
        pass
    return found


def px(**kw):
    http("POST", PX + "/__ctl", kw)


def pxlog():
    return json.loads(http("POST", PX + "/__log", {})[1])


def webhook(path, body, key=KEY, extra=None):
    h = {KEYH: key} if key is not None else {}
    return http("POST", f"{MP}/api/webhook/kratos/{path}", body, headers={**h, **(extra or {})})


def wh_body(ident_id, project, user_id, schema="subject", cookies=None, email="x@example.org"):
    return {"identity": {"id": ident_id, "schema_id": schema, "traits": {"email": email, "projects": [{"id": project, "userId": user_id}]}},
            "cookies": cookies or {}}


def kratos_admin_identity(i):
    return json.loads(http("GET", f"{KA}/admin/identities/{i}")[1])


def verify(op, email):
    time.sleep(2)
    msgs = json.loads(http("GET", f"{KA}/admin/courier/messages?recipient={urllib.parse.quote(email)}")[1])
    body = next(m["body"] for m in msgs if "code" in m["body"].lower())
    code = re.search(r"\b(\d{6})\b", body).group(1)
    flow_id = re.search(r"flow=([0-9a-f-]{36})", body).group(1)
    s, b = http("GET", f"{KP}/self-service/verification/flows?id={flow_id}", opener=op)
    s, b = http("POST", f"{KP}/self-service/verification?flow={flow_id}", {"method": "code", "code": code, "csrf_token": csrf(json.loads(b))}, opener=op)
    return s, json.loads(b).get("state") if s == 200 else b


ADM = admin_token()
auth = {"Authorization": "Bearer " + ADM}
org = json.loads(http("GET", MP + "/api/organizations", headers=auth)[1])[0]


def mkproject(name, status):
    body = {"projectName": name, "description": "d", "location": "l", "organization": {"id": org["id"], "name": org["name"]}}
    if status:
        body["projectStatus"] = status
    s, b = http("POST", MP + "/api/projects", body, headers=auth)
    return s, b


def setstatus(name, status):
    """Through the API (PUT), so MP caches stay coherent. status None -> SQL NULL."""
    pid = sql(f"select id from project where project_name='{name.replace(chr(39), chr(39)*2)}'")
    s, b = http("GET", f"{MP}/api/projects/{urllib.parse.quote(name)}", headers=auth)
    p = json.loads(b)
    if status is None:
        sql(f"update project set project_status=null where id={pid}")
        return 200
    p["projectStatus"] = status
    s, b = http("PUT", MP + "/api/projects", p, headers=auth)
    return s


# ---------------------------------------------------------------- 1. statuses
if "1" in SECTIONS:
    print("\n=== 1. registration into every project status ===")
    for name, status in [("t6-planning", "PLANNING"), ("t6-ongoing", "ONGOING"), ("t6-followup", "FOLLOW_UP"),
                         ("t6-ended", "ENDED"), ("t6-archived", "ARCHIVED"), ("t6-null", "ONGOING")]:
        s, b = mkproject(name, status)
        info(f"create project {name} {status}: {s}")
    sql("update project set project_status=null where project_name='t6-null'")  # a legacy row
    # creation without a status at all (API default)
    s, b = mkproject("t6-default", None)
    info("create project t6-default (no status sent): %s; stored status = %r" % (s, sql("select coalesce(project_status,'NULL') from project where project_name='t6-default'")))
    weird = ["Mary O'Neil @ Site 2", "a b  c", "x.y_z-1@h", "'"]
    for w in weird:
        s, b = mkproject(w, "ONGOING")
        info(f"create project {w!r}: {s}")
    print("statuses:", sql("select string_agg(project_name||'='||coalesce(project_status,'NULL'), ' | ' order by project_name) from project"))
    cases = [("t6-planning", False), ("t6-ongoing", True), ("t6-followup", False), ("t6-ended", False),
             ("t6-archived", False), ("t6-null", True), ("t6-default", True), ("t6-unknown", False)] + \
            [(w, True) for w in weird if sql(f"select count(*) from project where project_name='{w.replace(chr(39), chr(39)*2)}'") == "1"]
    for i, (proj, allowed) in enumerate(cases):
        email = f"s1-{i}@example.org"
        login = f"s1-user-{i}"
        s, b, op, dt = register(email, proj, login)
        ids = identities(email)
        if allowed:
            check(f"1 sign-up into {proj!r}: 200 + one identity + one subject", (s, len(ids), nsubj(login)), (200, 1, "1"))
        else:
            check(f"1 sign-up into {proj!r}: 400 + MP refusal + no identity + no user", (s, bool(refusal_ids(b)), len(ids), nsubj(login)), (400, True, 0, "0"))
    # status flipped after validate-time is covered by section 4. Re-registration of a refused identity works once the project opens:
    s, b, op, dt = register("s1-reopen@example.org", "t6-planning", "s1-reopen")
    check("1 refused PLANNING sign-up leaves nothing behind", (s, len(identities("s1-reopen@example.org"))), (400, 0))
    setstatus("t6-planning", "ONGOING")
    s, b, op, dt = register("s1-reopen@example.org", "t6-planning", "s1-reopen")
    check("1 same email succeeds once the project is ONGOING", (s, len(identities("s1-reopen@example.org")), nsubj("s1-reopen")), (200, 1, "1"))
    setstatus("t6-planning", "PLANNING")
    # refusal text must not leak the reason (R58)
    s1, b1, _, _ = register("s1-leak1@example.org", "t6-ended", "s1-leak1")
    s2, b2, _, _ = register("s1-leak2@example.org", "t6-unknown", "s1-leak2")
    check("1 refusal text is identical for closed and unknown projects (R58)", refusal_ids(b1), refusal_ids(b2))

# ---------------------------------------------------------------- 2. webhook key
if "2" in SECTIONS:
    print("\n=== 2. webhook key ===")
    setstatus("t6-ongoing", "ONGOING")
    s, b, opA, _ = register("k-victim@example.org", "t6-ongoing", "k-victim")
    VID = identities("k-victim@example.org")[0]["id"]
    body = json.dumps(wh_body(VID, "t6-ongoing", "k-new-login")).encode()
    hdrs = {
        "missing": [],
        "wrong": [(KEYH, "wrong")],
        "key minus last char": [(KEYH, KEY[:-1])],
        "key plus char": [(KEYH, KEY + "x")],
        "key uppercase": [(KEYH, KEY.upper())],
        "empty value": [(KEYH, "")],
        "whitespace value": [(KEYH, "   ")],
        "key with leading space": [(KEYH, " " + KEY)],
        "key with trailing space": [(KEYH, KEY + " ")],
        "8KB value": [(KEYH, "A" * 8192)],
        "64KB value": [(KEYH, "A" * 65536)],
        "duplicate header, wrong then right": [(KEYH, "wrong"), (KEYH, KEY)],
        "other header name": [("X-Kratos-Webhook-Key", KEY)],
        "other header name 2": [("X-Api-Key", KEY)],
    }
    for path in ["subjects/validate", "subjects", "subjects/activate"]:
        for label, h in hdrs.items():
            s, b = raw("POST", f"/managementportal/api/webhook/kratos/{path}", [("Content-Type", "application/json")] + h, body)
            if label.startswith("duplicate"):
                info(f"2 {path} [{label}] -> {s} {b[:60]!r}")
                continue
            if "leading space" in label or "trailing space" in label:
                info(f"2 {path} [{label}] -> {s} (HTTP strips optional whitespace around a header value, so the key still matches; not a defect)")
            elif label.endswith("KB value"):
                check(f"2 {path} [{label}] rejected (401/400/431)", s in (401, 400, 431, "ERR"), True, finding=f"{s}")
            else:
                check(f"2 {path} [{label}] -> 401 empty body", (s, b), (401, ""))
    check("2 no subject created by any unauthenticated call", nsubj("k-new-login"), "0")
    # header name case: HTTP header names are case-insensitive, so a Kratos/proxy that lowercases it must still work
    for label, name in [("lowercase", KEYH.lower()), ("UPPERCASE", KEYH.upper())]:
        s, b = raw("POST", "/managementportal/api/webhook/kratos/subjects/validate", [("Content-Type", "application/json"), (name, KEY)],
                   json.dumps(wh_body(VID, "t6-ongoing", "k-case-" + label.lower())).encode())
        check(f"2 validate with {label} header name and the right key is accepted", s, 200)
    # key in query string or body is not a credential
    s, b = raw("POST", f"/managementportal/api/webhook/kratos/subjects/validate?{KEYH}={KEY}&key={KEY}", [("Content-Type", "application/json")], body)
    check("2 key in query string is not accepted", s, 401)
    s, b = raw("POST", "/managementportal/api/webhook/kratos/subjects/validate", [("Content-Type", "application/json")],
               json.dumps({**wh_body(VID, "t6-ongoing", "k-b"), "key": KEY, KEYH: KEY}).encode())
    check("2 key in body is not accepted", s, 401)
    # other methods / routes under /api/webhook/kratos/**
    for m in ["GET", "PUT", "DELETE", "PATCH", "OPTIONS", "HEAD"]:
        for path in ["subjects/validate", "subjects", "subjects/activate"]:
            s, b = raw(m, f"/managementportal/api/webhook/kratos/{path}", [(KEYH, KEY)])
            check(f"2 {m} {path} with the key is not a handler (405/401/403)", s in (405, 401, 403), True, finding=f"{s}")
    for path in ["", "/", "subjects/", "subjects/validate/", "subjects/activate/", "subjects/validate;x=1", "subjects/../subjects", "SUBJECTS",
                 "subjects/%2e%2e/subjects", "nonexistent", "subjects/validate%00", "subjects//validate"]:
        s, b = raw("POST", f"/managementportal/api/webhook/kratos/{path}", [("Content-Type", "application/json")], body)
        s2, b2 = raw("POST", f"/managementportal/api/webhook/kratos/{path}", [("Content-Type", "application/json"), (KEYH, "wrong")], body)
        info(f"2 route /{path!r} no key -> {s}, wrong key -> {s2}")
        check(f"2 route .../{path} never creates or validates without key", nsubj("k-new-login"), "0")
    # trailing-slash variants: if Spring matches them they must still demand the key
    for path in ["subjects/validate/", "subjects/", "subjects/activate/", "subjects/validate;x=1"]:
        s, b = raw("POST", f"/managementportal/api/webhook/kratos/{path}", [("Content-Type", "application/json")], body)
        check(f"2 variant {path!r} without key is 401/404/403 (never 2xx)", s in (401, 404, 403, 405), True, finding=f"{s}")
    # with the key: direct calls
    s, b = webhook("subjects/validate", wh_body(VID, "t6-ongoing", "k-direct-ok"))
    check("2 validate with key, valid body -> 200 {}", (s, b), (200, "{}"))
    s, b = http("POST", f"{MP}/api/webhook/kratos/subjects/validate", None, headers={KEYH: KEY})
    check("2 validate with key and no body -> 400 refusal (not 5xx)", s, 400)
    for label, raw_body in [("malformed json", b"{not json"), ("empty object", b"{}"), ("null", b"null"), ("array", b"[]"),
                            ("wrong types", b'{"identity":{"id":5,"traits":"x"}}'), ("huge userId", json.dumps(wh_body("i", "t6-ongoing", "u" * 200000)).encode()),
                            ("projects not list", b'{"identity":{"id":"i","schema_id":"subject","traits":{"projects":"x"}}}'),
                            ("utf8 nul in login", json.dumps(wh_body("i", "t6-ongoing", "a\u0000b")).encode())]:
        s, b = raw("POST", "/managementportal/api/webhook/kratos/subjects/validate", [("Content-Type", "application/json"), (KEYH, KEY)], raw_body)
        check(f"2 validate with key, {label} -> 400/200 never 5xx", s in (400, 200, 413), True, finding=f"{s} {b[:80]!r}")
    # direct create with the key and an identity id Kratos does not know (a key holder)
    s, b = webhook("subjects", wh_body("00000000-aaaa-bbbb-cccc-000000000001", "t6-ongoing", "k-fake-identity"))
    info(f"2 direct create with key and a fabricated identity id -> {s}; subject row: {login_row('k-fake-identity')}  (key holder is trusted; Kratos is not consulted)")
    # direct create refuses linked identity
    s, b = webhook("subjects", wh_body(VID, "t6-ongoing", "k-second-for-same-identity"))
    check("2 create with key for an already-linked identity is refused", (s, nsubj("k-second-for-same-identity")), (400, "0"))
    s, b = webhook("subjects", wh_body("00000000-aaaa-bbbb-cccc-000000000002", "t6-ended", "k-ended"))
    check("2 create with key into ENDED is refused (defence in depth)", (s, nsubj("k-ended")), (400, "0"))
    s, b = webhook("subjects", {"identity": {"id": "", "schema_id": "subject", "traits": {"email": "e@e.org", "projects": [{"id": "t6-ongoing", "userId": "k-noid"}]}}})
    check("2 create with key and empty identity id is refused", (s, nsubj("k-noid")), (400, "0"))
    # logs must not contain the key or emails
    logtxt = open(MPLOG, errors="replace").read()
    check("2 MP log never contains the webhook key", KEY in logtxt, False)

# ---------------------------------------------------------------- 3. identity binding
if "3" in SECTIONS:
    print("\n=== 3. identity binding ===")
    setstatus("t6-ongoing", "ONGOING")
    s, b = http("POST", MP + "/api/subjects", {"login": "b-victim", "externalId": "b-victim-ext", "project": {"projectName": "t6-ongoing"}}, headers=auth)
    info(f"staff subject b-victim: {s}")
    forged = ["b-victim", "B-VICTIM", "b-victim ", " b-victim", "b-Victim", "admin", "ADMIN", "b-victim\n", "b-victím", "b-victim​"]
    for i, f in enumerate(forged):
        email = f"b-forge-{i}@example.org"
        s, b, _, _ = register(email, "t6-ongoing", f)
        n = len(identities(email))
        ok = s == 400 and n == 0
        if f == " b-victim":
            info(f"3 userId {f!r} (leading space): status {s}, identities {n}; MP logins like b-victim: {sql(chr(39).join(['select string_agg(chr(34)||login||chr(34), ', ' | ', ') from radar_user where login like ', '%b-victim%', '']).replace(chr(39)+' | '+chr(39), chr(39)+', '+chr(39)))}")
        else:
            check(f"3 forged/lookalike userId {f!r}: refused, no identity", (s, n), (400, 0),
              finding="accepted: a distinct login was created" if s == 200 else None)
    # R87: a staff-chosen externalId never becomes the Kratos identity link
    check("3 victim row unchanged, no identity link from externalId", login_row("b-victim"), "b-victim:true:")
    check("3 user count with login like b-victim", sql("select count(*) from radar_user where login like 'b-victim%'"), "1")
    # user supplies an identity id: Kratos creates the id; nothing in traits can set it
    s, b, opA, _ = register("b-a@example.org", "t6-ongoing", "b-a")
    IDA = identities("b-a@example.org")[0]["id"]
    s, b, opB, _ = register("b-b@example.org", "t6-ongoing", "b-b")
    IDB = identities("b-b@example.org")[0]["id"]
    s, b, opC, _ = register("b-c@example.org", "t6-ongoing", "b-c")
    IDC = identities("b-c@example.org")[0]["id"]
    check("3 each identity bound to its own subject", (login_row("b-a").split(":")[2], login_row("b-b").split(":")[2]), (IDA, IDB))
    # trait id smuggling: a trait named identity/id
    s, b, _, _ = register("b-smuggle@example.org", "t6-ongoing", "b-smuggle", extra_traits={"id": IDA, "identity": {"id": IDA}})
    info(f"3 register with extra traits id/identity -> {s}")
    check("3 extra traits cannot rebind A's identity", login_row("b-a").split(":")[2], IDA)
    # traits rewritten via the real settings flow (profile method), not the admin API
    s, b = http("GET", f"{KP}/self-service/settings/browser", opener=opA)
    flow = json.loads(b)
    s, b = http("POST", f"{KP}/self-service/settings?flow={flow['id']}", {"method": "profile", "csrf_token": csrf(flow),
                "traits": {"email": "b-a@example.org", "projects": [{"id": "t6-ongoing", "userId": "b-b"}]}}, opener=opA)
    info(f"3 settings flow (profile) rewriting projects[0].userId to b-b -> {s}")
    traits_now = kratos_admin_identity(IDA)["traits"]
    info(f"3 A's traits after settings flow: {traits_now.get('projects')}")
    # A verifies
    st, state = verify(opA, "b-a@example.org")
    check("3 A's verification flow passes", (st, state), (200, "passed_challenge"))
    time.sleep(3)
    check("3 A (bound at creation) is activated, though traits name b-b", sql("select activated from radar_user where login='b-a'"), "t")
    check("3 B is untouched", sql("select activated from radar_user where login='b-b'"), "f")
    # rewrite project id too (traits point to an ENDED project and to a nonexistent one)
    s, b = http("PUT", f"{KA}/admin/identities/{IDB}", {"schema_id": "subject", "state": "active",
                "traits": {"email": "b-b@example.org", "projects": [{"id": "t6-ended", "userId": "b-c"}]}})
    st, state = verify(opB, "b-b@example.org")
    time.sleep(3)
    check("3 B activated by identity although traits name another project/login", (sql("select activated from radar_user where login='b-b'"), sql("select activated from radar_user where login='b-c'")), ("t", "f"))
    # activate by a different session
    cookieA, cookieB, cookieC = session_cookie(opA), session_cookie(opB), session_cookie(opC)
    check("3 got session cookies", all([cookieA, cookieB, cookieC]), True)
    sql("update radar_user set activated=false where login in ('b-a','b-b','b-c')")
    s, b = webhook("subjects/activate", wh_body(IDC, "t6-ongoing", "b-c", cookies={"ory_kratos_session": cookieA}))
    check("3 activate for identity C with A's session -> 403, C untouched", (s, sql("select activated from radar_user where login='b-c'")), (403, "f"))
    s, b = webhook("subjects/activate", wh_body(IDA, "t6-ongoing", "b-a", cookies={"ory_kratos_session": cookieB}))
    check("3 activate for identity A with B's session -> 403, A untouched", (s, sql("select activated from radar_user where login='b-a'")), (403, "f"))
    s, b = webhook("subjects/activate", wh_body(IDC, "t6-ongoing", "b-c", cookies={"ory_kratos_session": "not-a-session"}))
    check("3 activate with a garbage session -> 403", (s, sql("select activated from radar_user where login='b-c'")), (403, "f"))
    s, b = webhook("subjects/activate", wh_body(IDC, "t6-ongoing", "b-c", cookies={}))
    check("3 activate with no session cookie -> 400", (s, sql("select activated from radar_user where login='b-c'")), (400, "f"))
    s, b = webhook("subjects/activate", wh_body("00000000-aaaa-bbbb-cccc-0000000000ff", "t6-ongoing", "b-c", cookies={"ory_kratos_session": cookieC}))
    check("3 activate for an identity id that differs from the session's -> 403", s, 403)
    # activate must not follow the body's traits (body says b-a, session/identity is C)
    s, b = webhook("subjects/activate", wh_body(IDC, "t6-ongoing", "b-a", cookies={"ory_kratos_session": cookieC}))
    check("3 activate for C with body traits naming b-a activates only C", (s, sql("select activated from radar_user where login='b-c'"), sql("select activated from radar_user where login='b-a'")), (200, "t", "f"))
    # logout A: the stale cookie must stop working
    s, b = http("GET", f"{KP}/self-service/logout/browser", opener=opA)
    lo = json.loads(b)
    http("GET", lo["logout_url"].replace("http://localhost:4433", KP), opener=opA)
    s, b = webhook("subjects/activate", wh_body(IDA, "t6-ongoing", "b-a", cookies={"ory_kratos_session": cookieA}))
    check("3 activate with a logged-out session -> 403", (s, sql("select activated from radar_user where login='b-a'")), (403, "f"))
    # admin-schema identity (neither subject nor researcher)
    # two identities racing for the same login
    print("-- race: two identities, same login, released together")
    orphans = 0
    for rnd in range(6):
        login = f"b-race-{rnd}"
        out = {}
        gate = threading.Barrier(2)
        def go(tag):
            em = f"b-race-{rnd}-{tag}@example.org"
            op = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cookiejar.CookieJar()))
            s, b = http("GET", f"{KP}/self-service/registration/browser", opener=op)
            flow = json.loads(b)
            gate.wait()
            s, b = http("POST", f"{KP}/self-service/registration?flow={flow['id']}", {"method": "password", "csrf_token": csrf(flow), "password": PW,
                        "traits": {"email": em, "projects": [{"id": "t6-ongoing", "userId": login}]}}, opener=op)
            out[tag] = (s, em)
        ts = [threading.Thread(target=go, args=(t,)) for t in "ab"]
        [t.start() for t in ts]; [t.join() for t in ts]
        idents = [e for t in "ab" for e in identities(out[t][1])]
        subs = nsubj(login)
        linked = sql(f"select identity from radar_user where login='{login}'")
        statuses = sorted(out[t][0] for t in "ab")
        winners = [i["id"] for i in idents]
        orphan = [i for i in winners if i != linked]
        info(f"race {rnd}: statuses={statuses} kratos identities={len(idents)} mp subjects={subs} linked={linked[:8]} orphan identities={len(orphan)}")
        orphans += len(orphan)
        check(f"3 race {rnd}: exactly one MP subject for the login", subs, "1")
        check(f"3 race {rnd}: no Kratos identity without a subject (orphan)", len(orphan), 0,
              finding="loser identity stored in Kratos while MP refused/failed its create; user cannot re-register with that email")
    info(f"race rounds total orphans: {orphans}")

# ---------------------------------------------------------------- 4. failure modes
if "4" in SECTIONS:
    print("\n=== 4. failure modes ===")
    if sql("select count(*) from project where project_name='t6-ongoing'") == "0":
        mkproject("t6-ongoing", "ONGOING")
    setstatus("t6-ongoing", "ONGOING")
    px(reset=True, token=ADM)
    # 4a. proxy (and so MP) unreachable at validate: stop the proxy? use 502 injection for MP-down, connection refused via proxy kill is run separately
    px(fail={"subjects/validate": 502})
    s, b, _, dt = register("f-down@example.org", "t6-ongoing", "f-down")
    check("4a validate hook gets 502 (MP down): Kratos aborts, no identity", (s, len(identities("f-down@example.org")), nsubj("f-down")), (500, 0, "0") if s == 500 else (s, 0, "0"),
          finding="orphan or unexpected status")
    info(f"4a MP-down at validate: kratos status {s}, took {dt}s, body: {b[:200]}")
    info(f"4a proxy saw validate attempts: {pxlog().count('subjects/validate')} (Kratos retries?)")
    px(reset=True)
    # 4b. validate slow
    for delay in [5, 40, 100]:
        px(reset=True, delay={"subjects/validate": delay})
        em = f"f-slow-{delay}@example.org"
        s, b, _, dt = register(em, "t6-ongoing", f"f-slow-{delay}")
        time.sleep(delay + 2 if dt < delay else 2)
        ids = identities(em)
        info(f"4b slow validate {delay}s: kratos status {s} after {dt}s; identities={len(ids)} mp user={nsubj(f'f-slow-{delay}')}")
        check(f"4b validate slow {delay}s: no orphan (identity iff subject)", (len(ids), nsubj(f"f-slow-{delay}")), (len(ids), str(len(ids))),
              finding="identity and subject disagree")
        if delay >= 40:
            check(f"4b validate slow {delay}s: Kratos aborts, nothing stored", (s != 200, len(ids)), (True, 0), finding=f"status {s} identities {len(ids)}")
    px(reset=True)
    # 4c. create hook fails (500) after validate passed
    px(fail={"subjects": 500})
    em = "f-create500@example.org"
    s, b, op, dt = register(em, "t6-ongoing", "f-create500")
    ids = identities(em)
    info(f"4c create hook 500: kratos status {s} after {dt}s body={b[:160]!r}; identities={len(ids)} mp subjects={nsubj('f-create500')}; proxy create attempts={pxlog().count('subjects')}")
    check("4c create hook fails after validate: no orphan Kratos identity", (len(ids), nsubj("f-create500")), (0, "0"),
          finding="ORPHAN: identity stored in Kratos, no MP subject (implementer concern 2)")
    px(reset=True)
    # re-register the same email
    s2, b2, op2, _ = register(em, "t6-ongoing", "f-create500")
    info(f"4c re-register same email + same userId after the orphan -> {s2}; body ids: {[m.get('text') for m in json.loads(b2).get('ui', {}).get('messages', [])] if s2 in (200, 400) else b2[:200]}")
    check("4c re-registration with the same email afterwards works (one identity, one subject)", (s2, len(identities(em)), nsubj("f-create500")), (200, 1, "1"),
          finding="user locked out: email already taken by the orphan identity and no subject exists")
    s3, b3, op3, _ = register(em, "t6-ongoing", "f-create500-b")
    info(f"4c re-register same email + new userId -> {s3}")
    # can the orphan log in and what happens
    if ids:
        s, b = http("GET", f"{KP}/self-service/login/api")
        fl = json.loads(b)
        s, b = http("POST", f"{KP}/self-service/login?flow={fl['id']}", {"method": "password", "identifier": em, "password": PW})
        info(f"4c orphan identity can log in via Kratos -> {s} (session issued without any MP subject)")
    # 4d. create hook 'login stolen after validate' (race on login between hooks)
    px(reset=True, token=ADM, steal="f-stolen")
    em = "f-stolen@example.org"
    s, b, op, dt = register(em, "t6-ongoing", "f-stolen")
    ids = identities(em)
    info(f"4d login taken between validate and create: kratos status {s}, identities={len(ids)}, mp rows for login: {login_row('f-stolen')}")
    check("4d validate passed, login taken, create refused: no orphan identity", len(ids), 0, finding="ORPHAN identity (same root cause as 4c)")
    # 4e. status flips to ENDED between validate and create
    class Flip(threading.Thread):
        def run(self):
            time.sleep(0.2)
            setstatus("t6-ongoing", "ENDED")
    px(reset=True, delay={"subjects/validate": 0})
    # emulate: validate ok -> flip -> create. Do with delay on the create path; flip during the delay.
    px(reset=True, delay={"subjects": 4})
    em = "f-flip@example.org"
    t = threading.Thread(target=lambda: (time.sleep(2), setstatus("t6-ongoing", "ENDED"))); t.start()
    s, b, op, dt = register(em, "t6-ongoing", "f-flip")
    t.join()
    ids = identities(em)
    info(f"4e project ENDED between validate and create: kratos status {s}, identities={len(ids)}, mp rows={nsubj('f-flip')}")
    check("4e status flip between the hooks: create refuses AND no orphan identity", (nsubj("f-flip"), len(ids)), ("0", 0), finding="ORPHAN identity (create refused, identity stored)" if ids else None)
    setstatus("t6-ongoing", "ONGOING")
    px(reset=True)
    # 4f. create hook slow beyond timeout: Kratos gives up, MP may still create the subject
    px(reset=True, delay={"subjects": 100})
    em = "f-createslow@example.org"
    s, b, op, dt = register(em, "t6-ongoing", "f-createslow")
    info(f"4f create hook slower than Kratos' timeout: kratos status {s} after {dt}s")
    time.sleep(105 - min(dt, 100) + 5)
    ids = identities(em)
    info(f"4f after the delayed call finished: identities={len(ids)} mp subject rows={nsubj('f-createslow')} row={login_row('f-createslow')}")
    check("4f slow create: identity and subject agree (both or neither)", (len(ids), nsubj("f-createslow")), (len(ids), str(len(ids))), finding="identity/subject mismatch")
    px(reset=True)
    # 4g. real connection refused (proxy stopped) is done by down.sh
    # 4h. the registration of a 'subject' when MP is stopped (SIGSTOP): done by hang.sh

# ---------------------------------------------------------------- 5. pairing
if "5" in SECTIONS:
    print("\n=== 5. pairing in each status (R84: not gated by status) ===")
    px(reset=True)
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec, utils
    ks = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../resources/config/keystore.p12")  # the test keystore MP signs with
    out = subprocess.run(["openssl", "pkcs12", "-in", ks, "-passin", "pass:radarbase", "-nodes", "-nocerts"], capture_output=True, text=True).stdout
    pk = next(k for k in (serialization.load_pem_private_key(m.encode(), None) for m in re.findall(r"-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----", out, re.S))
              if "ECPrivate" in type(k).__name__)
    def b64(x): return base64.urlsafe_b64encode(x).rstrip(b"=").decode()
    def mint(user, roles):
        now = int(time.time())
        hdr = {"alg": "ES256", "typ": "JWT", "kid": "radarbase-managementportal-ec"}
        pl = {"iss": "RADAR", "iat": now, "exp": now + 1800, "aud": ["res_ManagementPortal"], "sub": user,
              "scope": ["SUBJECT.READ", "SUBJECT.UPDATE", "PROJECT.READ", "SOURCE.READ", "SOURCETYPE.READ", "MEASUREMENT.CREATE"],
              "authorities": [r.split(":")[-1] for r in roles], "roles": roles, "sources": [], "client_id": "ManagementPortalapp",
              "user_name": user, "jti": "t6-" + user, "grant_type": "password"}
        si = b64(json.dumps(hdr).encode()) + "." + b64(json.dumps(pl).encode())
        der = pk.sign(si.encode(), ec.ECDSA(hashes.SHA256()))
        r, s_ = utils.decode_dss_signature(der)
        return si + "." + b64(r.to_bytes(32, "big") + s_.to_bytes(32, "big"))
    # a participant per status: signs up while ONGOING, then the project moves
    statuses = ["PLANNING", "ONGOING", "FOLLOW_UP", "ENDED", "ARCHIVED", None]
    for st in statuses:
        label = st or "NULL"
        proj = f"t6-pair-{label.lower().replace('_', '')}"
        mkproject(proj, "ONGOING")
        login = f"pair-{label.lower().replace('_', '')}"
        s, b, op, _ = register(f"{login}@example.org", proj, login)
        check(f"5 [{label}] participant signed up while ONGOING", s, 200)
        # activate through the real verification flow
        verify(op, f"{login}@example.org"); time.sleep(3)
        setstatus(proj, st)
        info("5 [%s] project status now %s" % (label, sql("select coalesce(project_status,'NULL') from project where project_name='" + proj + "'")))
        # staff pairing
        s, b = http("GET", f"{MP}/api/oauth-clients/pair?login={login}&clientId=pRMT", headers=auth)
        check(f"5 [{label}] staff pairing the participant", s, 200)
        # participant self-pairing (R84: must NOT be gated by status)
        tok = mint(login, [f"{proj}:ROLE_PARTICIPANT"])
        s, b = http("GET", f"{MP}/api/oauth-clients/pair?login={login}&clientId=pRMT", headers={"Authorization": "Bearer " + tok})
        if st in (None, "ONGOING"):
            check(f"5 [{label}] participant self-pairing (accepts enrolment)", s, 200)
        else:
            check(f"5 [{label}] participant self-pairing is NOT status-gated (R84)", s, 200,
                  finding="R84 violated: self-pair refused with " + str(s) + " " + b[:80] + " (OAuthClientsResource.getRefreshToken self-enrolment gate)")
        # token sanity: the minted token is valid at all
        s, b = http("GET", f"{MP}/api/subjects/{login}", headers={"Authorization": "Bearer " + tok})
        info(f"5 [{label}] minted participant token reads own subject -> {s}")

n_ok = sum(1 for _, ok, _ in results if ok)
print(f"\nSUMMARY {n_ok}/{len(results)} PASS")
for n, ok, f in results:
    if not ok:
        print("FAIL:", n, "|", f)
