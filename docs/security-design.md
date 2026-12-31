# Security Design: Authentication and Authorization (RBAC + ownership)

Status: **implemented** (S1-01 to S1-09, with the S1-08 review fixes merged, see [implementation/README.md](implementation/README.md); S1-10, the learner self-status endpoint in section 13, is implemented: owner action O2 was approved on 2026-12-25). This document is the specification those tasks implemented; when code and this document disagree, the implementer stops and reports. Where the implementation chose a detail the design leaves open, it is recorded in README section 8 (for example the JWKS refresh-limit semantics, the `invalid_token` challenge for several `Authorization` headers or an empty bearer token, and the decision-log line format).

Related: [architecture.md](architecture.md) (current system), [production-architecture.md](production-architecture.md) (target checklist), `src/main/resources/openapi/openapi.yaml` (HTTP contract).

## 1. Goals and non-goals
**Goals**
1. Every request except the three public endpoints carries a verified identity.
2. Every operation is allowed or denied by one central policy: role-based grants plus one ownership rule.
3. A learner can act only on their own registration; staff act on any; only admins manage learner records.
4. Auth works the same way in every environment. There is no "auth off" switch.
5. Failures are explicit and safe: 401 vs 403 used correctly, no reasons or secrets leaked.

**Non-goals (this milestone)**
- Issuing tokens, login, sessions, refresh tokens (an identity provider does this).
- Token revocation lists, mTLS, API keys for machines (roadmap).
- Rate limiting (gateway concern; see section 12).
- Multi-tenant or multi-offering scoping.

## 2. Threat model (what the design must stop)
| Threat | Example | Control (section) |
|---|---|---|
| Unauthenticated access | `curl -X DELETE .../enrollments/s1` with no token | Default deny; public allow-list (6.4) |
| Forged token | Self-signed JWT with `roles:["ADMIN"]` | Signature verified against trusted keys (4) |
| Algorithm confusion | RS256 public key used as HS256 secret; `alg: none` | Algorithm pinned per mode; unsigned tokens rejected (4.2) |
| Expired or foreign token | Token for another API (`aud`) or another issuer | `exp`, `iss`, `aud` checks (4.3) |
| Insecure direct object reference (IDOR) | Learner `s2` drops learner `s1` | Ownership rule (5.3) |
| Privilege escalation | Unknown or user-editable role names | Roles only from the signed token; unknown names ignored (4.4) |
| Information disclosure | Learner reads every other learner's id via the snapshot | `OFFERING_READ` limited to staff (5.2); generic error bodies (7) |
| Identity spoofing via input | Learner id taken from body or query instead of the token | Identity comes from `sub` only (5.1) |
| Secret leakage | Token or secret written to logs | Logging rules (8) |
| Resource exhaustion | Huge bodies, token floods | Body bound (exists); gateway rate limit (12) |

## 3. Decisions
| # | Decision | Rationale |
|---|---|---|
| SD1 | OAuth2 bearer access tokens in JWT format, validated locally by the API (resource-server model) | Standard; no call to the identity provider per request |
| SD2 | Library: `com.nimbusds:nimbus-jose-jwt`, exact version pinned (9.40 at design time) | JDK has no JWT/JWKS support; never hand-roll signature or claim validation. Mature, widely used, no transitive framework |
| SD3 | Two modes, exactly one configured: **JWKS** (RS256 or ES256, production) and **HMAC** (HS256 shared secret, local development and tests only) | Production keys rotate at the provider; dev needs tokens without a provider |
| SD4 | No disabled or permissive mode in any environment | A dev-only bypass eventually ships; tests use real signed tokens |
| SD5 | Authorization = RBAC (roles grant permissions) + one attribute rule (ownership: `sub == learnerId`) | Covers staff vs self cleanly without a policy engine (forbidden by scope) |
| SD6 | Policy enforced in an application-layer service (`SecuredWaitlistService`), not in HTTP handlers | Handlers stay thin; any future adapter (CLI, gRPC) gets the same enforcement |
| SD7 | The domain interface `CourseOfferingService` stays security-free | Keeps the verified domain core and its 46 tests unchanged |
| SD8 | Non-domain errors become RFC 9457 Problem Details (`application/problem+json`) | Standard error shape; required for 401/403 anyway |
| SD9 | Snapshot (`GET /v1/offering`) is staff-only | It exposes other learners' ids |
| SD10 | TLS terminates at the ingress/gateway; the app listens on plain HTTP inside the private network | Standard container deployment; documented as a deployment requirement |

