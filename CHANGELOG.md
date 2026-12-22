# Changelog

All notable changes to the IdentityIQ Account Correlation Assistant Plugin.

## [2.0.11] - Approval path security fixes

Fixes from the second SailPoint security review. Versions 2.0.3 to 2.0.10 were lab
builds and were not released.

### Before you upgrade
- Approve or reject pending approvals first. An approval already waiting
  keeps the copy of the workflow it was launched with, so it completes under the
  old rules.
- The upgrade re-imports the workflow, email templates and rights. Changes you
  made to them are overwritten, including a custom `orcFallbackApproverGroup`.
- The approver workgroup is now skipped when the requester is a member of it. Those
  requests go to `spadmin`, or are refused if `spadmin` sent them. Keep the people who
  send requests out of the workgroup.

### Security
- The match threshold now applies to approval requests as well as direct
  correlation. A below-threshold request needs the new
  `OverrideOrphanMatchThreshold` right (capability
  `OrphanCorrelatorThresholdOverride`, not included in
  `OrphanCorrelatorAdmin`) and a reason. The reason is audited and shown to the
  manager. The workflow re-checks score, right and reason immediately before
  linking.
- Approval requests are refused if the account does not exist, is on an
  authoritative application, or already belongs to a correlated identity. Direct
  correlation already had these checks. The workflow repeats them before linking.
- A request is refused when the score cannot be verified. The score, explanation and
  strategy shown to approvers are computed on the server. The client's values are
  no longer used.
- Approvals are no longer sent to the requester. The fallback workgroup is skipped
  if the requester belongs to it, and `spadmin` is skipped if they are the
  requester. If nobody else qualifies, the request is refused. The identity check
  ignores case.
- `scan()` logs after validating the application, and the workflow checks before it
  logs. Control characters and Unicode line separators are removed from logged
  account names, including the ones in error messages and the matching engine.
- A long comment could stop an audit record from being saved, because the database
  rejects text over 450 characters. Long text is now shortened, and the full note
  is stored with the event.
- The server-verified score is audited before the workflow is launched.

### Fixed
- Upgrades did not deliver workflow, email template or rights changes. IdentityIQ
  imports only `import/upgrade/` when upgrading a plugin, and the package had no
  such folder, so anyone who upgraded to 2.0.1 or 2.0.2 kept their old workflow. The
  build now fills that folder.
- The scoring engine is now its own class (`MatchEngine`), so the workflow can
  re-score a match where there is no web server (`iiq console`, a task server).
- Identity confirmation never linked an account. Choosing "Yes, this is my account"
  rejected the request (approval targets `identity` and `both`, also in 2.0.2), and a
  real "No" was audited as expired.
- Browsers could keep the old page script after an upgrade. Its address now changes
  with the version.
- An aggregation could undo a link, because the plugin did not mark the account as
  manually correlated. It now does, for direct links and approved requests.
  Accounts linked by earlier versions are not changed.
- "Account details" was always blank for the approver. It now shows the account's
  status, last login and access, up to 50 items instead of 6. The work item
  description no longer repeats them, because it holds only 1024 characters.
- The confirmation box said an email had been sent even if the approver had no email
  address. It now names anyone who cannot be emailed.
- After an identity-only request, the confirmation banner named the manager.
- The documentation said that clearing a pattern setting turns it off. Clearing it
  restores the default list.

### Changed
- Reworded the emails, page text, code comments and documentation.

## [2.0.2] - Approval workflow fixes

Found while testing 2.0.1 on a live IIQ instance.

### Fixed
- Approvers could not add a comment. The form fields were in a `type="datatable"`
  section, which IIQ always renders read-only. Both approval forms now have an
  editable comment field, and its variable is in the step's `send` list, without
  which the submitted text is dropped.
- Correlation could stop without logging anything. When the database refused to
  delete the empty placeholder identity, the error handler used a variable
  (`dummy`) that was out of scope, and BeanShell ended the step.
- The result email could say that correlation had failed when it had succeeded. The
  scoping error above is the likely cause. The workflow also sets the variable
  through `WorkflowContext.setVariable()`, which later steps need to see it.
- The approval email could show two different scores. The score and the explanation
  now come from the same calculation on the server.
- If the matched identity could not be found, the workflow still went to Identity
  Confirmation, where a missing owner means automatic approval. It now goes to
  Manager Approval. The REST endpoint already checked for this.
- Two log statements still wrote unsanitized client input.
- A missing request body on the two single-item endpoints caused a null pointer
  error, and an empty item in a bulk request stopped the whole batch.
- Removed about 105 lines of unused scoring code.
- Both email bodies had a blank line before `<html>`.
- `build.xml` always wrote version `1.0` into the jar.

## [Planned - 2.1.0]

### Approve or decline from the email
The email buttons open the work item, and the decision is made there. The plan is
for each button to open a confirmation page behind the IIQ login, which completes
the work item through a new REST endpoint.

- The decision applies when the user clicks Confirm, never when the page loads,
  because mail scanners and link previews open links.
- The endpoint checks that the user owns the work item, directly or through a
  workgroup.
- The page says so if the item is already completed, expired or owned by someone
  else.
- The supported 8.5 API for completing a work item still has to be confirmed.

## [2.0.1] - Security review remediation

Addresses findings from the SailPoint security review of the published plugin.
No functional changes to matching or approval routing beyond the fixes listed.

