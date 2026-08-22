# Changelog

All notable changes to the IdentityIQ Account Correlation Assistant Plugin.

## [2.0.2] - Approval workflow fixes

Found and fixed during runtime verification of the 2.0.1 security fixes on a live
IIQ instance. None of these were flagged by the SailPoint review; all surfaced from
actually exercising the approval flow end-to-end.

### Fixed
- **Approvers had no way to add a comment.** The Manager Approval and Identity
  Confirmation steps' custom Forms placed every field inside a `type="datatable"`
  section, which IIQ renders read-only regardless of any other setting. The
  workflow's own comment-capture code was fully wired up but had nothing to
  capture. Added a real editable comment field to both Forms.
- **Submitted comments were silently dropped.** A Form field's submitted value
  only flows back into the workflow case if its variable name is listed in that
  Approval step's `send` attribute. The new comment fields were added to the
  Form but not to `send`, so they stayed null. Both `send` lists were updated.
- **A step-ending scoping bug crashed correlation silently.** A local variable
  (`dummy`, the empty placeholder identity left behind after correlation) was
  declared inside a nested `if` block, then referenced in an unrelated `catch`
  block below where it was out of scope. Whenever the placeholder cleanup hit a
  database constraint violation (common - see the 2.0.1 fix note on this same
  cleanup), BeanShell threw an uncaught "Undefined argument" error that killed
  the entire step with no further logging. Fixed by declaring the variable at
  the correct scope.
- **The result email could report "correlation failed" when it had actually
  succeeded.** A case variable set inside one workflow Step's `<Script>` was
  read back as null by the next step. Instrumented logging confirmed the
  symptom (value present at the end of one step, null at the start of the
  next) and a fix (also calling `WorkflowContext.setVariable()` at every
  assignment point) resolved it - but that fix landed in the same pass as an
  unrelated scoping-bug fix (see below), so the two were never isolated from
  each other. A later review found the `setVariable()` javadoc explicitly
  states it "is not necessary" for exactly this purpose, contradicting the
  original theory. The actual root cause is now believed to be the scoping
  bug in the same script, which threw an uncaught error that killed the step
  before completion. The `setVariable()` calls are left in place (harmless)
  but should not be read as a proven fix for a persistence issue that was
  never actually confirmed to exist independently of the scoping bug.
- **The approval-request email could show two different scores.** The "Score"
  badge used the server-recomputed value (correct, per the 2.0.1 threshold
  fix); the "Why" explanation text next to it was built from the raw
  client-supplied text and could describe an entirely different, stale score.
  Both now come from the same recomputed match.

### Fixed - second pass (pre-publish code review)
A full review across the Java, AngularJS UI, and workflow XML/packaging before
the public GitHub release, verifying the fixes above and independently
checking for anything else. Findings:
- **A real unguarded gap**, same class as the 2.0.1 approval-owner fix: if
  the matched identity somehow failed to resolve, the workflow still routed
  to Identity Confirmation, whose owner script has no null-guard of its own
  (risking a silent auto-approve with no work item). Added a resolved-guard
  variable; falls back to Manager Approval instead. No-op in normal use,
  since the REST layer already validates the identity before launch -
  defense in depth for any other caller of this workflow.
- A workflow variable (`managerName`) was computed with real logic but never
  actually read by anything - the approval owner is independently re-derived
  by a separate, more complete algorithm. A comment calling it "the single
  source of truth" was false; corrected. The dead computation was left in
  place (still has diagnostic log value).
- Two Java log statements logged raw client input instead of the sanitizing
  wrapper used everywhere else in the file (incomplete 2.0.1 log-forging
  fix) - completed. An unhandled null-pointer on a missing POST body on the
  two single-item REST endpoints (the bulk endpoints already guarded this) -
  fixed. A null element in a bulk request would abort the whole batch instead
  of being reported as one failed item - fixed. ~105 lines of fully
  duplicated, never-called scoring logic removed. One inconsistently
  unwrapped `decache()` call fixed for consistency.
- Both email templates' `<Body>` had a leading blank line before `<html>` -
  harmless in practice, but contradicted the file's own documented detection
  rule. Fixed. `build.xml` hardcoded the compiled jar's manifest version to
  `1.0` regardless of the plugin's actual version - fixed.

### Also
- 1500+ test-lab Identity records with no email address were populated with a
  placeholder so IIQ's own "no email address, skipping notification" guard
  (present in `sailpoint.api.Workflower` itself, not this plugin) stopped
  masking approval-flow tests. Not a plugin change - lab data only.

## [Planned - 2.1.0]