## 4. Authentication
### 4.1 Request handling
1. Read the `Authorization` header. Exactly one header value must be present: more than one `Authorization` header is **401** (never read only the first). Accept only `Bearer <token>` (scheme case-insensitive, single space, non-empty token). A token longer than 16 KB is **401** without being parsed.
2. Missing or wrong scheme: **401**, header `WWW-Authenticate: Bearer realm="waitlist"`.
3. Present but invalid (any check in 4.2 to 4.4 fails): **401**, header `WWW-Authenticate: Bearer realm="waitlist", error="invalid_token"`.
4. Valid: build a `Principal(subject, roles)` and continue to authorization.

### 4.2 Signature and algorithm
| Mode | Accepted algorithms | Keys |
|---|---|---|
| JWKS | RS256, ES256 only | Fetched from `AUTH_JWKS_URL` (https only) with Nimbus `JWKSourceBuilder` (not the deprecated `RemoteJWKSet`) and a `DefaultResourceRetriever` with 2 s connect timeout, 2 s read timeout and a 50 KB size limit; keys cached; refresh on unknown `kid` rate-limited to at most one per 30 s, so tokens with random `kid` values cannot flood the provider or tie up request threads; retry once on fetch failure |
| HMAC | HS256 only | `AUTH_HMAC_SECRET`, UTF-8 bytes, at least 32 bytes (256 bits) |

Unsigned (`alg: none`) and any algorithm outside the mode's list are rejected. HS256 tokens are rejected in JWKS mode and vice versa.

Token verification (including any JWKS fetch) happens before the domain call, so it never runs inside the in-memory offering lock or the PostgreSQL offering transaction.

### 4.3 Claims
| Claim | Rule |
|---|---|
| `iss` | Required; exact match with `AUTH_ISSUER` |
| `aud` | Required; must contain `AUTH_AUDIENCE` |
| `exp` | Required; not expired (60 s clock skew) |
| `nbf` | If present, honoured (60 s skew) |
| `iat` | Required |
| `sub` | Required; non-blank, no leading/trailing whitespace (the padding predicate of the learner id rule, design-spec 2 rule 7: NBSP included). This is the caller's identity and, for learners, their `learnerId`. A `sub` with an inner control character authenticates, but its own-id requests get the domain 400 `INVALID_REQUEST` (5.5) |
| roles | Located by `AUTH_ROLES_CLAIM` (default `roles`). A plain name selects a top-level claim (`roles`, `cognito:groups`, or a namespaced URL claim such as `https://example.com/roles`). A value starting with `/` is a JSON Pointer (RFC 6901) into the claims, for nested formats such as `/realm_access/roles`. The value must be an array of strings. Absent or JSON `null` = no roles. Any other non-array value, or an array containing `null` or a non-string element (for example `["LEARNER", null]` or `["LEARNER", 1]`) = 401 |

### 4.4 Roles from the token
- Names are matched case-insensitively to `LEARNER`, `REGISTRAR`, `ADMIN` after trimming.
- Unknown names are ignored (not an error), so the identity provider can carry other roles.
- An authenticated principal with no recognised role is valid but is denied every protected operation (403).
- Nested role claims are supported through the JSON Pointer form of `AUTH_ROLES_CLAIM` (4.3), so the choice of identity provider (owner action O1) needs configuration only, not code.
- A token with several roles gets the union of their permissions (5.2); a `REGISTRAR` who is also a `LEARNER` keeps registrar rights.

