// Scenario driver for keto-e2e.sh. Usage: node keto-e2e.mjs seed | run <backend>
// Everything goes through the Oathkeeper gateway like a real client. Prints one `PASS|FAIL name` line per check.
import { readFileSync, writeFileSync, existsSync } from 'node:fs'
import { randomBytes } from 'node:crypto'

const E = process.env
const GW = `http://127.0.0.1:${E.E_PORT_GATEWAY}`, MP = `${GW}/managementportal`
const KA = `http://127.0.0.1:${E.E_PORT_KRATOS_ADMIN}/admin`
const HP = `http://127.0.0.1:${E.E_PORT_HYDRA_PUBLIC}`, HA = `http://127.0.0.1:${E.E_PORT_HYDRA_ADMIN}/admin`
const SEP = `http://127.0.0.1:${E.E_PORT_SEP}`, KETO = `http://127.0.0.1:${E.E_PORT_KETO_READ}`
const STATE = E.E2E_STATE
const rnd = () => randomBytes(4).toString('hex')
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const OAUTH_REDIRECT = 'http://127.0.0.1:9/cb'

let failed = 0
const check = (name, ok, extra = '') => { if (!ok) failed++; console.log(`${ok ? 'PASS' : 'FAIL'} ${name}${ok ? '' : ' :: ' + extra}`) }

// ---- tiny cookie jar + fetch
class Jar { c = {}
  add(res) { for (const s of res.headers.getSetCookie()) { const [kv] = s.split(';'); const i = kv.indexOf('='); const k = kv.slice(0, i), v = kv.slice(i + 1); if (!v) delete this.c[k]; else this.c[k] = v } }
  get h() { return Object.entries(this.c).map(([k, v]) => `${k}=${v}`).join('; ') } }
async function j(url, { jar, method = 'GET', body, headers = {} } = {}) {
  const res = await fetch(url, { method, redirect: 'manual', signal: AbortSignal.timeout(30000),
    headers: { accept: 'application/json', ...(body !== undefined ? { 'content-type': 'application/json' } : {}), ...(jar?.h ? { cookie: jar.h } : {}), ...headers },
    body: body !== undefined ? JSON.stringify(body) : undefined })
  jar?.add(res)
  const text = await res.text(); let json; try { json = JSON.parse(text) } catch {}
  return { status: res.status, json, text, headers: res.headers }
}
const claims = (t) => JSON.parse(Buffer.from(t.split('.')[1], 'base64url'))
const csrf = (f) => f.ui.nodes.find((n) => n.attributes.name === 'csrf_token')?.attributes.value
const must = (r, what, ...ok) => { if (!ok.includes(r.status)) throw new Error(`${what}: HTTP ${r.status} ${r.text.slice(0, 300)}`); return r }

