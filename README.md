# IdentityIQ account correlation assistant plugin

A SailPoint IdentityIQ plugin for uncorrelated (orphan) accounts. It lists them per application, suggests the closest matching identity, and lets an administrator link the account directly or send it for approval first.

Current version: v2.0.11. See the [release notes](RELEASE_NOTES.md) and the [changelog](CHANGELOG.md).

## Problem it solves

When IdentityIQ aggregates accounts from connected systems (Active Directory, ServiceNow, Azure AD, JDBC, LDAP, SCIM and others), it correlates most of them to an identity. The rest have no owner, so access reviews miss them and auditors flag them. Finding the owners by hand is slow and easy to get wrong.

## Key features

Finding matches:

- Orphan counts per application
- Suggested owner for each account, from employee ID, email, username, display name, first and last name, department, manager and company
- A score from 0 to 100 with a High, Medium or Low label
- Warnings for service, admin and test accounts, and for inactive identities
- Scans in batches with a progress bar, for applications with thousands of orphans
- Filters, paging, CSV export, and links to the identity page in IIQ

Linking accounts:

- Direct correlation for matches at or above the match threshold
- Approval by the line manager, the matched identity, or both (the identity confirms first, then the manager approves)
- If the manager is inactive, the approval goes to the manager's manager, then to a fallback workgroup (default `ServiceAccount-Approvers`, created on install), then to `spadmin`
- An approval is never sent to the person who requested it. A workgroup they belong to is skipped, and the request is refused if nobody else qualifies
- HTML emails with a link to the work item
- An IIQ audit event for every correlation, approval request, rejection and refusal

The plugin has no hardcoded hosts and no database tables of its own. It runs on IIQ 8.1 or later.

## Installation

1. Download `identityiq-account-correlation-assistant-plugin-2.0.11.zip` from the [`dist/`](dist/) folder
2. Log in to IdentityIQ as a System Administrator
3. Go to Gear icon > Plugins > New
4. Upload the zip file
5. Add approvers to the `ServiceAccount-Approvers` workgroup. It is imported empty. Choose people who will not send requests themselves, because the plugin skips the workgroup when the requester is in it
6. Assign the `OrphanCorrelatorAdmin` capability to operators who will use the tool. Give `OrphanCorrelatorThresholdOverride` only to those allowed to send below-threshold matches for approval
7. Hard refresh the browser (Ctrl+F5)
8. Click the correlation icon in the top navigation bar

See the [installation guide](docs/installation.md) for details and the [configuration guide](docs/configuration.md) for settings.

## Configuration

The settings are under Gear > Plugins > Orphan Account Correlator > Configure.

| Setting | Purpose |
|---|---|
| Account attribute candidate lists | Which account fields hold the email, login, name and so on. The defaults cover AD, LDAP, JDBC and SCIM |
| Identity employee-ID / department / company | Optional identity attributes to compare. The employee ID attribute must be searchable |
| Match threshold | Minimum score (default 70). Lower matches cannot be correlated directly, and can only be sent for approval with the override right and a reason |
| Ambiguity gap | How close two candidates may score before the match is flagged Ambiguous |
| Max accounts per scan | Most accounts one request may scan (default 1000) |
| Service / admin / test patterns | Words in an account name that mark it as a service, admin or test account |

## Matching logic and scoring

Each orphan account is compared with correlated identities. Only fields present on both sides count towards the score.

| Signal | Weight | Description |
|---|---|---|
| Employee ID | 30 | Exact match, ignoring leading zeros and separators |
| Email / UPN | 25 | Email or sign-in name match |
| Username | 20 | Login / sAMAccountName match |
| Display name | 15 | Full name, in any word order |
| First + last name | 5 | First and last name compared separately |
| Organisation | 5 | Manager, department and company |

These lower the score: a different employee ID (-40), a service account (-25), an admin account (-20), a test account (-15), and no strong identifier (-10). An inactive identity gets a warning badge and keeps its score.

Weak matches with little to compare stay 5 points below the match threshold. A match that rests on one kind of evidence, including a username alone, is capped at 94. Near-ties are flagged Ambiguous.

Names and logins are compared with Jaro-Winkler, Levenshtein and word overlap. About 70 English nicknames are recognised (Bob and Robert), and accented characters (ł, ø, ß, æ and others) are converted before comparison.

## Security

| Control | Detail |
|---|---|
| Access rights | `ViewOrphanCorrelator` to scan, `CorrelateOrphanAccount` to correlate and request approvals, `OverrideOrphanMatchThreshold` to request approval below the threshold. System Administrators have all three. |
| Audit trail | Every correlation, approval request, rejection and refusal writes an IIQ `AuditEvent`, visible in Audit Search. |
| Checked twice | The account, score, threshold and override are checked when approval is requested and again before the account is linked. |
| Verified score | The score is computed on the server. The score sent by the browser is not used for any decision. |
| CSRF protection | Every call carries IIQ's CSRF token. |
| Error handling | Unexpected errors return a generic message. The detail goes to the server log. |
| Injection protection | All queries use parameterised `Filter.*`. Line breaks and control characters are removed from logged values. |
| CSV formula guard | Exported values starting with `= + - @` are prefixed so that Excel does not run them. |
| No provisioning | Correlation changes who owns the account link in IIQ. It does not trigger lifecycle events, provision access or assign roles. |

## Tested on

| Component | Version |
|---|---|
| IdentityIQ | 8.5 (minimum supported: 8.1) |
| Java | 17 (compiled with `--release 8` for backward compatibility) |
| Database | SQL Server 2019. There are no custom tables, so other databases that IIQ supports should work |
| Application types tested | Active Directory, ServiceNow, Azure AD, JDBC (MockAPI), flat file |
| Browsers | Chrome, Edge, Firefox |

## Requirements

- SailPoint IdentityIQ 8.1 or later
- Plugin framework enabled (Gear > Global Settings > Plugins)
- A scheduled Identity Refresh task, which updates entitlements after correlation
- A scheduled Prune Identity Cubes task, which removes empty dummy identities

## Repository structure

```
/.github/                      CI workflows, CODEOWNERS and issue templates
/assets/images/                Images
/dist/                         Installable plugin zip
/docs/                         Installation and configuration guides
/src/manifest.xml              Plugin manifest
/src/build.xml                 Ant build script
/src/lib/OrphanCorrelator.jar  Compiled plugin
/src/src/                      Java source (REST endpoints, scoring, approval checks)
/src/import/install/           IIQ objects (workflow, rule, email templates, rights, workgroup).
                               The build copies all but the workgroup to import/upgrade/
/src/ui/                       AngularJS UI (page, controller, stylesheet, nav snippet)
/src/ui/js/lib/angular.min.js  AngularJS 1.8.3 (MIT)
/CHANGELOG.md                  Version history
/LICENSE.txt                   MIT License
/RELEASE_NOTES.md              Notes for the current release
/THIRD-PARTY-NOTICES           Licences of bundled libraries
```

## Building from source

```
cd src
ant -DIIQ_HOME=/path/to/identityiq/webapp package
```

This needs Apache Ant 1.9.8 or later and JDK 9 or later, because the build uses `--release 8`. The prerequisites are listed in `src/build.xml`.

## Support

This is a community-developed IdentityIQ plugin. It is not covered by SailPoint standard support. Raise issues and requests in the GitHub repository or on the CoLab discussion page.

## License

[MIT](LICENSE.txt)