### One-click approve/decline from email (parked 2026-07-03)
Email buttons currently deep-link to the work item; the decision is made there.
Planned: encode the decision in the button, land on a small plugin confirmation
page (behind IIQ login/SSO), and complete the work item via a new authenticated
REST endpoint. Design constraints agreed:
- Decision applies on POST after an explicit Confirm click — never on page load
  (mail scanners / Outlook link-preview follow links with the user's session).
- Endpoint verifies authenticated user = work item owner, including workgroup
  membership, server-side.
- Real error messages for already-actioned / expired / not-yours.
- Before building: verify the supported 8.5 API for programmatically completing
  a work item with an approval decision (Workflower) against local JavaDocs.

## [2.0.1] - Security review remediation

Addresses findings from the SailPoint security review of the published plugin.
No functional changes to matching or approval routing beyond the fixes listed.

### Security
- **Replaced the bundled AngularJS.** Releases 1.0.0 and 2.0.0 shipped a file whose banner
  read `AngularJS NES v1.9.10 / (c) 2023 HeroDevs, Inc.` under the HeroDevs NES licence,
  while the docs claimed plain AngularJS 1.8.0. NES is a commercial post-EOL support build
  and is not redistributable in a public release. Now ships stock **AngularJS v1.8.3 (MIT)**.
  Licence text added in `THIRD-PARTY-NOTICES`.
- **Match threshold is now enforced server-side.** `POST /orphan/correlate` and
  `/orphan/correlate-bulk` previously accepted any score; only the UI applied
  `matchThreshold`, so a hand-crafted request could correlate an account at any confidence.
  The server now recomputes the score and refuses below the threshold, and fails closed if
  the score cannot be verified.
- **Approval work items are no longer logged before request validation**, and all
  request-supplied values written to the log are stripped of control characters and
  length-bounded (log-forging / log-flooding).

### Fixed
- **Approval owner was reported incorrectly.** When the matched identity had no resolvable
  manager, the UI stated the requester owned the approval. The work item actually goes to
  the `ServiceAccount-Approvers` workgroup, or to `spadmin` if that workgroup is absent.
  The REST layer now mirrors the workflow's own owner resolution (2-level manager walk,
  skipping inactive managers and the requester) and returns the true owner, and the UI
  shows an explicit warning when an approval escalates rather than reaching a manager.
- **Duplicate-approval check no longer misfires on account names containing `_` or `%`.**
  These are SQL `LIKE` wildcards and `Filter.MatchMode` does not escape wildcards inside
  the value, so e.g. `svc_backup` also matched `svcXbackup` and produced a false
  "approval already pending". The account name is no longer interpolated into the `LIKE`
  pattern; the exact match is performed in Java instead, which is correct on every
  supported database.

### Documentation
- Installation guide referenced the 1.0.0 zip and a `/dist/` folder that does not exist;
  both now point at the Releases page.
- Added the **required** post-install step to populate the `ServiceAccount-Approvers`
  workgroup, which is imported empty.
- README linked to `docs/01_Deployment_Guide.docx`, which is not in the repository; it now
  links to `docs/installation.md` and `docs/configuration.md`.
- Corrected the AngularJS version and licence throughout.

### Notes
- Email templates were reviewed for HTML injection in approver comments and left unchanged:
  IdentityIQ already HTML-escapes all variables passed into an HTML email template (IIQ 8.5
  System Configuration guide, "IdentityIQ Email Templates > HTML Escaping"). A guard comment
  was added to the template file recording the two conditions that keep that protection
  working - the body must open with `<html>`, and the legacy `$(...)` syntax must never be
  introduced.

## [2.0.0] - 2026-07-03

### 3-way approval routing
- Approval target selector: route to **manager**, **identity** (matched person confirms ownership), or **both** (identity confirms first, then manager approves)
- Self-approval blocked: admin cannot send identity-path approval to themselves
- Sequential two-step approval for "both" mode with comment carry-forward

### Manager chain walk (inactive/leaver handling)
- If the resolved manager is inactive (`identity.isInactive()`), the workflow walks up to 2 levels to the grandmanager
- Requester-exclusion at each level prevents self-approval loops
- Falls back to configurable workgroup (`orcFallbackApproverGroup`, default `ServiceAccount-Approvers`), then `spadmin`
- `Workgroup-ServiceAccountApprovers.xml` auto-imported on plugin install

### Scoring engine improvements
- **Inactive identity penalty removed** (-30 was masking valid matches) — inactive status now surfaced as a UI warning badge (`fa-user-times`) without distorting score
- **Employee ID padding tolerance** — leading-zero normalised comparison scores +25 instead of -40 conflict penalty
- **Nickname canonicalisation** — ~70 common English nicknames (Bob↔Robert, Bill↔William, etc.) via `StringMatch.canonicalFirstName()`
- **Diacritics stripping** — post-NFD replacements for ł, ø, ß, æ, đ, þ, œ and their uppercase variants
- **Email-is-login detection** — when the email local part equals the login, the username signal isn't double-counted (jsmith fix)
- **Single-signal cap** — any match based on a single signal type capped at 94 (prevents a lone email match from scoring 100)
- **Thin-evidence floor** — weak matches capped at `matchThreshold - 5` instead of hardcoded 79

