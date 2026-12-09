# Rulebook: access control

Until now every caller who reached a port could act as the operator or as any member: the REST API was
bound to the loopback interface for that reason. This chapter says who may do what once the venue is
exposed. It applies to the REST API and the FIX gateway; the engine stays unaware of credentials (ADR-0017).
Every rule ID is cited by tests through `@Rulebook("AC-xxx")`.

Terms used below:
- **Principal**: a configured user (REST) or session (FIX), with a name, a secret and, for a member, the
  member it acts for and, for a trader of a member, that trader (MB-005).
- **Role**: `READ` (queries), `MEMBER` (order entry for its own member), `ADMIN` (the operator).

## Authentication

**AC-001: Authentication.** With security enabled (the default), every REST request must carry valid HTTP
Basic credentials, or a bearer token (AC-014), and every FIX Logon must carry a `Password` (tag 554) that matches its CompID. A request
without or with wrong credentials is answered `401`, and a Logon is rejected. Nothing is processed for an
unauthenticated caller.

**AC-002: Credentials are stored as hashes.** A user's or session's secret is configured as a salted hash with
an algorithm prefix (`{bcrypt}…`). A secret without a prefix, which would be plain text, makes the venue refuse
to start.

**AC-003: Failing closed.** With security enabled, the venue refuses to start if no user is configured and no
token issuer either (AC-014), or if a FIX session has no password. Disabling security is an explicit setting (`lob.security.enabled=false`), logged
as a warning at start-up.

**AC-014: Bearer tokens from an OpenID Connect provider.** With `lob.security.oidc.issuer-uri` set, a REST request
may instead carry `Authorization: Bearer <JWT>` issued by that provider, alongside or instead of Basic users. The
venue accepts a token only if all of these hold, and answers `401` otherwise:

- it is signed with RS256, PS256 or ES256 by a key in the provider's key set, from `lob.security.oidc.jwk-set-uri`
  (required: the venue does not discover it); never unsigned, never with a shared secret; it is an access token
  (`typ` JWT or none), and a token bound to a client certificate is refused, as the REST port does not ask for one;
- its `iss` is exactly the issuer, its `aud` names the venue (`lob.security.oidc.audience`, required: without it
  a token issued for another service would do), it has a subject and an expiry, and it has not expired
  (`lob.security.oidc.clock-skew`, 60 s, allowed for the clocks);
- its roles claim (`lob_roles` by default) lists only `READ`, `MEMBER` or `ADMIN`, in ASCII letters of either case,
  and a `MEMBER` token names its member in the member claim (`lob_member`): the same roles and member binding as a
  configured user (AC-004, AC-005).

The venue fetches the key set at most once in 30 seconds, whatever key IDs tokens name, waits at most 2 seconds for
it, and keeps the keys it has through an outage of the provider: a slow or absent provider makes tokens fail at once,
and never holds the API or its Basic users. A token is never logged, not even when it is refused, and no claim's
value is echoed in the answer; a refusal is audited like a failed login (AC-006). Lockouts (AC-009) do not apply: a
token cannot be guessed.

## Authorisation

**AC-004: Roles.** A `READ` principal may query instruments, books, order status (of the orders it may see, AC-017)
and the market-data feed. A
`MEMBER` may also enter, replace and cancel orders, for its own member only. An `ADMIN` may do everything: set
the trading phase, set a member's limits, suspend and resume a member (the kill switch), set a trader's limits,
suspend and resume a trader (its kill switch), suspend and resume a FIX session (RK-015), and act for any member. A request above the caller's role is
answered `403`.

**AC-005: Member binding.** A `MEMBER` principal's orders are entered for the member configured for it. The
`X-Member-Id` header may be omitted, or must name that member; another member is answered `403`. An `ADMIN`
that names a member acts for it, and without the header acts as the operator (member `0`).

**AC-015: Only the venue's members.** A REST request acts only for a member configured in `lob.members`, or for the
operator. A `MEMBER` user whose `member-id` is not one of them makes the venue refuse to start; a `MEMBER` token
naming one is answered `401`; an `X-Member-Id` header naming one is answered `400`, from any caller and with security
off too. A FIX session acts for the member its CompID is provisioned under, as before (MB-001).

**AC-016: Principals bound to a trader.** A member's traders are configured under it
(`lob.members[i].traders`), each with a positive ID unique within the member, and act through their own principals:
- a user with `trader-id` acts for that trader of its `member-id`, and a token for the trader in its trader claim
  (`lob.security.oidc.trader-claim`, `lob_trader` by default); without either, or with a trader claim of `0`, a
  principal acts for its member itself, trader `0`. A token whose trader claim is not `0` or a positive ID, or names a
  trader its member does not have, or is not a `MEMBER` token, or is an `ADMIN` token, is refused (`401`);
- a FIX session listed under a trader (`lob.members[i].traders[j].fix-comp-ids`) acts for that trader, and one listed
  under the member for the member itself, or, order by order, for a trader of the member that the order names
  (MB-009); one session per trader, and all of a member's sessions share its self-trade group (SP-001), so they never
  trade with each other;
- the `X-Trader-Id` header may be omitted by a `MEMBER` principal, or must name its own trader; anything else is
  answered `403`. An `ADMIN` naming a member may name one of its configured traders; a trader the member does not have,
  or a trader without a member, is answered `400`.

The venue refuses to start if a member lists a trader ID twice, if a FIX CompID is configured twice anywhere in
`lob.members`, if a user's `trader-id` is not a trader of its `member-id`, or if a user with a `trader-id` is not a
`MEMBER` user (an `ADMIN` or a `READ` user acts for no trader). A token naming a trader that is not configured under
its member, or naming one without being a `MEMBER` token, is answered `401`. Only an `ADMIN` sets a trader's limits
or suspends and resumes it (AC-004), and only for a configured trader: another is answered `404`.