### 4.5 Configuration (fail fast at startup)
| Variable | Required | Notes |
|---|---|---|
| `AUTH_ISSUER` | yes | Exact issuer string |
| `AUTH_AUDIENCE` | yes | This API's audience |
| `AUTH_JWKS_URL` | one of these two | Production. Must be an absolute `https://` URL; `http`, `file` and every other scheme fail startup |
| `AUTH_HMAC_SECRET` | one of these two | Dev/test only. At least 32 bytes. Never set in production |
| `AUTH_ROLES_CLAIM` | no | Default `roles`. Plain claim name, or a JSON Pointer starting with `/` (4.3). An invalid pointer fails startup |

Startup fails with a clear message (naming variables, never values) if issuer or audience is missing, if both or neither of JWKS/HMAC is set, if the secret is too short, or if the JWKS URL is malformed or not `https`. Unit tests do not need a network or https: they use the package-private in-memory key source factory (section 6).

### 4.6 Development tokens
A `DevTokenCli` main class in the jar mints HS256 tokens from `AUTH_HMAC_SECRET`, `AUTH_ISSUER`, `AUTH_AUDIENCE`: arguments `<subject> <ROLE[,ROLE]> [ttlMinutes=60]`. It refuses to run without the secret. Docker Compose sets dev auth variables from `.env`; `.env.example` documents generating the secret (`openssl rand -base64 48`).

## 5. Authorization
### 5.1 Identity rule
The caller's identity is the token `sub` and nothing else. No request body, query parameter or header can assert or override identity. The `{learnerId}` path parameter is the **target** of the operation; for learners it must equal `sub` (5.3).

### 5.2 Roles and permissions (RBAC)
| Permission | Meaning |
|---|---|
| `OFFERING_READ` | Read the offering snapshot (all enrolled and waitlisted ids) |
| `ENROLLMENT_SELF` | Enroll or drop where target `learnerId == sub` |
| `ENROLLMENT_ANY` | Enroll or drop any learner |
| `LEARNER_MANAGE` | Create or replace learner records |
| `OFFERING_MANAGE` | Change the offering definition (the capacity) |

| Role | OFFERING_READ | ENROLLMENT_SELF | ENROLLMENT_ANY | LEARNER_MANAGE | OFFERING_MANAGE |
|---|---|---|---|---|---|
| LEARNER | - | yes | - | - | - |
| REGISTRAR | yes | yes | yes | - | - |
| ADMIN | yes | yes | yes | yes | yes |

Filling open seats (`POST /v1/offering/promotions`) needs `ENROLLMENT_ANY`, because it enrolls learners other than the caller.

A principal's permissions are the union over its roles. The grant table lives in one class (`AccessPolicy`) and nowhere else.

### 5.3 Ownership rule (the attribute check)
`canActOnEnrollment(principal, learnerId)` is true iff the principal has `ENROLLMENT_ANY`, or has `ENROLLMENT_SELF` and `principal.subject().equals(learnerId)`: exact, case-sensitive comparison of the percent-decoded path segment with `sub`. Neither side is trimmed, case-folded or Unicode-normalised, so whitespace or look-alike variants of a learner's own id are "someone else's id" (403), never a 400.

### 5.4 Endpoint access matrix
| Method and path | Public | LEARNER | REGISTRAR | ADMIN |
|---|---|---|---|---|
| `GET /v1/health` | yes | yes | yes | yes |
| `GET /v1/health/ready` | yes | yes | yes | yes |
| `GET /v1/openapi.yaml` | yes | yes | yes | yes |
| `GET /v1/offering` | - | 403 | yes | yes |
| `GET /v1/offering/waitlist` (H2-01) | - | 403 | yes | yes |
| `GET /v1/offering/summary` (H2-01) | - | 403 | yes | yes |
| `PUT /v1/offering/enrollments/{learnerId}` | - | own id only, else 403 | yes | yes |
| `DELETE /v1/offering/enrollments/{learnerId}` | - | own id only, else 403 | yes | yes |
| `GET /v1/offering/enrollments/{learnerId}` (S1-10) | - | own id only, else 403 | yes | yes |
| `PUT /v1/learners/{learnerId}` | - | 403 | 403 | yes |
| `POST /v1/offering/promotions` | - | 403 | yes | yes |
| `PUT /v1/offering/capacity` | - | 403 | 403 | yes |