### Batched candidate queries (performance)
- 3-phase scan: extract all keys → bulk `Filter.in()` queries (chunks of 50) into shared candidate pool → per-orphan scoring against pool
- Pool cap: `Math.max(200, orphanCount * 2)` to bound memory
- `Filter.ignoreCase(Filter.in())` with try/catch fallback (unverified on all IIQ versions)
- Cached `filteredResults()` in UI — single computation with cache key, replaces 6+ redundant `.filter()` calls
- Single-pass `recomputeCounts()` replaces 4 separate filter passes

### Email templates
- Both templates rewritten as HTML table-based layout with inline styles (email-client safe)
- Approval email: coloured confidence badge (green ≥80, amber 50-79, red <50), "Review & Approve" / "Review & Decline" deep-link buttons using `$spTools.formatURL`
- Result email: green/red outcome banner, summary table
- Bodies wrapped in `<html><body>` — IIQ determines HTML vs plain text by checking if body starts with `<html>`

### Bug fixes
- **Hibernate session conflict on workflow launch** — removed `context.decache()` calls on objects the Workflower re-loads as approval owners
- **Manager variable not surviving step hand-off** — owner script now resolves manager directly from matched identity instead of relying on a variable set in a prior step
- **Email rendering as raw HTML** — wrapped template bodies in `<html><body>` tags (IIQ only renders HTML when body starts with `<html>`)

---

## [1.0.0] - 2026-06-03

### Initial public release

#### Features
- Scan any non-authoritative application for uncorrelated (orphan) accounts
- Weighted fuzzy matching engine (employee ID, email/UPN, username, display name, first/last name, organisation signals)
- Confidence scoring (0-100) with High / Medium / Low labels
- Direct correlation for any matched account
- Manager approval workflow for controlled correlation
- Bulk correlation (up to 100 accounts) and bulk approval (up to 50)
- Chunked scanning with progress bar and stop button for large applications
- Paged results table with items-per-page selector and numbered navigation
- KPI summary cards (Total / Matched / Unresolved / Service-Bot)
- Outcome bar and strategy breakdown
- Filter chips (All / Matched / Ambiguous / Unresolved / Service-Bot)
- Advanced filters (account, suggested identity, strategy, confidence, match reason)
- CSV export with formula-injection protection
- Clickable identity links (opens identity page in new tab)
- Service / admin / test account detection with configurable whole-token patterns
- Server-side score re-verification at correlation time (audit integrity)
- Native IIQ AuditEvent trail (no custom database tables)
- Structured approval and result email templates
- Defensive nav-icon snippet (try/catch, duplicate-injection guard)
- Bundled AngularJS (self-contained - works on all IIQ builds). NOTE: the file actually
  shipped in 1.0.0 and 2.0.0 was a HeroDevs NES v1.9.10 build, not the 1.8.0 stated here.
  Corrected in 2.0.1 - see that entry.
- Manual Angular bootstrap with readiness poller (no ng-app race)
- Pre-scan landing page with empty state
- Compact post-scan toolbar with scan-again and refresh
- Best-match-first result sorting
- Application dropdown auto-refresh after each scan

#### Security
- @RequiredRight on every REST endpoint (ViewOrphanCorrelator / CorrelateOrphanAccount)
- Parameterised Filter.* queries (no SQL/HQL injection)
- CSRF token configuration for IIQ's CsrfService
- Generic error messages to client; full detail server-side only
- CSV formula-injection guard
- No provisioning, no lifecycle events, no role assignment triggered

#### Portability
- No hardcoded hosts, ports, URLs, or accounts
- No custom database tables or DDL
- All URLs relative via SailPoint.CONTEXT_PATH
- Approval fallback routes to the requester, not a hardcoded admin
- Configurable attribute mapping for any connector type (AD, LDAP, JDBC, SCIM, etc.)
- Works on any IIQ-supported database
- Bundled AngularJS removes dependency on host IIQ providing it
- ASCII-only UI text (no encoding/charset issues)
- UTF-8 no-BOM text files
- Forward-slash zip entries (compatible with IIQ plugin loader)

#### Performance
- Application list via single grouped aggregate query (flat regardless of app count)
- Scan paged with configurable per-request cap (default 1000)
- Projection-IDs-first scan pattern (no decache against open cursors)
- Per-row ctx.decache() during scan
- Bulk correlate cap (100) with per-item decache
- StringMatch input capped at 256 chars before O(n*m) algorithms
- Whole-token pattern matching (no false positives from substring fragments)