// ---- sign in through the SEP auth app + Hydra and return the access token (and its claims)
async function signIn(email, password, scopeOf) {
  const id = (await j(`${KA}/identities?credentials_identifier=${encodeURIComponent(email)}`)).json?.[0]
  if (!id) throw new Error('no identity for ' + email)
  const scopes = id.metadata_public?.scope ?? []
  const client = must(await j(`${HA}/clients`, { method: 'POST', body: { client_id: 'c' + rnd(), grant_types: ['authorization_code'], response_types: ['code'],
    token_endpoint_auth_method: 'none', redirect_uris: [OAUTH_REDIRECT], scope: ['openid', ...scopes].join(' '), audience: ['res_ManagementPortal'] } }), 'client', 201).json
  const jar = new Jar()
  const f = must(await j(`${SEP}/api/ory/login/browser`, { jar }), 'login flow', 200).json
  must(await j(`${SEP}/api/ory/login?flow=${f.id}`, { jar, method: 'POST', body: { email, password, csrf_token: csrf(f) } }), 'login ' + email, 200)
  const hjar = new Jar()
  const q = new URLSearchParams({ client_id: client.client_id, response_type: 'code', scope: ['openid', ...scopes].join(' '), state: 'state' + rnd(), redirect_uri: OAUTH_REDIRECT, audience: 'res_ManagementPortal' })
  const toHP = (u) => u.replace(/^http:\/\/localhost:\d+/, HP)
  const a = await j(`${HP}/oauth2/auth?${q}`, { jar: hjar })
  const lc = new URL(a.headers.get('location')).searchParams.get('login_challenge')
  if (!lc) throw new Error('no login_challenge: ' + a.status)
  const l = must(await j(`${SEP}/api/oauth/login/accept?login_challenge=${encodeURIComponent(lc)}`, { jar, method: 'POST', body: { remember: false } }), 'login accept', 200)
  const r = await j(toHP(l.json.redirect_to), { jar: hjar })
  const cc = new URL(r.headers.get('location'), HP).searchParams.get('consent_challenge')
  if (!cc) throw new Error('no consent_challenge: ' + r.status + ' ' + r.headers.get('location'))
  const c = must(await j(`${SEP}/api/oauth/consent?consent_challenge=${encodeURIComponent(cc)}`, { jar, method: 'POST', body: { consentAction: 'accept', grantScope: ['openid', ...scopes], remember: false } }), 'consent', 200)
  const fin = await j(toHP(c.json.redirect_to), { jar: hjar })
  const code = new URL(fin.headers.get('location')).searchParams.get('code')
  if (!code) throw new Error('no code: ' + fin.headers.get('location'))
  const tok = await (await fetch(`${HP}/oauth2/token`, { method: 'POST', headers: { 'content-type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({ grant_type: 'authorization_code', code, redirect_uri: OAUTH_REDIRECT, client_id: client.client_id }) })).json()
  if (!tok.access_token) throw new Error('no token: ' + JSON.stringify(tok).slice(0, 200))
  return { token: tok.access_token, claims: claims(tok.access_token) }
}
const api = (token, path, opts = {}) => j(`${MP}/api${path}`, { ...opts, headers: { authorization: `Bearer ${token}`, ...(opts.headers ?? {}) } })

async function setPassword(email, password) {
  const id = (await j(`${KA}/identities?credentials_identifier=${encodeURIComponent(email)}`)).json?.[0]
  const full = (await j(`${KA}/identities/${id.id}`)).json
  must(await j(`${KA}/identities/${id.id}`, { method: 'PUT', body: { schema_id: full.schema_id, traits: full.traits, state: 'active', metadata_public: full.metadata_public,
    credentials: { password: { config: { password } } } } }), 'set password', 200)
}
const PW = () => `Pw-${rnd()}-${rnd()}-xK9!`

// ---- seed: organisation, projects, researchers, subjects (run once, under the token backend)
async function seed() {
  const admin = await signIn('admin@e2e.example.org', E.E2E_ADMIN_PASSWORD)
  const A = admin.token
  const org = `E2EOrg${rnd()}`
  must(await api(A, '/organizations', { method: 'POST', body: { name: org, description: 'e2e', location: 'x' } }), 'org', 201)
  // p1 has a space and an apostrophe, the characters the MP name regex allows besides letters
  const names = { p1: `Keto O'Neil ${rnd()}`, p2: `Keto Two ${rnd()}`, ended: `Keto Ended ${rnd()}` }
  const status = { p1: 'ONGOING', p2: 'ONGOING', ended: 'ENDED' }
  const ids = {}
  for (const k of Object.keys(names)) {
    ids[k] = must(await api(A, '/projects', { method: 'POST', body: { projectName: names[k], description: 'e2e', location: 'x', organizationName: org, projectStatus: status[k],
      startDate: '2020-01-01T00:00:00Z', ...(k === 'ended' ? { endDate: '2021-01-01T00:00:00Z' } : {}) } }), 'project ' + k, 201).json.id
  }
  const users = {}
  for (const [k, proj] of [['r1', 'p1'], ['r2', 'p2']]) {
    const login = `e2e_${k}_${rnd()}`, email = `${login}@e2e.example.org`, password = PW()
    must(await api(A, '/users', { method: 'POST', body: { login, email, firstName: k, lastName: 'e2e', langKey: 'en', activated: true,
      roles: [{ projectId: ids[proj], authorityName: 'ROLE_PROJECT_ADMIN' }] } }), 'user ' + k, 201)
    await setPassword(email, password)
    users[k] = { login, email, password }
  }
  const subs = {}
  for (const p of ['p1', 'p2']) {
    const login = `e2e_s_${p}_${rnd()}`
    must(await api(A, '/subjects', { method: 'POST', body: { login, project: { projectName: names[p] }, status: 'ACTIVATED' } }), 'subject ' + p, 201)
    subs[p] = login
  }
  writeFileSync(STATE, JSON.stringify({ org, names, ids, users, subs }))
  console.log('seeded')
}

// ---- scenarios for one backend
async function run(backend) {
  const S = JSON.parse(readFileSync(STATE, 'utf8')), n = S.names, ids = S.ids, tag = `[${backend}] `
  const t = (name, ok, extra) => check(tag + name, ok, extra)
  const r1 = await signIn(S.users.r1.email, S.users.r1.password)
  const admin = await signIn('admin@e2e.example.org', E.E2E_ADMIN_PASSWORD)
  if (backend !== 'token') {
    // markers are not written while writeUrl is unset (R109), so rebuild the tuples after switching
    const rs = await api(admin.token, '/admin/keto/resync', { method: 'POST' })
    t('resync ok', rs.status === 200 && rs.json?.failed === 0, rs.text)
  }

  // 1. researcher sees own project's subjects, not another project's
  const own = await api(r1.token, `/projects/${encodeURIComponent(n.p1)}/subjects`)
  t('1 researcher lists own project subjects (200)', own.status === 200 && JSON.stringify(own.json).includes(S.subs.p1), own.status + own.text.slice(0, 120))
  const mine = await api(r1.token, `/subjects/${S.subs.p1}`)
  t('1 researcher reads own subject (200)', mine.status === 200, String(mine.status))
  const other = await api(r1.token, `/subjects/${S.subs.p2}`)
  t('1 researcher gets 403 on other project subject', other.status === 403, String(other.status))
  const otherList = await api(r1.token, `/projects/${encodeURIComponent(n.p2)}/subjects`)
  t('1 researcher gets 403 on other project subject list', otherList.status === 403, String(otherList.status))

  // 2. participant joins an ONGOING project; token sub is the MP subject login
  const email = `e2e-${rnd()}@e2e.example.org`, password = PW()
  const join = await j(`${SEP}/api/internal/study/${encodeURIComponent(n.p1)}/join`, { method: 'POST', headers: { 'x-internal-api-key': E.E2E_INTERNAL_API_KEY },
    body: { email, password, traits: { name: 'e2e' } } })
  t('2 participant joins ONGOING project', join.status === 200, join.status + join.text.slice(0, 200))
  const idn = (await j(`${KA}/identities?credentials_identifier=${encodeURIComponent(email)}`)).json?.[0]
  const login = idn?.traits?.projects?.[0]?.userId
  const pt = await signIn(email, password).catch((e) => ({ err: String(e) }))
  t('2 participant signs in', !!pt.token, pt.err)
  if (pt.token) {
    const sub = await api(admin.token, `/subjects/${login}`)
    t('2 token sub equals MP subject login', pt.claims.sub === login && sub.status === 200 && sub.json?.login === login, `sub=${pt.claims.sub} login=${login} mp=${sub.status}`)
  }

  // 3. ENDED project: refused and no Kratos identity left behind
  const email2 = `e2e-${rnd()}@e2e.example.org`
  const j2 = await j(`${SEP}/api/internal/study/${encodeURIComponent(n.ended)}/join`, { method: 'POST', headers: { 'x-internal-api-key': E.E2E_INTERNAL_API_KEY },
    body: { email: email2, password: PW(), traits: { name: 'e2e' } } })
  const left = (await j(`${KA}/identities?credentials_identifier=${encodeURIComponent(email2)}`)).json
  t('3 ENDED project join refused', j2.status >= 400 && j2.status < 500, String(j2.status) + j2.text.slice(0, 150))
  t('3 no Kratos identity created', Array.isArray(left) && left.length === 0, JSON.stringify(left).slice(0, 150))

  // 4. gateway
  const gw = async (path, method = 'GET') => (await fetch(GW + path, { method, redirect: 'manual' })).status
  for (const [name, path, m, ok] of [
    ['registration browser', '/kratos/self-service/registration/browser', 'GET', [403, 404]],
    ['registration submit', '/kratos/self-service/registration?flow=x', 'POST', [403, 404]],
    ['registration api', '/kratos/self-service/registration/api', 'GET', [403, 404]],
    ['webhook', '/managementportal/api/webhook/kratos/subjects', 'POST', [404]],
    ['webhook validate', '/managementportal/api/webhook/kratos/subjects/validate', 'POST', [404]],
    ['kratos admin', '/kratos/admin/identities', 'GET', [404]],
    ['kratos admin via ..', '/kratos/self-service/login/../../admin/identities', 'GET', [404]],
  ]) { const s = await gw(path, m); t(`4 gateway ${name} blocked`, ok.includes(s), String(s)) }
  const pub = await gw('/kratos/self-service/login/api')
  t('4 gateway still serves Kratos login flow (200)', pub === 200, String(pub))
  const mpUp = (await fetch(`${MP}/api/projects`)).status
  t('4 gateway reaches MP api (401 without token)', mpUp === 401, String(mpUp))

  // 6. UserScopeChecker with a project admin of p1
  const lg = `e2e_u_${rnd()}`
  const mk = (login, pid) => ({ login, email: `${login}@e2e.example.org`, firstName: 'u', lastName: 'e2e', langKey: 'en', activated: true, roles: [{ projectId: pid, authorityName: 'ROLE_PROJECT_AFFILIATE' }] })
  const c1 = await api(r1.token, '/users', { method: 'POST', body: mk(lg, ids.p1) })
  t('6 project admin creates user with own project role (201)', c1.status === 201, c1.status + c1.text.slice(0, 120))
  const c2 = await api(r1.token, '/users', { method: 'POST', body: mk(`e2e_v_${rnd()}`, ids.p2) })
  t('6 project admin creating user with other project role gets 403', c2.status === 403, String(c2.status))
  const g = await api(r1.token, `/users/${S.users.r2.login}/roles`)
  t('6 GET roles of other-project user gets 403', g.status === 403, String(g.status))
  const put = await api(r1.token, `/users/${lg}/roles`, { method: 'PUT', body: [{ projectId: ids.p1, authorityName: 'ROLE_PROJECT_AFFILIATE' }, { projectId: ids.p2, authorityName: 'ROLE_PROJECT_AFFILIATE' }] })
  t('6 PUT roles adding other project role gets 403', put.status === 403, String(put.status))

  // 7. OPL namespaces on Keto (R8)
  const ns = await j(`${KETO}/namespaces`)
  const have = new Set((ns.json?.namespaces ?? []).map((x) => x.name))
  t('7 Keto has the OPL namespaces', ['Platform', 'Organization', 'Project', 'Subject', 'User', 'Source'].every((x) => have.has(x)), ns.text.slice(0, 150))

  if (failed) process.exitCode = 1
}

const [cmd, arg] = process.argv.slice(2)
try { if (cmd === 'seed') await seed(); else await run(arg) } catch (e) { console.log('FAIL fatal :: ' + (e.stack ?? e).toString().split('\n').slice(0, 4).join(' | ')); process.exitCode = 1 }