Every route not on the public allow-list requires authentication. The allow-list is exactly three routes: `GET /v1/health` (liveness), `GET /v1/health/ready` (readiness, H2-02: orchestrator probes carry no token) and `GET /v1/openapi.yaml`. A new route is protected by default; making it public requires adding it to the allow-list and this table.

### 5.5 Where enforcement happens
```text
JDK HTTP server (before any application code)
  0. syntactically invalid request URI (e.g. malformed escape %zz) -> 400 text/html
HTTP adapter (WaitlistHttpServer)
  1. match route            -> 404 unknown path (no auth needed to learn a path does not exist)
  2. public allow-list?     -> serve, done. Matched on (method, path): exactly (GET, /v1/health),
                               (GET, /v1/health/ready) and (GET, /v1/openapi.yaml). Any other method on those paths is
                               treated as protected (401 without a token, 405 with one)
  3. authenticate           -> 401
  4. method allowed?        -> 405 with Allow header
  5. call SecuredWaitlistService(principal, ...)
SecuredWaitlistService (application layer)
  6. AccessPolicy check     -> AccessDeniedException -> 403
  7. delegate to CourseOfferingService / LearnerRegistry (domain behaviour, not changed by the security layer:
     400 INVALID_REQUEST, 404, 409, 422, 201/202/200 exactly as today)
```
Consequences of this order (tests must pin them):
- A learner calling `PUT /v1/offering/enrollments/%20s1%20` gets **403** (not their id), an admin gets **400**.
- `POST` to a protected path without a token gets **401**, with a token gets **405**.
- Domain outcomes and their HTTP codes do not change for authorized callers.

Path-segment edge cases (verified against the running server on 2026-12-12; tests must pin each):
| Request path segment | Without token | Learner `sub=a` | Admin |
|---|---|---|---|
| `%zz` (malformed escape) | 400 text/html from the JDK server (step 0) | same | same |
| empty (`.../enrollments/`) | 401 | 403 | 400 `INVALID_REQUEST` |
| `%20a` / `a%20` | 401 | 403 | 400 `INVALID_REQUEST` |
| `%C2%A0a` / `a%C2%A0` (NBSP or another Unicode space at either end) | 401 | 403 | 400 `INVALID_REQUEST` |
| `a%2Fb` (decodes to `a/b`) | 401 | 403 | domain result for id `a/b` (for example 404 `LEARNER_NOT_FOUND`) |
| `a+b` (`+` is literal in paths) | 401 | 403 | domain result for id `a+b` |
| `a` | 401 | allowed | allowed |
| `%FF` (decodes to U+FFFD) | 401 | 403 | domain result for that id (404 `LEARNER_NOT_FOUND`) |
| `a%0Ab` (newline, or any other control character) | 401 | 403, and the denial log line must not contain a raw newline (section 8) | 400 `INVALID_REQUEST` (O6) |
| `POST /v1/health` or `POST /v1/health/ready` | 401 | 405 | 405 |

The rows above give the results of `PUT` and `DELETE`. For `GET` (status read, section 13) the columns are the same, except that on the `a%2Fb`, `a+b` and `%FF` rows the admin gets 200 with state `NOT_PRESENT`, not 404.

Decoding: the JDK server already rejects malformed escapes (step 0), and `URLDecoder` replaces invalid UTF-8 rather than failing, so a decode error in the adapter is not expected. If one occurs anyway, the adapter answers 400 problem+json `BAD_REQUEST` at step 1, before authentication (syntax-only, same for every caller), never a 500.

