# Release notes for v2.0.11

December 2026. Replaces v2.0.2. Versions 2.0.3 to 2.0.10 were lab builds and were not released.

This release addresses the five findings from the second SailPoint security review. It also fixes several bugs found while testing those changes, including one that let an aggregation undo a link. The [changelog](CHANGELOG.md) has the full list.

## Before you upgrade

- Approve or reject pending orphan account approvals. An approval that is already waiting keeps the old workflow.
- Note any changes you made to the plugin's workflow, email templates or rights. The upgrade overwrites them, including a custom `orcFallbackApproverGroup`.
- Check who is in the `ServiceAccount-Approvers` workgroup. The plugin now skips it when the requester is a member, so choose people who do not send requests themselves.

## Security review findings

### 1. Log injection

`scan()` logs only after it has validated the application, and the workflow checks its input before logging it. Control characters and Unicode line separators are removed from logged request values.

### 2. Match threshold on the approval path

An approval request below `matchThreshold` is refused unless the requester has the new `OverrideOrphanMatchThreshold` right and gives a reason. The reason is audited and shown to the manager. The right has its own capability, `OrphanCorrelatorThresholdOverride`, and is not part of `OrphanCorrelatorAdmin`. The workflow checks the score, right and reason again just before it links the account.

### 3. Orphan checks on the approval path

An approval request is refused if the account does not exist, is on an authoritative application, or already belongs to a correlated identity. Single and bulk requests use the same checks, and the workflow repeats them before linking. The verified score and its explanation are audited before the workflow starts.

### 4. Unverified scores

A request is refused if the server cannot compute the score. The scores and explanations in work items and emails are all computed on the server.

### 5. Self-approval

The plugin never sends an approval to the person who requested it. It skips a manager who is the requester, a workgroup the requester belongs to, and `spadmin` if that account sent the request. If nobody else qualifies, the request is refused and the message says why.

## Other fixes

- The plugin did not mark linked accounts as manually correlated, so the next aggregation could make them orphans again or move them to someone else. It now sets that mark on direct links and approved requests. Accounts linked by earlier versions are not changed. If one shows up in a scan, link it again.
- Upgrades did not deliver changes to the workflow, email templates or rights, because the package had no `import/upgrade/` folder.
- Choosing "Yes, this is my account" rejected the request instead of linking the account.
- "Account details" was always blank for the approver.
- The page said an email had been sent even when the approver had no email address. It now names anyone who cannot be emailed.
- A comment longer than 450 characters could stop the audit record from being saved.

## Testing

Tested on IdentityIQ 8.5 with Java 17, Tomcat 9 and SQL Server 2019. The lab tests covered refusals, overrides, all three approval targets, rejection, audit records, and a direct and an approved link after an aggregation. The code is compiled for Java 8. IdentityIQ 8.1 to 8.4 have not been tested.

## Known limitations

- A scan stops if the user closes the browser tab.
- The self-approval check runs when the work item is created. The plugin does not check again if the approver forwards the work item to the requester, or if the requester joins the workgroup later.
- Approvals do not expire. A request stays open until someone decides it.
- Aggregation never moves an account that the plugin has linked. To correct a wrong link, use Move Account on the identity's Application Accounts page.
- AngularJS 1.8.3 no longer receives open-source updates. `THIRD-PARTY-NOTICES` describes the risk in this plugin.

See the [installation guide](docs/installation.md) to install or upgrade, and the [configuration guide](docs/configuration.md) for settings.