### Security
- Replaced the bundled AngularJS. Releases 1.0.0 and 2.0.0 shipped a file whose banner
  read `AngularJS NES v1.9.10 / (c) 2023 HeroDevs, Inc.` under the HeroDevs NES licence,
  while the docs claimed plain AngularJS 1.8.0. NES is a commercial post-EOL support build
  and is not redistributable in a public release. It is now the standard AngularJS 1.8.3 (MIT).
  Licence text added in `THIRD-PARTY-NOTICES`.
- The match threshold is now enforced on the server. `POST /orphan/correlate` and
  `/orphan/correlate-bulk` previously accepted any score; only the UI applied
  `matchThreshold`, so a hand-crafted request could correlate an account at any confidence.
  The server now recomputes the score and refuses below the threshold, and fails closed if
  the score cannot be verified.
- Approval requests are no longer logged before they are validated, and all
  request-supplied values written to the log are stripped of control characters and
  length-bounded (log-forging / log-flooding).

### Fixed
- The approval owner was reported incorrectly. When the matched identity had no resolvable
  manager, the UI stated the requester owned the approval. The work item actually goes to
  the `ServiceAccount-Approvers` workgroup, or to `spadmin` if that workgroup is absent.
  The REST layer now mirrors the workflow's own owner resolution (2-level manager walk,
  skipping inactive managers and the requester) and returns the true owner, and the UI
  shows an explicit warning when an approval escalates rather than reaching a manager.
- The duplicate approval check no longer misfires on account names containing `_` or `%`.
  These are SQL `LIKE` wildcards and `Filter.MatchMode` does not escape wildcards inside
  the value, so e.g. `svc_backup` also matched `svcXbackup` and produced a false
  "approval already pending". The account name is no longer interpolated into the `LIKE`
  pattern; the exact match is performed in Java instead, which is correct on every
  supported database.

### Documentation
- Installation guide referenced the 1.0.0 zip and a `/dist/` folder that does not exist;
  both now point at the Releases page.
- Added the required post-install step to populate the `ServiceAccount-Approvers`
  workgroup, which is imported empty.
- README linked to `docs/01_Deployment_Guide.docx`, which is not in the repository; it now
  links to `docs/installation.md` and `docs/configuration.md`.
- Corrected the AngularJS version and licence throughout.

### Notes
- Email templates were reviewed for HTML injection in approver comments and left unchanged:
  IdentityIQ already HTML-escapes all variables passed into an HTML email template (IIQ 8.5
  System Configuration guide, "IdentityIQ Email Templates > HTML Escaping"). A guard comment
  was added to the template file recording the two conditions that keep that protection
  working: the body must open with `<html>`, and the legacy `$(...)` syntax must never be
  introduced.

## [2.0.0] - 2026-07-03

### 3-way approval routing
- Approval target selector: route to the manager, the identity (the matched person confirms ownership), or both (identity confirms first, then manager approves)
- Self-approval blocked: admin cannot send identity-path approval to themselves
- Sequential two-step approval for "both" mode with comment carry-forward

### Manager chain walk (inactive/leaver handling)
- If the resolved manager is inactive (`identity.isInactive()`), the workflow walks up to 2 levels to the grandmanager
- Requester-exclusion at each level prevents self-approval loops
- Falls back to configurable workgroup (`orcFallbackApproverGroup`, default `ServiceAccount-Approvers`), then `spadmin`
- `Workgroup-ServiceAccountApprovers.xml` auto-imported on plugin install

### Scoring engine improvements
- Removed the inactive identity penalty (-30), which was hiding valid matches. Inactive identities now get a warning badge (`fa-user-times`)
- Employee IDs that differ only in leading zeros score +25 instead of the -40 conflict penalty
- About 70 common English nicknames are recognised (Bob and Robert, Bill and William) via `StringMatch.canonicalFirstName()`
- ł, ø, ß, æ, đ, þ, œ and their uppercase forms are converted to plain letters
- When the local part of the email equals the login, the username is not counted twice
- A match based on a single signal type is capped at 94
- Weak matches are capped at `matchThreshold - 5` instead of a fixed 79

### Batched candidate queries (performance)
- The scan collects all keys, loads candidates with bulk `Filter.in()` queries (chunks of 50) into a shared pool, then scores each orphan against the pool
- Pool cap: `Math.max(200, orphanCount * 2)` to bound memory
- `Filter.ignoreCase(Filter.in())` with try/catch fallback (unverified on all IIQ versions)
- Cached `filteredResults()` in the UI, which replaces 6+ redundant `.filter()` calls
- Single-pass `recomputeCounts()` replaces 4 separate filter passes

### Email templates
- Both templates rewritten as HTML table-based layout with inline styles (email-client safe)
- Approval email: coloured confidence badge (green ≥80, amber 50-79, red <50), "Review & Approve" / "Review & Decline" deep-link buttons using `$spTools.formatURL`
- Result email: green/red outcome banner, summary table
- Bodies wrapped in `<html><body>`, because IIQ treats a body as HTML only if it starts with `<html>`

### Bug fixes
- Hibernate session conflict on workflow launch: removed `context.decache()` calls on objects the Workflower re-loads as approval owners
- The manager variable was lost between steps. The owner script now finds the manager from the matched identity
- Emails showed raw HTML. Fixed by the `<html><body>` change above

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
- Bundled AngularJS. The file in 1.0.0 and 2.0.0 was a HeroDevs NES v1.9.10 build, not
  the 1.8.0 stated at the time. Replaced in 2.0.1.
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