**Accepted exception (step 0).** The JDK server rejects unparseable URIs itself, with a plain-HTML 400, before authentication. This cannot be changed without replacing the server. It is not a validation oracle: the outcome depends only on URL syntax and is identical for every caller, so it reveals nothing about learners, registrations or permissions. The response is not problem+json; the OpenAPI file notes this.

## 6. Components to build
| Component | Package | Responsibility |
|---|---|---|
| `Role` (enum) | security | LEARNER, REGISTRAR, ADMIN; lenient parse from claim strings |
| `Permission` (enum) | security | The four permissions in 5.2 |
| `Principal` (record) | security | `subject`, `Set<Role>`; validated, immutable |
| `AccessPolicy` | security | Grant table, `permissionsOf`, `canViewOffering`, `canActOnEnrollment`, `canManageLearners`. Pure, static, no I/O |
| `TokenVerifier` (interface) | security | `Principal verify(String token) throws AuthenticationException` |
| `JwtTokenVerifier` | security | Nimbus-based implementation of section 4; factories `hmac(...)`, `jwks(...)`, `fromConfig(Map)`, and a package-private factory taking an in-memory key source for tests |
| `AuthenticationException` | security | Checked; message for logs only |
| `AccessDeniedException` | security | Unchecked; carries the permission that was missing (for logs) |
| `SecuredWaitlistService` | security | Methods `snapshot(Principal)`, `enroll(Principal, learnerId)`, `drop(Principal, learnerId)`, `putLearner(Principal, learnerId, courses)`; checks policy, logs the decision with protocol-neutral fields only (section 8), delegates to the existing `CourseOfferingService` and the existing `api.LearnerRegistry` interface (do not create a new learner interface). No HTTP types or HTTP terms in this class |
| `DevTokenCli` | security | Section 4.6 |
| Changes in `WaitlistHttpServer` | http | Steps 1 to 5 of 5.5; Problem Details for all non-domain errors |
| Changes in `WaitlistApiApplication` | http | Build `JwtTokenVerifier.fromConfig(System.getenv())` and `SecuredWaitlistService`; fail fast |

## 7. Error contract (RFC 9457)
All non-domain error responses use `Content-Type: application/problem+json`:
```json
{
  "type": "urn:waitlist:problem:forbidden",
  "title": "Forbidden",
  "status": 403,
  "detail": "You are not allowed to perform this operation.",
  "code": "FORBIDDEN"
}
```
| Status | `code` | `detail` (fixed text; never the internal reason) |
|---|---|---|
| 400 | `BAD_REQUEST` | Validation message for learner setup input (as today) |
| 400 | `BAD_REQUEST` | `PUT` or `DELETE` enrollment with an invalid or repeated `Idempotency-Key` (checked after the permission): "Invalid Idempotency-Key: send one header of 1 to 255 visible ASCII characters." |
| 401 | `UNAUTHORIZED` | "Missing or invalid bearer token." |
| 403 | `FORBIDDEN` | "You are not allowed to perform this operation." |
| 404 | `NOT_FOUND` | "No such resource." |
| 405 | `METHOD_NOT_ALLOWED` | "Allowed: <methods>" |
| 422 | `IDEMPOTENCY_KEY_REUSED` | `PUT` or `DELETE` enrollment: "This Idempotency-Key was already used with a different request." |
| 500 | `INTERNAL_ERROR` | "Unexpected server error." |

Domain outcomes (`EnrollResult`, `DropResult`, including their 400/404/409/422 codes) keep their current JSON bodies; clients read the body `status` field. This split is documented in the OpenAPI file.