**AC-017: An order's status is its owner's.** `GET .../orders/{orderId}` answers with an order's real status only
to a principal that may see it: a `MEMBER` principal bound to the order's member, and, for a principal bound to a
trader other than `0`, only for that trader's own orders (trader `0`, the member itself, sees all its member's
orders, as it may cancel them, MB-007); an `ADMIN`, who sees every order; and any caller while security is off. To
any other caller, a `READ` principal or another member's, the order is answered exactly as an unknown one (`200`,
`resting: false`, `restingQuantity: 0`), so that nobody learns that another's order exists, nor a hidden order's
remainder (PW-006). The `X-Member-Id` and `X-Trader-Id` headers do not change it. Whose order it is, is decided on the
instrument's thread, with the book as it is then, so the answer cannot be raced.

**AC-006: Failures are logged.** A failed authentication is logged with the user name and the source address,
never with a secret.

**AC-007: FIX logon.** A FIX session logs on only if its Logon `Password` is accepted for its CompID; the
reason of a refusal is not revealed to the peer. Drop-copy sessions authenticate the same way.

**AC-009: Repeated failures lock the name out.** After `maxFailures` failed authentications in a row for
one user name (REST) or CompID (FIX) from one source address, further attempts for that name from that address
are refused for `lockout`, without checking the secret: REST answers `429` with `Retry-After`, a FIX Logon is
rejected as any failed Logon (AC-007). A success clears the count; an attempt counts as a failure from the
moment it starts until it is known to have succeeded, so attempts in parallel do not add guesses: at most
`maxFailures` minus the failures so far are checked at once for a name and address, and another waits up to
2 seconds for one of them to finish, then is refused with `429`, reason `AUTHENTICATION_BUSY`. REST user
names are counted without regard to case, as they are looked up; an IPv6 address counts for its /64 network.
The lockout is per name and address, so a caller cannot lock a member out from another address. This holds with security enabled; the defaults are 5
failures and 1 minute, and `maxFailures` `0` switches it off. Lockouts are kept in memory and logged.

**AC-012: Verified credentials are remembered briefly.** HTTP Basic sends the credentials with every request,
and bcrypt makes each check cost tens of milliseconds by design. Once bcrypt has accepted a user's credentials,
the same credentials are accepted without bcrypt for `credentialCache` (10 minutes by default; `0` checks every
request). The venue keeps only an HMAC-SHA256 of the password under a random key that exists in its memory alone,
compares it in constant time, and remembers only successes, at most one per configured user. A wrong password is
always checked by bcrypt and counted (AC-009), and a locked-out name is refused before the cache is consulted;
while failures are counted for a name from an address, its credentials are checked by bcrypt again, whose success
clears them. A negative `credentialCache` stops the venue from starting.

## Encryption in transit

**AC-010: TLS on every exposed port.** With security enabled, the REST API, a management port of its own (the
actuator, `management.server.port`) and the FIX acceptor accept only TLS 1.2 or 1.3 on an address other than
loopback: the venue refuses to start if any of them would listen beyond loopback in clear, and checks it before
it opens any of them.
Credentials (HTTP Basic, the FIX Logon password) and orders never cross a network unencrypted. A venue whose TLS is
terminated in front of it (an ingress, a load balancer) says so explicitly (`lob.security.tls-terminated-in-front`),
and is logged as a warning at start-up. The market data feeds carry public data and no credentials, and are not
covered.

**AC-011: FIX over TLS, optionally mutual.** The FIX acceptor uses the venue's own key store, never a default one.
With `need-client-auth`, a session's connection must also present a certificate issued by a CA in the venue's trust
store, or the handshake fails before any FIX message; the Logon password is still checked (AC-007).

**AC-013: A member's certificate names its CompID.** With mutual TLS, a session logs on only if the certificate its
connection presented has exactly one common name, and that name is the CompID it logs on as: a member's trusted
certificate proves which member it is, not just that it is one, so one member cannot log on as another with its own
certificate. Drop-copy sessions are bound the same way, to their own CompID. Every common name counts, those of a
multi-valued name included. The certificate is checked before the password: a Logon from any other certificate is
rejected with the same answer as a wrong password, whatever password it carried, counts as a failed Logon (AC-009),
and is logged with the certificate's subject and serial. `lob.fix.tls.bind-certificate-to-comp-id=false` switches
this off, for certificates that cannot name their member. A venue upgraded with mutual TLS already on must issue
its members certificates named after their CompIDs first, or switch this off: their Logons are refused otherwise.

## Browsers

**AC-008: No writes from another site.** (A request with a bearer token is outside this rule: a browser never
attaches one by itself, and a page on another site cannot set the header without the venue's CORS consent, which it
never gives.) A browser that has answered a Basic challenge resends the credentials
on its own, so a page on another site could make it enter or cancel orders for its user (cross-site request
forgery). A request that changes something (any method but `GET`, `HEAD`, `OPTIONS` and `TRACE`) is refused
with `403` when the browser marks it as coming from elsewhere: a `Sec-Fetch-Site` other than `same-origin` or
`none`, or, from a browser too old for Fetch Metadata, an `Origin` header without `Sec-Fetch-Site`. A request
that changes something with a body an HTML form can send (`application/x-www-form-urlencoded`,
`multipart/form-data`, `text/plain`) is refused whatever its headers: the API reads only JSON, and some old
browsers send neither header. Refusing creates no session. This holds with security on or off. Clients that
are not browsers send neither header and a JSON body, and are not affected.

