# Installation guide

## Prerequisites

| Requirement | Detail |
|---|---|
| IdentityIQ version | 8.1 or later (built and tested on 8.5) |
| Plugin framework | Must be enabled: Gear > Global Settings > Plugins |
| Installer account | System Administrator or equivalent with plugin-install rights |
| Database | Any database that IIQ supports. The plugin adds no tables |
| Browser | Any modern browser (Chrome, Edge, Firefox) |

## Before you install

- [ ] Confirm IIQ version is 8.1+
- [ ] Confirm the plugin framework is enabled
- [ ] Confirm you can log in as an administrator who can install plugins
- [ ] Optional: check that the object names are free (see below)

## Step-by-step installation

1. Download `identityiq-account-correlation-assistant-plugin-2.0.11.zip` from the [`dist/`](../dist/) folder
2. Log in to IdentityIQ as an administrator
3. Go to Gear icon (top right) > Plugins
4. Click New
5. Upload the zip file and confirm
6. IIQ imports the bundled objects automatically (rights, capability, workflow, email templates, supporting rule, and workgroup)
7. Assign the `OrphanCorrelatorAdmin` capability to operators (see Rights and capabilities below)
8. Required: add members to the `ServiceAccount-Approvers` workgroup (see below)
9. Hard refresh the browser (Ctrl+F5) so the new page loads
10. Click the correlation icon in the top navigation bar to verify

## Required: add members to the fallback workgroup

The plugin imports a workgroup named `ServiceAccount-Approvers` without any members.

An approval goes to the matched identity's manager, or to that manager's own
manager if the first one is inactive or is the requester. If neither can approve,
it goes to this workgroup. If the workgroup does not exist, or the requester is a
member of it, the approval goes to `spadmin`. If the requester is `spadmin` too, the
request is refused. For this reason, choose members who do not send requests
themselves, and leave `spadmin` out if that account sends them.

While the workgroup is empty, nobody sees those approvals and no email is sent.
Expect this path to be used: most directories have identities without a manager.

To add members:

1. Go to Setup > Groups > Workgroups
2. Open `ServiceAccount-Approvers`
3. Add the people who should review these requests
4. Save

To use a different workgroup, see Approval routing in the
[configuration guide](configuration.md).

## Rights and capabilities

| Object | Type | Grants |
|---|---|---|
| ViewOrphanCorrelator | Right | Open the page, list applications, run scans (read-only) |
| CorrelateOrphanAccount | Right | Correlate, one at a time or in bulk, and send for approval |
| OrphanCorrelatorAdmin | Capability | Both rights above. Assign to operators who may correlate |
| OverrideOrphanMatchThreshold | Right | Send a below-threshold match for approval, with a reason |
| OrphanCorrelatorThresholdOverride | Capability | The override right only. Assign to few people, in addition to OrphanCorrelatorAdmin |

For review-only staff, grant only `ViewOrphanCorrelator`. System Administrators have all rights.

## Check the installation

- [ ] The correlation nav icon appears in the top bar for users with access
- [ ] Opening the plugin shows the header, the Scan Application card, and an empty-state panel
- [ ] The application dropdown lists applications that have orphan accounts, with counts
- [ ] Running a scan returns results
- [ ] Sending one item for approval creates a work item for the approver
- [ ] Audit Search (Search > Advanced Analytics > Audit Search) shows the action `OrphanCorrelate` after a correlation

## Object names (optional check)

The import overwrites objects with the same name. Before importing into production, check that these are free:

- Rights: `ViewOrphanCorrelator`, `CorrelateOrphanAccount`, `OverrideOrphanMatchThreshold`
- Capabilities: `OrphanCorrelatorAdmin`, `OrphanCorrelatorThresholdOverride`
- Workflow: `Workflow-OrphanCorrelationApproval`
- Rule: `Rule-OrphanAccountSummary`
- Email templates: `Orphan Correlation Approval Request`, `Orphan Correlation Result`
- Workgroup: `ServiceAccount-Approvers`

## Scheduled tasks

These tasks should run on a schedule:

| Task | Why |
|---|---|
| Identity Refresh, for example nightly | The account is linked at once, but its entitlements appear in certifications, risk and entitlement search only after the next refresh. |
| Prune Identity Cubes, for example daily | Removes empty placeholder identities that could not be deleted at once because another record still referred to them. |

## Upgrade

Before upgrading to 2.0.11, approve or reject any pending orphan account approvals,
because they keep the old workflow. Also note any changes you made to the plugin's
workflow or email templates, because the upgrade overwrites them.

1. Upload the newer zip over the existing plugin: Gear > Plugins > select plugin > Update
2. Hard refresh the browser (Ctrl+F5)
3. Go through Check the installation again

If you upgrade with `plugin upgrade` in the IdentityIQ console instead, restart the
application server afterwards. It can otherwise keep running the old server code.

Plugin settings are kept. The workflow, email templates and rights are replaced.

## Links and aggregation

The plugin marks every account it links as manually correlated, so later aggregations leave the link alone, even if the application's correlation rule would pick someone else. To correct a wrong link, use Move Account on the identity's Application Accounts page.

Versions before 2.0.11 did not set this mark. An account they linked can become an orphan again after an aggregation. If one shows up in a scan, link it again.

## Uninstall

Uninstalling removes the plugin page, REST service, and nav icon. Imported objects (rights, capability, workflow, templates, rule, and workgroup) remain in IIQ and can be deleted by hand. Accounts that were already linked stay linked.

## Troubleshooting

| Symptom | Likely cause | Fix |
|---|---|---|
| Failed to load applications | User lacks ViewOrphanCorrelator, or stale session | Assign the right; hard refresh (Ctrl+F5); re-login |
| Unable to process manifest file | Zip rebuilt with a tool that added a BOM or backslash paths | Use the supplied zip from the `dist/` folder |
| Plugin page shows System Exception | Browser served stale cached assets after upgrade | Hard refresh (Ctrl+F5) |
| Dropdown empty | No application has orphans, or plugin framework disabled | Confirm orphans exist (run the Uncorrelated Accounts report); confirm plugin framework enabled |
| No approval email received | The approver or requester has no email address in IIQ, or mail is not configured | Set the email address on that identity; verify IIQ notification settings |
| Raw {{ }} bindings visible | AngularJS not bootstrapped (stale cache) | Hard refresh (Ctrl+F5); clear site cache if needed |