The same status code can therefore have two media types, intentionally:
| Request | Status | Content-Type | Body |
|---|---|---|---|
| Admin `PUT /v1/offering/enrollments/%20s1%20` | 400 | `application/json` | `EnrollResult` (`INVALID_REQUEST`) |
| Admin `DELETE /v1/offering/enrollments/%20s1%20` | 400 | `application/json` | `DropResult` (`INVALID_REQUEST`) |
| Admin `PUT /v1/learners/%20s1%20` | 400 | `application/problem+json` | `Problem` (`BAD_REQUEST`) |
| Admin `DELETE /v1/offering/enrollments/never-seen` | 404 | `application/json` | `DropResult` (`NOT_ENROLLED`) |
| Anyone, unknown path | 404 | `application/problem+json` | `Problem` (`NOT_FOUND`) |
| `PUT` or `DELETE` enrollment, invalid `Idempotency-Key` | 400 | `application/problem+json` | `Problem` (`BAD_REQUEST`) |
| Admin `PUT` enrollment, missing prerequisite | 422 | `application/json` | `EnrollResult` (`PREREQUISITE_NOT_MET`) |
| `PUT` or `DELETE` enrollment, `Idempotency-Key` reused with another request | 422 | `application/problem+json` | `Problem` (`IDEMPOTENCY_KEY_REUSED`) |
The OpenAPI file declares the exact media type per operation and status, and the HTTP tests assert `Content-Type` for each row.

## 8. Logging and audit
- Never log the `Authorization` header, the token, the HMAC secret, or a full claims set.
- Authentication failure: DEBUG, reason only (for example "token rejected: expired").
- Authorization decisions are logged once, by `SecuredWaitlistService`, with protocol-neutral fields only: `subject`, `operation` (`SNAPSHOT`, `WAITLIST_PAGE`, `SUMMARY`, `STATUS`, `ENROLL`, `DROP`, `PUT_LEARNER`), `target` learnerId, and `outcome` (`DENIED` with the missing permission, or the resulting domain status; for a request with an `Idempotency-Key` also `REPLAYED`, the stored response was returned and nothing ran, or `KEY_REUSED`, refused with 422). Denials at INFO; successful mutations at INFO; successful reads at DEBUG. HTTP method and route belong to the access log (task H2-05), not here.
- Sanitize every caller-controlled value before logging (`target`, `subject`): replace `\r`, `\n`, `\t` and other ISO control characters with their escaped form (`\n` as the two characters backslash and n), and truncate to 128 characters with a marker. Path parameters reach the log before domain validation, so `a%0Ab` must not split a log line (CRLF log injection). One shared helper does this; it has its own unit test.
- Startup: INFO the auth mode (JWKS or HMAC) and issuer; never the secret or full URL query strings.
- Public endpoints leak nothing: `/v1/health` returns only the static `{"status":"UP"}` and `/v1/health/ready` only `{"status":"READY"}` or, when the store does not answer within 2 seconds, a fixed 503 problem body (no version, dependency or host details). The readiness body never contains a dependency's error text.

## 9. OpenAPI changes
- `components.securitySchemes.bearerAuth`: `type: http`, `scheme: bearer`, `bearerFormat: JWT`.
- Top-level `security: [ { bearerAuth: [] } ]`; `security: []` on `/v1/health`, `/v1/health/ready` and `/v1/openapi.yaml`.
- `401` and `403` responses (shared `components.responses.Unauthorized` / `Forbidden`, schema `Problem`) on every protected operation.
- A `Role` schema enum (LEARNER, REGISTRAR, ADMIN) and, per operation, a description line "Roles: ..." matching the matrix in 5.4.
- Replace the `Error` schema with `Problem` (section 7).
- Declare the media type per response exactly as the table in section 7 (domain 400/404 = `application/json`; non-domain errors = `application/problem+json`). Note in `info.description` that a malformed request URI can receive a plain-HTML 400 from the server itself (section 5.5, step 0).
- Contract test extended: every `Role` value is in the file; every protected route declares 401 and 403.

## 10. Test plan (all must exist before S1 is done)
**AccessPolicy (unit)**: full matrix for each role and combinations; multi-role union (`LEARNER`+`REGISTRAR` can act on another learner); no roles = nothing; ownership true for own id, false for other id, false for differently-cased id, false for the id with a leading or trailing space.

