# Configuration guide

The settings are under Gear > Plugins > Orphan Account Correlator > Configure. A blank setting uses its default.

## Account attribute mapping

Each setting is a comma-separated list of account attributes. The first one with a value is used, so order matters. The defaults cover AD, LDAP, JDBC, SCIM and ServiceNow. Add any other names your applications use.

| Setting | Default | Maps to |
|---|---|---|
| Account Email Attributes | `email, mail, emailAddress, email_address, workEmail, userPrincipalName, upn` | Identity email |
| Account Login Attributes | `accountName, sAMAccountName, uid, userName, user_name, userid, login, user, cn` | Identity name (login) |
| Account First-Name Attributes | `firstname, firstName, first_name, givenName, givenname, fname` | Identity firstname |
| Account Last-Name Attributes | `lastname, lastName, last_name, sn, surname, familyName, lname` | Identity lastname |
| Account Display-Name Attributes | `displayName, displayname, fullName, fullname, full_name, cn, name` | Identity displayName |
| Account UPN Attributes | `userPrincipalName, upn, onPremisesUserPrincipalName` | Identity email (exact + local-part) |
| Account Employee-ID Attributes | `employeeID, employeeId, employeeNumber, employee_number, emp_no, staff_number, personnelNumber` | Identity employee-ID attribute (if configured below) |
| Account Department Attributes | `department, dept, departmentName` | Identity department attribute (if configured) |
| Account Company Attributes | `company, companyName, organisation, organization, org` | Identity company attribute (if configured) |
| Account Manager Attributes | `manager, managerName, manager_email, managerEmail` | Identity manager |

## Identity attributes (optional)

Names of identity attributes in your environment. If a setting is blank, that signal is left out and does not lower the score.

| Setting | Default | Notes |
|---|---|---|
| Identity Employee-ID Attribute | *(blank)* | The attribute that holds the employee number, for example `employeeId`. It must be a searchable extended attribute in ObjectConfig:Identity. Weight 30. |
| Identity Department Attribute | *(blank)* | Part of the organisation signal, weight 5. |
| Identity Company Attribute | *(blank)* | Part of the organisation signal, weight 5. |

## Scoring thresholds

| Setting | Default | Purpose |
|---|---|---|
| Match Threshold | 70 | Minimum server-verified score (0-100). Below it, direct correlation is refused, and an approval request needs the `OverrideOrphanMatchThreshold` right and a reason. Both are re-checked before the account is linked. |
| Ambiguity Gap | 8 | If the best candidate beats the runner-up by fewer than this many points (and clears the threshold), the result is flagged Ambiguous. |

## Scan limits

| Setting | Default | Purpose |
|---|---|---|
| Max Accounts Per Scan | 1000 | Most accounts one request may scan. The page loads a scan in batches of up to 500, so this does not limit the total. Lower it if requests time out. |
| Max Candidates Per Account | 25 | Most identities compared with each account. Raise it if many people have similar names. Lower it if scans are too slow. |

## Account-type detection patterns

Comma-separated words that mark an account as a service, privileged or test account. The login is split at `.`, `_`, `-`, `@` and similar characters, and only a whole part matches: `sa` matches `sa` and `sa-backup`, but not `sam`. Case is ignored.

| Setting | Default | Penalty | Purpose |
|---|---|---|---|
| Service-Account Name Patterns | `svc, sa, bot, service, system, slack, app, batch, robot, integration, api, daemon, noreply` | -25 | Service and bot accounts |
| Admin/Privileged Account Patterns | `admin, adm, priv, pua, pa, elevated, root, superuser, sudo` | -20 | Privileged accounts |
| Test-Account Name Patterns | `test, tst, qa, uat, demo, sample, dummy, training, sandbox` | -15 | Test and non-production accounts |

Clearing a field restores its default list. To turn a category off, enter a word that no account contains.

## Default application

| Setting | Default | Purpose |
|---|---|---|
| Default Application | *(blank)* | The application selected when the page opens. The user can pick another. |

## Scoring weights

The weights and penalties are fixed.

| Signal | Weight | Notes |
|---|---|---|
| Employee ID (exact match) | 30 | Only used when both the account and the identity have it. |
| Email / UPN | 25 | Exact email, UPN-to-email, or local-part match. |
| Username / login | 20 | Normalized login comparison. |
| Display name | 15 | In any word order, including "Last, First". |
| First + last name | 5 | Compared separately. |
| Organisation (manager/dept/company) | 5 | Only the fields both sides have. |

| Penalty | Value |
|---|---|
| Employee-ID conflict (different after leading zeros are ignored) | -40 |
| Service / bot pattern | -25 |
| Admin / privileged pattern | -20 |
| Test account pattern | -15 |
| No strong identifier available | -10 |

An inactive identity does not lower the score. The row gets a warning badge, because the account may belong to someone who has left.

Limits on the score:

- A match with no strong identifier and little to compare stays at least 5 points below the match threshold.
- A match that rests on one kind of evidence, such as email alone, is capped at 94.

Leading zeros in employee IDs are ignored (`00012345` equals `12345`). About 70 English nicknames are recognised (Bob and Robert, Bill and William). Accented and special letters (ł, ø, ß, æ and others) are converted to plain ones before comparison.

## Approval routing

Approval routing is not on the Configure page. The operator picks the approver for each request, and the fallback workgroup is set in the workflow.

| What | Where it's set | Notes |
|---|---|---|
| Approval target (manager / identity / both) | Chosen by the operator each time they send an account for approval | With "both", the identity confirms first and then the manager approves. |
| Manager levels (2) | Fixed in the plugin code | If the manager is inactive or is the requester, the approval goes to the manager's manager. |
| Fallback approver workgroup | `Workflow-OrphanCorrelationApproval` object, variable `orcFallbackApproverGroup` (default: `ServiceAccount-Approvers`) | Used when neither manager can approve. It is imported empty. Add members, or nobody will see these approvals or get an email. |

An approval is never sent to the person who requested it. A fallback workgroup they belong to is skipped in favour of `spadmin`, and the request is refused if nobody else qualifies, so choose workgroup members who do not send requests themselves. This is checked when the work item is created. The plugin does not check again if the approver forwards the work item to the requester, or if the requester joins the workgroup later. A plugin upgrade replaces the workflow, so re-apply a custom workgroup name afterwards.

To use another workgroup, open Debug > Workflow > Workflow-OrphanCorrelationApproval and set the `initializer` of the `orcFallbackApproverGroup` variable to its name.

## Confidence levels shown in the UI

| Level | Score range | Meaning |
|---|---|---|
| High | 80 to 100 | Strong evidence |
| Medium | 50 to 79 | Reasonable evidence. Review before linking |
| Low | Below 50 | Weak evidence. Below the default threshold |
