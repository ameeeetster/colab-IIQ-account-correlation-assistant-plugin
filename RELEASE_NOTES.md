# Release Notes - v2.0.2

**IdentityIQ Account Correlation Assistant Plugin**
Security review remediation and workflow fixes | August 2026

---

## What is this plugin?

A SailPoint IdentityIQ plugin that helps administrators find and resolve uncorrelated (orphan) accounts. It scans any non-authoritative application, suggests the most likely identity owner using weighted fuzzy matching, and lets the operator either correlate directly or route the decision for approval - with a full audit trail.

---

## About this release

v2.0.2 is a stability and security release. It combines:

- **v2.0.1** - Remediation of all 11 items from the SailPoint Compass security review of v2.0.0
- **v2.0.2** - Runtime bugs found while re-verifying the v2.0.1 fixes end-to-end on a live IIQ 8.5 instance, plus a pre-publish code review pass across the Java, AngularJS UI, and workflow XML

No functional changes to matching or approval routing beyond the fixes listed below.

---

## Security fixes (v2.0.1)

### AngularJS licensing corrected
The `angular.min.js` file shipped in releases 1.0.0 and 2.0.0 was a HeroDevs NES v1.9.10 build (commercial, post-EOL support, **not redistributable** in a public release) while documentation described it as plain AngularJS 1.8.0. It has been replaced with the genuine stock AngularJS v1.8.3 (MIT) build from `ajax.googleapis.com`. Full license text is now in `THIRD-PARTY-NOTICES`.

### Match threshold enforced server-side
`POST /orphan/correlate` and `/orphan/correlate-bulk` previously accepted any score; only the UI applied the `matchThreshold` setting, so a hand-crafted request could correlate an account at any confidence. The server now recomputes the score and refuses below threshold. **Fails closed** if the score cannot be verified.

### Approval owner reported correctly
When the matched identity had no resolvable manager, the UI previously stated the requester owned the approval. The work item actually goes to the `ServiceAccount-Approvers` workgroup, or to `spadmin` if the workgroup is absent. The REST layer now mirrors the workflow's own owner resolution (2-level manager walk, skipping inactive managers and the requester) and returns the true owner. The UI shows an explicit warning when an approval escalates rather than reaching a manager.

### Duplicate-approval check no longer misfires on wildcard characters
Account names containing `_` or `%` (SQL LIKE wildcards, not escaped by `Filter.MatchMode`) could match unrelated accounts and produce a false "approval already pending" error. The account name is no longer interpolated into the LIKE pattern; the exact match is performed in Java, which is correct on every supported database.

### Logging hardened against log-forging
Approval work items are no longer logged before request validation. All request-supplied values written to the log are stripped of control characters and length-bounded.

### Email template escaping (investigated, no change required)
The review flagged approver comments being potentially unescaped in the HTML result email. Investigated against the IIQ 8.5 System Configuration guide and confirmed empirically (raw email source): IIQ already strips/neutralizes HTML in template variables automatically - an injected `<a href>` never reaches the recipient as a live link. A guard comment was added to the email template file recording the two conditions that keep the automatic protection working (body must open with `<html>`, legacy `$(...)` syntax must never be introduced) so a future maintainer doesn't inadvertently break it.

---

## Workflow and code fixes (v2.0.2)

Found and fixed during runtime verification of the v2.0.1 security fixes on a live IIQ 8.5 instance, plus a pre-publish code review pass.

### Approvers can now add comments
The Manager Approval and Identity Confirmation steps' custom Forms placed every field inside a `type="datatable"` section, which IIQ renders read-only regardless of any other setting. The workflow's comment-capture logic was fully wired up but had nothing to capture. Added a real editable comment field to both Forms and updated both Approval steps' `send` lists so submitted comments flow back into the workflow case.

### Correlation step no longer silently crashes on cleanup constraint violations
A local variable (`dummy`, the empty placeholder identity left behind after correlation) was declared inside a nested `if` block, then referenced in an unrelated `catch` block below where it was out of scope. Whenever the placeholder cleanup hit a database constraint violation, BeanShell threw an uncaught "Undefined argument" error that killed the entire step with no further logging. Fixed by declaring the variable at the correct scope.

### Score and explanation now come from the same match
The approval-request email's "Score" badge used the server-recomputed value (correct per the v2.0.1 threshold fix); the "Why" explanation text next to it was built from the raw client-supplied text and could describe an entirely different, stale score. Both now come from the same recomputed match.

### Identity Confirmation path guarded against unresolvable identities
Same class of gap as the v2.0.1 approval-owner fix: if the matched identity somehow failed to resolve, the workflow still routed to Identity Confirmation, whose owner script has no null-guard of its own. Added a resolved-guard variable that falls back to Manager Approval instead. No-op in normal use since the REST layer already validates the identity before launch - defense in depth for any other caller of this workflow.