**JwtTokenVerifier (unit)**: valid HS256; valid RS256 via in-memory JWKS; expired; `nbf` in future; wrong issuer; wrong audience; missing `sub`; blank/whitespace `sub`; `alg: none`; HS256 token in JWKS mode; tampered signature; roles claim absent (no roles); roles claim a string not an array (rejected); unknown role ignored; nested roles via JSON Pointer (`/realm_access/roles`); namespaced URL claim name; invalid pointer rejected at construction; `roles: null` = no roles; `["LEARNER", null]` and `["LEARNER", 1]` rejected; `fromConfig` rejects `http://` and `file:` JWKS URLs; secret shorter than 32 bytes rejected at construction; `fromConfig` failure cases (missing issuer, both modes, neither mode, bad URL).

**SecuredWaitlistService (unit)**: each method allowed/denied per role; denial throws before any domain call (verify the domain state is unchanged).

**HTTP (integration, real server)**: no token -> 401 + `WWW-Authenticate`; bad token -> 401 with `error="invalid_token"`; public endpoints work without a token; learner enroll/drop own id -> 201/200; learner other id -> 403; learner snapshot -> 403; learner and registrar learner-put -> 403; admin all allowed; ordering cases from 5.5; every row of the path-segment edge-case table in 5.5; two `Authorization` headers -> 401; token over 16 KB -> 401; `Content-Type` asserted for every row of the table in section 7; every error body is `application/problem+json`; existing functional HTTP tests pass using tokens.

**Contract**: section 9.

**Logging (unit)**: the sanitizer escapes `\r`, `\n`, `\t`, other control characters, and truncates over-long values; a denial for target `a\nb` produces a single log line.

**Regression**: the 41 domain tests (21 in-memory + 20 PostgreSQL, out of 46 in total; the other 5 are HTTP tests updated in S1-05) pass unchanged.

## 11. Rollout and operations
1. Ship with HMAC mode in Docker Compose for local use; production must set JWKS variables (owner action O1).
2. Existing callers without tokens will get 401 after deploy: this is a breaking change for any current client; announce and version note in the OpenAPI `info.description`.
3. Key rotation: JWKS rotation is handled by the provider and the key cache. HMAC secret rotation (dev only) is a restart with a new secret; all old tokens become invalid.
4. Runbook entries: "all requests 401" (check issuer/audience/clock skew, JWKS reachability), "a user gets 403" (check roles claim name and values in their token).

## 12. Out of scope, recorded for later
- Rate limiting per subject and per IP: at the gateway.
- Token revocation and very short TTL policy: identity provider configuration.
- Machine-to-machine clients (client credentials grant) map onto REGISTRAR or a new role later.
- Database-level least privilege (separate migrator and app roles): implemented (H2-08), see [docker/postgres/roles.sql](../docker/postgres/roles.sql) and the README section "Database roles".
- Learner self-status endpoint: implemented as task S1-10 (section 13).

## 13. Learner self-status (task S1-10, implemented; owner action O2 approved 2026-12-25)
Problem: without a read endpoint a waitlisted learner can learn their position only by repeating a mutating `PUT` enroll.

- Route: `GET /v1/offering/enrollments/{learnerId}`. Same ownership rule as enroll/drop (`ENROLLMENT_SELF` for own id, `ENROLLMENT_ANY` for any), so a learner can read only their own status.
- Response 200: `{"learnerId": "...", "state": "ENROLLED" | "WAITLISTED" | "NOT_PRESENT", "waitlistPosition": <1-based or null>}`. Never other learners' ids. `NOT_PRESENT` is a 200, not a 404, so the response does not distinguish "never registered" from "dropped".
- Invalid id: 400 `INVALID_REQUEST` for staff, 403 for learners (same ordering as 5.5).
- Domain change (additive): a read method `RegistrationStatus statusOf(String learnerId)` on `CourseOfferingService`, implemented in both stores under the same lock / row lock as snapshot, with shared tests in the abstract suite. Existing methods are unchanged.