### Java robustness improvements
- Two log statements in `correlateOne()` and `scan()` that logged raw client input instead of the sanitizing `forLog()` wrapper used everywhere else - completed (incomplete v2.0.1 log-forging fix).
- Unhandled null-pointer on missing POST body on the two single-item REST endpoints (bulk endpoints already guarded this) - fixed.
- Null element in a bulk request would abort the whole batch instead of being reported as one failed item - fixed.
- ~105 lines of fully duplicated, never-called scoring logic (`runFuzzyMatch()`) removed.
- One inconsistently-unwrapped `decache()` call fixed for consistency.

### Build and packaging
- Both email templates' `<Body>` had a leading blank line before `<html>` - harmless in practice but contradicted the file's own documented HTML-detection rule. Fixed.
- `build.xml` hardcoded the compiled jar's manifest version to `1.0` regardless of the plugin's actual version. Now reads from a property that stays in sync with the plugin version.

---

## Features (unchanged from v2.0.0)

### 3-way approval routing
Approvals can be sent to the matched identity's **manager**, to the **matched identity themselves** (self-confirmation), or to **both** in sequence. Self-approval blocked - admin cannot route identity-path approval to themselves.

### Manager chain walk for inactive managers
If the resolved manager is inactive (a leaver whose account hasn't been deprovisioned), the workflow escalates up to 2 levels to the grandmanager. If no active manager is found, falls back to the `ServiceAccount-Approvers` workgroup, then to `spadmin`.

### Scoring engine
Six weighted signals (employee ID, email/UPN, username, display name, first/last name, organisation) with penalties for service/admin/test accounts and no-strong-identifier matches. Inactive-identity status shown as a warning badge instead of a score penalty. Employee ID padding tolerance, nickname canonicalisation (~70 common English pairs), diacritics stripping.

### Performance at scale
Batched candidate queries (`Filter.in()` chunks of 50) pre-load candidates for all orphans at once. Cached filter results in the UI. Configurable per-request scan cap (default 1000).

### Email templates
HTML table-based, styled inline for cross-client compatibility. Colour-coded confidence badges, "Review & Approve" / "Review & Decline" deep-link buttons that open the work item (login still required - no unauthenticated action links).

---

## Tested on

| Component | Version |
|---|---|
| IdentityIQ | 8.5 (minimum supported: 8.1) |
| Java | 17 (compiled with `--release 8` for backward compatibility) |
| Database | SQL Server 2019 (no custom tables - works on any IIQ-supported database) |
| Application types tested | Active Directory, ServiceNow, Azure AD, JDBC (MockAPI), flat file |
| Browsers | Chrome, Edge, Firefox |

---

## Installation

1. Download `identityiq-account-correlation-assistant-plugin-2.0.2.zip` from the `dist/` folder
2. In IdentityIQ: **Gear > Plugins > New** (or **Update**, if upgrading from v1.0.0 or v2.0.0) > upload the zip
3. Assign the `OrphanCorrelatorAdmin` capability to operators
4. **Required:** Add at least one member to the `ServiceAccount-Approvers` workgroup (created automatically on install). This is the fallback approver when no manager can be resolved - an empty workgroup means those approvals sit unowned with no email notification.
5. Hard refresh the browser (Ctrl+F5)

See `docs/installation.md` for detailed steps and troubleshooting.

## Configuration

All settings are on the plugin Configure page (Gear > Plugins > Orphan Account Correlator > Configure). No code changes needed per environment.

See `docs/configuration.md` for the full settings reference.

---

## Prerequisites

- SailPoint IdentityIQ 8.1 or later with the plugin framework enabled
- A scheduled **Identity Refresh** task (for entitlement roll-up after correlation)
- A scheduled **Prune Identity Cubes** task (for cleaning up empty placeholder identities)

---

## Upgrading from v2.0.0 or v1.0.0

1. In IdentityIQ: **Gear > Plugins > select Orphan Account Correlator > Update** and upload the v2.0.2 zip
2. Hard refresh the browser (Ctrl+F5)
3. Saved configuration settings are preserved across upgrades

No manual object cleanup required. If you had a v2.0.0 fallback approver workgroup with populated members, those stay in place.

---

## Known limitations

- Scanning runs synchronously in the browser session - the user must keep the tab open until the scan completes (a progress bar and stop button are provided). A background-scan task is designed but deferred to a future release.
- AngularJS 1.8.3 is end-of-life (Google discontinued open-source support in January 2022). Risk is constrained by deployment context - the plugin page is served only inside an authenticated IdentityIQ session, gated on the `ViewOrphanCorrelator` right, and binds only to values returned by the plugin's own REST endpoints. See `THIRD-PARTY-NOTICES` for the full deployment risk discussion.
- Approval emails link to the work item for the decision; a fully one-click approve/decline directly from the email is planned for a future release (see CHANGELOG "Planned - 2.1.0").
- Work items currently have no automatic expiration - an unactioned approval remains open until manually resolved.

---

## Support

This is a community-developed IdentityIQ plugin. It is **not** covered under SailPoint standard support. Issues and enhancement requests should be raised through the GitHub repository.

---

## License

[MIT](LICENSE.txt)
