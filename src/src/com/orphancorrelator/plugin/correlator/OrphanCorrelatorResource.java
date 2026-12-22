package com.orphancorrelator.plugin.correlator;

import com.orphancorrelator.plugin.workflow.ApprovalGuard;
import sailpoint.object.*;
import sailpoint.api.ObjectUtil;
import sailpoint.api.SailPointContext;
import sailpoint.api.Workflower;
import sailpoint.rest.plugin.BasePluginResource;
import sailpoint.rest.plugin.RequiredRight;
import sailpoint.tools.GeneralException;
import sailpoint.tools.Util;

import javax.ws.rs.*;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import org.apache.log4j.Logger;

import java.util.*;

import static com.orphancorrelator.plugin.correlator.MatchEngine.*;

/**
 * REST endpoints for the Orphan Account Correlator page.
 *
 *   GET  /orphan/permissions            what the current user may do
 *   GET  /orphan/applications           applications with orphans, and how many
 *   GET  /orphan/scan                   suggest an identity for each orphan
 *   POST /orphan/correlate              link one account to an identity
 *   POST /orphan/correlate-bulk         the same for up to 100 accounts
 *   POST /orphan/request-approval       ask for approval before linking
 *   POST /orphan/request-approval-bulk  the same for up to 50 accounts
 *
 * An orphan is a Link whose owner has correlated=false: a placeholder ("dummy")
 * identity that IIQ created during aggregation. Correlating re-points the Link
 * to a real identity and deletes the dummy if nothing else refers to it.
 * Authoritative applications are never scanned.
 */
@Path("orphan")
public class OrphanCorrelatorResource extends BasePluginResource {

    private static final Logger log = Logger.getLogger("com.orphancorrelator.plugin.correlator.OrphanCorrelatorResource");

    private static final String SETTING_APP    = "applicationName";

    // Approval case names start with this. Used to launch, to block duplicates and
    // to show accounts that are already waiting for approval.
    private static final String CASE_PREFIX    = "Orphan Correlation Approval: ";

    // Used only if the workflow variable orcFallbackApproverGroup has no value.
    // Same name as in Workgroup-ServiceAccountApprovers.xml.
    private static final String FALLBACK_APPROVER_GROUP = "ServiceAccount-Approvers";

    /** Scoring lives in MatchEngine so that the workflow can use it too. */
    private final MatchEngine engine = new MatchEngine(new MatchEngine.Settings() {
        public String get(String key) {
            return getSettingString(key);
        }
    });

    @Override
    public String getPluginName() {
        return PLUGIN_NAME;
    }

    // =========================================================================
    // GET /orphan/permissions
    // Lets the UI hide actions the user may not perform. The endpoints enforce the
    // rights themselves. A SystemAdministrator passes without holding the right,
    // as with @RequiredRight.
    // =========================================================================
    @GET
    @Path("permissions")
    @Produces(MediaType.APPLICATION_JSON)
    @RequiredRight("ViewOrphanCorrelator")
    public Response permissions() {
        boolean canCorrelate = false;
        boolean canOverride  = false;
        try {
            if (Capability.hasSystemAdministrator(getLoggedInUserCapabilities())) {
                canCorrelate = true;
                canOverride  = true;
            } else {
                Collection<String> rights = getLoggedInUserRights();
                canCorrelate = (rights != null) && rights.contains("CorrelateOrphanAccount");
                canOverride  = (rights != null) && rights.contains(ApprovalGuard.OVERRIDE_RIGHT);
            }
        } catch (Exception ex) {
            log.warn("OrphanCorrelatorResource: permissions() check failed; defaulting canCorrelate=false. "
                    + forLog(ex.getMessage()));
        }
        Map<String, Object> m = new HashMap<String, Object>();
        m.put("canCorrelate", Boolean.valueOf(canCorrelate));
        m.put("canOverrideThreshold", Boolean.valueOf(canOverride));
        return Response.ok(m).build();
    }

    // =========================================================================
    // GET /orphan/applications
    // Non-authoritative applications that have orphans, with the number of orphans.
    // =========================================================================
    @GET
    @Path("applications")
    @Produces(MediaType.APPLICATION_JSON)
    @RequiredRight("ViewOrphanCorrelator")
    public Response listApplications() {

        log.info("OrphanCorrelatorResource: listApplications() called");

        try {
            SailPointContext ctx = getContext();

            // One grouped query for all applications. A count per application would
            // mean one round trip each on every page load. Applications without
            // orphans do not come back, so the dropdown leaves them out.
            QueryOptions qo = new QueryOptions();
            qo.addFilter(Filter.notnull("identity"));
            qo.addFilter(Filter.eq("identity.correlated", new Boolean(false)));
            qo.addFilter(Filter.eq("application.authoritative", new Boolean(false)));
            qo.addGroupBy("application.name");
            qo.addOrdering("application.name", true);

            List<String> cols = new ArrayList<String>();
            cols.add("application.name");
            cols.add("count(*)");

            List<Map<String, Object>> apps = new ArrayList<Map<String, Object>>();
            String defaultApp = getSettingString(SETTING_APP);

            Iterator<Object[]> it = ctx.search(Link.class, qo, cols);
            try {
                while (it != null && it.hasNext()) {
                    Object[] row = it.next();
                    String name = (String) row[0];
                    int orphanCount = Util.otoi(row[1]);   // Long or BigInteger
                    if (Util.isNullOrEmpty(name) || orphanCount <= 0) { continue; }

                    Map<String, Object> entry = new HashMap<String, Object>();
                    entry.put("name",        name);
                    entry.put("orphanCount", Integer.valueOf(orphanCount));
                    entry.put("isDefault",   name.equals(defaultApp));
                    apps.add(entry);
                }
            } finally {
                Util.flushIterator(it);
            }

            log.info("OrphanCorrelatorResource: listApplications() returning "
                     + apps.size() + " application(s) with orphans (single grouped query).");
            return Response.ok(apps).build();

        } catch (Exception ex) {
            log.error("OrphanCorrelatorResource: listApplications() error.", ex);
            return internalError("listApplications");
        }
    }

    // =========================================================================
    // GET /orphan/scan?application=<appName>
    // Finds links owned by dummies and scores real identities against each.
    // =========================================================================
    @GET
    @Path("scan")
    @Produces(MediaType.APPLICATION_JSON)
    @RequiredRight("ViewOrphanCorrelator")
    public Response scan(@QueryParam("application") String applicationParam,
                         @QueryParam("offset") Integer offsetParam,
                         @QueryParam("limit")  Integer limitParam) {

        List<MatchResult> results = new ArrayList<MatchResult>();

        try {
            SailPointContext ctx = getContext();

            String appName = applicationParam;
            if (Util.isNullOrEmpty(appName)) {
                appName = getSettingString(SETTING_APP);
            }
            if (Util.isNullOrEmpty(appName)) {
                return Response.status(Response.Status.BAD_REQUEST)
                        .entity("{\"error\":\"No application specified.\"}")
                        .type(MediaType.APPLICATION_JSON)
                        .build();
            }

            Application app = ctx.getObjectByName(Application.class, appName);
            if (app == null) {
                log.error("OrphanCorrelatorResource: Application [" + forLog(appName) + "] not found.");
                return jsonError(Response.Status.NOT_FOUND, "Application not found: " + appName);
            }
            if (app.isAuthoritative()) {
                log.warn("OrphanCorrelatorResource: refusing to scan authoritative application [" + forLog(appName) + "]");
                return jsonError(Response.Status.BAD_REQUEST,
                        "Cannot scan authoritative application [" + appName + "]. "
                        + "Authoritative apps drive identity creation and must not be re-correlated.");
            }

            log.info("OrphanCorrelatorResource: scan() called for application=[" + forLog(app.getName())
                     + "] offset=[" + offsetParam + "] limit=[" + limitParam + "]");

            // A scan runs several queries per orphan inside the request, so one
            // request for a large application could time out and hold a Tomcat
            // thread. The UI asks for one page at a time, and maxScanResults caps
            // what any single request may ask for.
            int batchCap = engine.settingInt(SETTING_MAX_SCAN, 1000);
            if (batchCap < 1) { batchCap = 1; }

            int offset = (offsetParam != null && offsetParam.intValue() > 0) ? offsetParam.intValue() : 0;
            int limit  = (limitParam  != null && limitParam.intValue()  > 0) ? limitParam.intValue()  : batchCap;
            if (limit > batchCap) { limit = batchCap; }

            // The total lets the UI show progress and know when it has everything.
            QueryOptions countQo = new QueryOptions();
            countQo.addFilter(Filter.eq("application.name", appName));
            countQo.addFilter(Filter.notnull("identity"));
            countQo.addFilter(Filter.eq("identity.correlated", new Boolean(false)));
            int total = ctx.countObjects(Link.class, countQo);

            // Read this page's Link ids and close the cursor before processing. The
            // decache() calls below would detach an open cursor and could cause a
            // LazyInitializationException. The fixed sort order keeps pages stable
            // between requests.
            QueryOptions qo = new QueryOptions();
            qo.addFilter(Filter.eq("application.name", appName));
            qo.addFilter(Filter.notnull("identity"));
            qo.addFilter(Filter.eq("identity.correlated", new Boolean(false)));
            qo.addOrdering("nativeIdentity", true);
            qo.setFirstRow(offset);
            qo.setResultLimit(limit);

            List<String> linkIds = new ArrayList<String>();
            Iterator<Object[]> idIter = ctx.search(Link.class, qo, "id");
            try {
                while (idIter != null && idIter.hasNext()) {
                    Object[] row = idIter.next();
                    if (row != null && row[0] != null) { linkIds.add(row[0].toString()); }
                }
            } finally {
                Util.flushIterator(idIter);
            }

            // ---- Phase 1: load orphan links and extract account profiles ----
            List<Link> orphanLinks = new ArrayList<Link>();
            List<String[]> profiles = new ArrayList<String[]>();
            // 0=email 1=upn 2=login 3=first 4=last 5=display 6=empId 7=dept 8=company 9=manager
            String cfgEmailAttrs   = engine.setting(SETTING_EMAIL_ATTRS,   DEF_EMAIL_ATTRS);
            String cfgUpnAttrs     = engine.setting(SETTING_UPN_ATTRS,     DEF_UPN_ATTRS);
            String cfgLoginAttrs   = engine.setting(SETTING_LOGIN_ATTRS,   DEF_LOGIN_ATTRS);
            String cfgFirstAttrs   = engine.setting(SETTING_FIRST_ATTRS,   DEF_FIRST_ATTRS);
            String cfgLastAttrs    = engine.setting(SETTING_LAST_ATTRS,    DEF_LAST_ATTRS);
            String cfgDisplayAttrs = engine.setting(SETTING_DISPLAY_ATTRS, DEF_DISPLAY_ATTRS);
            String cfgEmpIdAttrs   = engine.setting(SETTING_EMPID_ATTRS,   DEF_EMPID_ATTRS);
            String cfgDeptAttrs    = engine.setting(SETTING_DEPT_ATTRS,    DEF_DEPT_ATTRS);
            String cfgCompanyAttrs = engine.setting(SETTING_COMPANY_ATTRS, DEF_COMPANY_ATTRS);
            String cfgManagerAttrs = engine.setting(SETTING_MANAGER_ATTRS, DEF_MANAGER_ATTRS);
            String idEmpAttr  = engine.trimToNull(getSettingString(SETTING_ID_EMPID_ATTR));
            String idDeptAttr = engine.trimToNull(getSettingString(SETTING_ID_DEPT_ATTR));
            String idCompAttr = engine.trimToNull(getSettingString(SETTING_ID_COMPANY_ATTR));

            Set<String> allEmails   = new HashSet<String>();
            Set<String> allLogins   = new HashSet<String>();
            Set<String> allEmpIds   = new HashSet<String>();
            Set<String> allDisplays = new HashSet<String>();
            Set<String> allFirstLast = new HashSet<String>();

            for (String linkId : linkIds) {
                Link orphan = null;
                try {
                    orphan = ctx.getObjectById(Link.class, linkId);
                } catch (Exception ex) {
                    log.warn("OrphanCorrelatorResource: failed to load link [" + linkId + "]. " + forLog(ex.getMessage()));
                }
                if (orphan == null) {
                    orphanLinks.add(null);
                    profiles.add(null);
                    continue;
                }
                orphanLinks.add(orphan);
                String nativeId = orphan.getNativeIdentity();
                String dn = engine.firstNonEmpty(engine.attr(orphan, "distinguishedName"), nativeId);
                String acctEmail   = engine.firstAccountValue(orphan, cfgEmailAttrs);
                String acctUpn     = engine.firstAccountValue(orphan, cfgUpnAttrs);
                String acctLogin   = engine.firstAccountValue(orphan, cfgLoginAttrs);
                if (Util.isNullOrEmpty(acctLogin)) { acctLogin = engine.cnFromDn(dn); }
                String acctFirst   = engine.firstAccountValue(orphan, cfgFirstAttrs);
                String acctLast    = engine.firstAccountValue(orphan, cfgLastAttrs);
                String acctDisplay = engine.firstAccountValue(orphan, cfgDisplayAttrs);
                String acctEmpId   = engine.firstAccountValue(orphan, cfgEmpIdAttrs);
                String acctDept    = engine.firstAccountValue(orphan, cfgDeptAttrs);
                String acctCompany = engine.firstAccountValue(orphan, cfgCompanyAttrs);
                String acctManager = engine.firstAccountValue(orphan, cfgManagerAttrs);

                profiles.add(new String[] { acctEmail, acctUpn, acctLogin, acctFirst, acctLast,
                        acctDisplay, acctEmpId, acctDept, acctCompany, acctManager });

                if (!Util.isNullOrEmpty(acctEmail))   { allEmails.add(acctEmail.toLowerCase()); }
                if (!Util.isNullOrEmpty(acctUpn))      { allEmails.add(acctUpn.toLowerCase()); }
                if (!Util.isNullOrEmpty(acctLogin))    { allLogins.add(acctLogin.toLowerCase()); }
                if (!Util.isNullOrEmpty(acctEmpId))    { allEmpIds.add(acctEmpId.toLowerCase()); }
                if (!Util.isNullOrEmpty(acctDisplay))  { allDisplays.add(acctDisplay.toLowerCase()); }
                if (!Util.isNullOrEmpty(acctFirst) && !Util.isNullOrEmpty(acctLast)) {
                    allFirstLast.add(acctFirst.toLowerCase() + "|" + acctLast.toLowerCase());
                }
            }

            // ---- Phase 2: batch candidate retrieval ----
            // One query per signal type for the whole page.
            Map<String, Identity> candidatePool = new LinkedHashMap<String, Identity>();
            // The cap grows with the page so that later orphans still get candidates.
            int batchQueryLimit = Math.max(200, linkIds.size() * 2);

            // If a bulk query fails (for example a database that rejects
            // ignoreCase with in), Phase 3 looks the candidates up per orphan.
            if (!allEmails.isEmpty()) {
                try {
                    batchQueryIdentities(ctx, candidatePool, "email", new ArrayList<String>(allEmails), batchQueryLimit);
                } catch (Exception ex) {
                    log.warn("OrphanCorrelatorResource: batch email query failed; relying on per-orphan fallback. "
                             + forLog(ex.getMessage()));
                }
            }
            if (!allLogins.isEmpty()) {
                try {
                    batchQueryIdentities(ctx, candidatePool, "name", new ArrayList<String>(allLogins), batchQueryLimit);
                } catch (Exception ex) {
                    log.warn("OrphanCorrelatorResource: batch login/name query failed; relying on per-orphan fallback. "
                             + forLog(ex.getMessage()));
                }
            }
            if (!allEmpIds.isEmpty() && !Util.isNullOrEmpty(idEmpAttr)) {
                try {
                    batchQueryIdentities(ctx, candidatePool, idEmpAttr, new ArrayList<String>(allEmpIds), batchQueryLimit);
                } catch (Exception ex) {
                    log.warn("OrphanCorrelatorResource: batch employeeId query failed (is [" + idEmpAttr
                             + "] searchable?). Falling back to per-orphan. " + forLog(ex.getMessage()));
                }
            }
            if (!allDisplays.isEmpty()) {
                try {
                    batchQueryIdentities(ctx, candidatePool, "displayName", new ArrayList<String>(allDisplays), batchQueryLimit);
                } catch (Exception ex) {
                    log.warn("OrphanCorrelatorResource: batch displayName query failed; relying on per-orphan fallback. "
                             + forLog(ex.getMessage()));
                }
            }
            if (!allFirstLast.isEmpty()) {
                for (String key : allFirstLast) {
                    String[] parts = key.split("\\|", 2);
                    if (parts.length == 2) {
                        try {
                            List<Identity> fl = queryIdentities(ctx, Filter.and(
                                    Filter.ignoreCase(Filter.eq("firstname", parts[0])),
                                    Filter.ignoreCase(Filter.eq("lastname", parts[1]))), null, 10);
                            for (Identity fli : fl) {
                                if (fli != null && fli.getName() != null) {
                                    candidatePool.put(fli.getName(), fli);
                                }
                            }
                        } catch (Exception ex) {
                            log.warn("OrphanCorrelatorResource: first/last batch query failed for ["
                                     + forLog(key) + "]; relying on per-orphan fallback. " + forLog(ex.getMessage()));
                        }
                    }
                }
            }
            // Prefix matches on the login cannot be batched with Filter.in(). They
            // run per orphan in collectCandidates(), when the pool has no strong match.

            log.info("OrphanCorrelatorResource: batch candidate retrieval loaded "
                     + candidatePool.size() + " unique candidates from "
                     + linkIds.size() + " orphans.");

            // ---- Phase 3: score each orphan against pre-fetched candidates ----
            int candLimit = engine.settingInt(SETTING_CAND_LIMIT, 25);
            int matchThreshold = engine.settingInt(SETTING_MATCH_THRESHOLD, 70);
            int gap            = engine.settingInt(SETTING_GAP, 8);
            int count = 0;

            for (int idx = 0; idx < linkIds.size(); idx++) {
                Link orphan = orphanLinks.get(idx);
                String[] prof = profiles.get(idx);
                if (orphan == null || prof == null) { continue; }

                try {
                    count++;
                    String nativeId = orphan.getNativeIdentity();
                    String dummy = (orphan.getIdentity() != null) ? orphan.getIdentity().getName() : null;
                    String dn = engine.firstNonEmpty(engine.attr(orphan, "distinguishedName"), nativeId);

                    String acctEmail = prof[0], acctUpn = prof[1], acctLogin = prof[2];
                    String acctFirst = prof[3], acctLast = prof[4], acctDisplay = prof[5];
                    String acctEmpId = prof[6], acctDept = prof[7], acctCompany = prof[8], acctManager = prof[9];

                    MatchResult result = new MatchResult();
                    result.setNativeIdentity(nativeId);
                    result.setApplicationName(appName);
                    result.setDisplayName(engine.firstNonEmpty(acctDisplay, acctLogin, nativeId));
                    result.setDistinguishedName(dn);
                    result.setDummyIdentityName(dummy);

                    String svcKey = engine.firstNonEmpty(acctLogin, nativeId);
                    boolean isService = engine.looksLikeServiceAccount(svcKey);
                    boolean isAdmin   = engine.looksLikeAdminAccount(svcKey);
                    boolean isTest    = engine.looksLikeTestAccount(svcKey);
                    result.setTestAccount(isTest);

                    // Pick this orphan's candidates from the pool, and note whether any
                    // matched on a strong key (email, UPN, login or employee ID). A hit
                    // on name alone may mean the right identity did not fit the pool.
                    Map<String, Identity> cands = new LinkedHashMap<String, Identity>();
                    boolean hasStrongCandidate = false;
                    for (Map.Entry<String, Identity> pe : candidatePool.entrySet()) {
                        if (cands.size() >= candLimit) { break; }
                        Identity ci = pe.getValue();
                        if (ci.getName().equals(dummy)) { continue; }
                        if (!Boolean.TRUE.equals(ci.isCorrelated())) { continue; }
                        // Any matching key is enough
                        String ciEmail = (ci.getEmail() != null) ? ci.getEmail().toLowerCase() : "";
                        String ciName  = (ci.getName() != null) ? ci.getName().toLowerCase() : "";
                        String ciDisplay = (ci.getDisplayName() != null) ? ci.getDisplayName().toLowerCase() : "";
                        boolean relevant = false;
                        boolean strongKey = false;
                        if (!Util.isNullOrEmpty(acctEmail) && ciEmail.equalsIgnoreCase(acctEmail)) { relevant = true; strongKey = true; }
                        if (!relevant && !Util.isNullOrEmpty(acctUpn) && ciEmail.equalsIgnoreCase(acctUpn)) { relevant = true; strongKey = true; }
                        if (!relevant && !Util.isNullOrEmpty(acctLogin) && ciName.equalsIgnoreCase(acctLogin)) { relevant = true; strongKey = true; }
                        if (!relevant && !Util.isNullOrEmpty(acctEmpId) && !Util.isNullOrEmpty(idEmpAttr)) {
                            Object idVal = ci.getAttribute(idEmpAttr);
                            if (idVal != null && idVal.toString().equalsIgnoreCase(acctEmpId)) { relevant = true; strongKey = true; }
                        }
                        if (!relevant && !Util.isNullOrEmpty(acctDisplay) && ciDisplay.equalsIgnoreCase(acctDisplay)) { relevant = true; }
                        if (!relevant && !Util.isNullOrEmpty(acctFirst) && !Util.isNullOrEmpty(acctLast)) {
                            String ciFirst = (ci.getFirstname() != null) ? ci.getFirstname().toLowerCase() : "";
                            String ciLast  = (ci.getLastname() != null) ? ci.getLastname().toLowerCase() : "";
                            if (ciFirst.equalsIgnoreCase(acctFirst) && ciLast.equalsIgnoreCase(acctLast)) { relevant = true; }
                        }
                        if (relevant) {
                            cands.put(ci.getName(), ci);
                            if (strongKey) { hasStrongCandidate = true; }
                        }
                    }
                    // Without a strong hit, query for this orphan alone and add to cands.
                    if (cands.isEmpty() || !hasStrongCandidate) {
                        try {
                            collectCandidates(ctx, cands, dummy, candLimit, acctEmail, acctUpn, acctLogin,
                                    acctFirst, acctLast, acctDisplay, acctEmpId, idEmpAttr);
                        } catch (Exception ex) {
                            log.warn("OrphanCorrelatorResource: per-orphan candidate fallback failed for ["
                                     + forLog(nativeId) + "]. " + forLog(ex.getMessage()));
                        }
                    }

                    if (cands.isEmpty()) {
                        result.setStrategy(isService ? MatchResult.STRATEGY_SERVICE : MatchResult.STRATEGY_SCORED);
                        result.setScore(0);
                        result.setMatchDetail("No candidate identity found for this account.");
                        if (isService) { result.addWarning("Account name matches a service-account pattern."); }
                        if (isAdmin)   { result.addWarning("Account name matches a privileged-account pattern."); }
                        if (isTest)    { result.addWarning("Account name matches a test-account pattern."); }
                        results.add(result);
                        continue;
                    }

                    List<ScoreCard> cards = new ArrayList<ScoreCard>();
                    for (Identity id : cands.values()) {
                        cards.add(engine.scoreCandidate(id, acctEmail, acctUpn, acctLogin, acctDisplay,
                                acctFirst, acctLast, acctEmpId, acctDept, acctCompany, acctManager,
                                idEmpAttr, idDeptAttr, idCompAttr, isService, isAdmin, isTest));
                    }
                    Collections.sort(cards, new Comparator<ScoreCard>() {
                        public int compare(ScoreCard a, ScoreCard b) {
                            if (b.score != a.score) { return b.score - a.score; }
                            return ("" + a.name).compareTo("" + b.name);
                        }
                    });

                    ScoreCard best = cards.get(0);
                    int secondScore = (cards.size() > 1) ? cards.get(1).score : 0;
                    result.setScore(best.score);
                    result.setSecondScore(secondScore);
                    result.setStrategy(MatchResult.STRATEGY_SCORED);
                    result.setMatchedIdentityId(best.id);
                    result.setMatchedIdentityName(best.name);
                    result.setMatchedIdentityDisplayName(best.displayName);
                    result.setMatchedIdentityEmail(best.email);
                    result.setReasons(best.reasons);
                    result.setMatchedIdentityInactive(best.inactive);
                    result.setMatchDetail(best.reasons.isEmpty()
                            ? ("Best score " + best.score + "/100.")
                            : ("Best score " + best.score + "/100: " + engine.joinCsv(best.reasons)));
                    if (best.inactive) { result.addWarning("The matched identity is inactive. The account probably belongs to someone who has left."); }
                    if (best.cappedByFloor) { result.addWarning("Little evidence to compare, so the score is capped."); }
                    if (isService) { result.addWarning("Account matches a service-account pattern (penalty applied)."); }
                    if (isAdmin)   { result.addWarning("Account matches a privileged-account pattern (penalty applied)."); }
                    if (isTest)    { result.addWarning("Account matches a test-account pattern (penalty applied)."); }
                    if (cards.size() > 1 && best.score >= matchThreshold && (best.score - secondScore) < gap) {
                        result.setAmbiguous(true);
                        result.addWarning("Ambiguous: runner-up scored " + secondScore
                                + " (within " + gap + " of the best). Manual review recommended.");
                    }
                    results.add(result);
                } catch (Exception ex) {
                    log.error("OrphanCorrelatorResource: error processing link ["
                            + forLog(orphan.getNativeIdentity()) + "].", ex);
                    MatchResult errResult = new MatchResult();
                    errResult.setNativeIdentity(orphan.getNativeIdentity());
                    errResult.setApplicationName(appName);
                    errResult.setErrorMessage("This account could not be processed. Check the IIQ logs.");
                    results.add(errResult);
                } finally {
                    // Only the orphan. The pooled identities are needed for the next ones.
                    try { ctx.decache(orphan); } catch (Exception ignore) {}
                }
            }
            // Safe here: no cursor is open.
            try { ctx.decache(); } catch (Exception ignore) {}

            int returned = linkIds.size();
            boolean hasMore = (offset + returned) < total;
            log.info("OrphanCorrelatorResource: scan page complete - offset=" + offset
                     + " returned=" + returned + " total=" + total + " hasMore=" + hasMore);

            // Mark accounts that already wait for approval, so the UI disables the
            // button. One query; the account name is read from the case name.
            try {
                QueryOptions wcQo = new QueryOptions();
                wcQo.addFilter(Filter.like("name", CASE_PREFIX, Filter.MatchMode.START));
                Iterator<Object[]> wcIter = ctx.search(WorkflowCase.class, wcQo, "name");
                Set<String> pending = new HashSet<String>();
                try {
                    while (wcIter != null && wcIter.hasNext()) {
                        String nm = (String) wcIter.next()[0];
                        if (nm == null || nm.length() <= CASE_PREFIX.length()) { continue; }
                        String rest = nm.substring(CASE_PREFIX.length());
                        int arrow = rest.indexOf(" -> ");
                        pending.add((arrow >= 0 ? rest.substring(0, arrow) : rest).trim());
                    }
                } finally {
                    Util.flushIterator(wcIter);
                }
                if (!pending.isEmpty()) {
                    for (MatchResult mr : results) {
                        if (mr.getNativeIdentity() != null && pending.contains(mr.getNativeIdentity())) {
                            mr.setApprovalPending(true);
                        }
                    }
                }
            } catch (Exception ex) {
                log.warn("OrphanCorrelatorResource: pending-approval detection failed; the scan continues. " + forLog(ex.getMessage()));
            }

            List<Map<String, Object>> mapped = toMapList(results);
            Map<String, Object> envelope = new HashMap<String, Object>();
            envelope.put("results",  mapped);
            envelope.put("total",    Integer.valueOf(total));      // orphans on this application
            envelope.put("offset",   Integer.valueOf(offset)); 
            envelope.put("limit",    Integer.valueOf(limit)); 
            envelope.put("returned", Integer.valueOf(returned));   // rows in this page
            envelope.put("hasMore",  Boolean.valueOf(hasMore)); 
            envelope.put("matchThreshold", Integer.valueOf(engine.settingInt(SETTING_MATCH_THRESHOLD, 70)));
            return Response.ok(envelope).build();

        } catch (Exception ex) {
            log.error("OrphanCorrelatorResource: scan() error.", ex);
            return internalError("scan");
        }
    }

    // =========================================================================
    // POST /orphan/correlate
    // Links one account to a real identity, without approval.
    // =========================================================================
    @POST
    @Path("correlate")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @RequiredRight("CorrelateOrphanAccount")
    public Response correlate(Map<String, String> body) {

        if (body == null) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity("{\"error\":\"Request body is required\"}")
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }

        String nativeIdentity = body.get("nativeIdentity");
        String appName        = body.get("applicationName");
        String identityName   = body.get("identityName");
        String strategy       = body.get("strategy");
        String scoreStr       = body.get("score");
        String matchDetail    = body.get("matchDetail");

        // Validate before logging, so a rejected request writes none of its own
        // text to the log.
        if (Util.isNullOrEmpty(nativeIdentity) || Util.isNullOrEmpty(appName)
                || Util.isNullOrEmpty(identityName)) {
            log.warn("OrphanCorrelatorResource: correlate() rejected - missing required fields.");
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity("{\"error\":\"nativeIdentity, applicationName and identityName are required\"}")
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }

        log.info("OrphanCorrelatorResource: correlate() called for nativeIdentity=["
                 + forLog(nativeIdentity) + "] identityName=[" + forLog(identityName) + "]");

        try {
            SailPointContext ctx = getContext();
            Map<String, Object> r = correlateOne(ctx, nativeIdentity, appName,
                    identityName, strategy, scoreStr, matchDetail, resolveAdminUser(ctx));
            if ("error".equals(r.get("status"))) {
                return errorResponse(r.get("error"));
            }
            return Response.ok(r).build();
        } catch (Exception ex) {
            log.error("OrphanCorrelatorResource: correlate() error.", ex);
            return internalError("correlate");
        }
    }

    // =========================================================================
    // POST /orphan/correlate-bulk
    // Body: { "items": [ {nativeIdentity, applicationName, identityName, strategy}, ... ] }
    // Returns one result per item and a tally. A bad item does not stop the rest.
    // =========================================================================
    @POST
    @Path("correlate-bulk")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @RequiredRight("CorrelateOrphanAccount")
    @SuppressWarnings("unchecked")
    public Response correlateBulk(Map<String, Object> body) {

        List<Map<String, String>> items = null;
        if (body != null && body.get("items") instanceof List) {
            items = (List<Map<String, String>>) body.get("items");
        }
        if (items == null || items.isEmpty()) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity("{\"error\":\"No items supplied for bulk correlation.\"}")
                    .type(MediaType.APPLICATION_JSON).build();
        }

        // Each item is a separate commit inside the request, so the batch is limited
        // to keep the request short.
        int MAX_BULK = 100;
        if (items.size() > MAX_BULK) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity("{\"error\":\"Bulk request exceeds the maximum of " + MAX_BULK
                            + " items. Split into smaller batches.\"}")
                    .type(MediaType.APPLICATION_JSON).build();
        }

        log.info("OrphanCorrelatorResource: correlateBulk() called for " + items.size() + " item(s).");

        try {
            SailPointContext ctx = getContext();
            String adminUser = resolveAdminUser(ctx);

            int ok = 0, failed = 0;
            List<Map<String, Object>> results = new ArrayList<Map<String, Object>>();
            for (Map<String, String> it : items) {
                // Report a malformed item as failed. Letting it throw would turn the
                // whole request into a 500.
                if (it == null) {
                    Map<String, Object> r = new HashMap<String, Object>();
                    r.put("status", "error");
                    r.put("error", "Bulk item was null or malformed.");
                    results.add(r);
                    failed++;
                    continue;
                }
                Map<String, Object> r = correlateOne(ctx,
                        it.get("nativeIdentity"), it.get("applicationName"),
                        it.get("identityName"), it.get("strategy"),
                        it.get("score"), it.get("matchDetail"), adminUser);
                if ("success".equals(r.get("status"))) { ok++; } else { failed++; }
                results.add(r);
                // Keeps memory flat over a large batch. Everything is committed by now.
                try { ctx.decache(); } catch (Exception ignore) {}
            }

            log.info("OrphanCorrelatorResource: correlateBulk() complete - success=" + ok + " failed=" + failed);

            Map<String, Object> resp = new HashMap<String, Object>();
            resp.put("status",  "done");
            resp.put("success", Integer.valueOf(ok));
            resp.put("failed",  Integer.valueOf(failed));
            resp.put("results", results);
            return Response.ok(resp).build();

        } catch (Exception ex) {
            log.error("OrphanCorrelatorResource: correlateBulk() error.", ex);
            return internalError("correlateBulk");
        }
    }

    /**
     * Link one orphan account to an identity and remove the dummy if it is empty.
     * Used by the single and bulk endpoints. Returns a status map; never throws.
     */
    private Map<String, Object> correlateOne(SailPointContext ctx, String nativeIdentity,
                                             String appName, String identityName,
                                             String strategy, String scoreStr,
                                             String matchDetail, String adminUser) {
        Map<String, Object> r = new HashMap<String, Object>();
        r.put("nativeIdentity", nativeIdentity);
        r.put("identityName",   identityName);

        Identity targetIdentity = null, dummyIdentity = null;
        Link     orphanLink     = null;
        String   dummyName      = null;
        boolean  dummyDeleted   = false;

        try {
            if (Util.isNullOrEmpty(nativeIdentity) || Util.isNullOrEmpty(appName)
                    || Util.isNullOrEmpty(identityName)) {
                r.put("status", "error");
                r.put("error", "nativeIdentity, applicationName and identityName are required");
                return r;
            }

            targetIdentity = ctx.getObjectByName(Identity.class, identityName);
            if (targetIdentity == null) {
                r.put("status", "error"); r.put("error", "Target identity not found: " + identityName); return r;
            }
            if (!Boolean.TRUE.equals(targetIdentity.isCorrelated())) {
                r.put("status", "error"); r.put("error", "Target identity [" + identityName + "] is not correlated."); return r;
            }

            // The UI offers only real orphans, but a direct REST call can name
            // anything. These checks are shared with the approval path.
            orphanLink = ApprovalGuard.findLink(ctx, nativeIdentity, appName);
            String problem = ApprovalGuard.orphanProblem(ctx, orphanLink, nativeIdentity, appName);
            if (problem != null) {
                r.put("status", "error");
                r.put("error", problem);
                return r;
            }
            dummyName = orphanLink.getIdentity().getName();

            // The score that counts is computed here, before the link is changed.
            ScoreCard verified   = engine.recomputeScore(ctx, orphanLink, targetIdentity);

            // matchThreshold is enforced here because a direct REST call bypasses
            // the UI. If the score cannot be computed (null) the request is refused;
            // the score sent by the client is never a substitute.
            int minScore = engine.settingInt(SETTING_MATCH_THRESHOLD, 70);
            if (verified == null) {
                log.warn("OrphanCorrelatorResource: refusing correlate of [" + forLog(nativeIdentity)
                         + "] to [" + forLog(identityName) + "] - server-side score verification"
                         + " unavailable, cannot confirm the match clears the threshold.");
                r.put("status", "error");
                r.put("error", "The match score could not be verified on the server, so the"
                        + " correlation was refused. Re-run the scan and try again.");
                return r;
            }
            String serverScore   = String.valueOf(verified.score);
            String serverReasons = engine.joinCsv(verified.reasons);
            if (verified.score < minScore) {
                log.warn("OrphanCorrelatorResource: refusing correlate of [" + forLog(nativeIdentity)
                         + "] to [" + forLog(identityName) + "] - verified score " + verified.score
                         + " is below the configured matchThreshold " + minScore + ".");
                r.put("status",         "error");
                r.put("verifiedScore",  serverScore);
                r.put("matchThreshold", Integer.valueOf(minScore));
                r.put("error", "Verified match score " + verified.score + "/100 is below the"
                        + " configured threshold of " + minScore + "/100. Correlation refused."
                        + " You can send it for approval with an override reason (needs the right '"
                        + ApprovalGuard.OVERRIDE_RIGHT + "').");
                return r;
            }

            orphanLink.setIdentity(targetIdentity);
            // Without this flag the next aggregation correlates the account again
            // and can take it away from this identity.
            orphanLink.setManuallyCorrelated(true);
            ctx.saveObject(orphanLink);
            ctx.saveObject(targetIdentity);
            ctx.commitTransaction();

            log.info("OrphanCorrelatorResource: re-pointed link [" + forLog(nativeIdentity)
                     + "] from dummy [" + forLog(dummyName) + "] to identity [" + forLog(identityName) + "]");

            if (dummyName != null) {
                // The account is linked and committed. Deleting the dummy is optional:
                // a foreign key (such as an identity snapshot) can block it. In that
                // case undo the delete and leave the dummy for the Prune Identity
                // Cubes task.
                try {
                    dummyIdentity = ctx.getObjectByName(Identity.class, dummyName);
                    if (dummyIdentity != null && Boolean.FALSE.equals(dummyIdentity.isCorrelated())) {
                        QueryOptions remainingQo = new QueryOptions();
                        remainingQo.addFilter(Filter.eq("identity.name", dummyName));
                        int remaining = ctx.countObjects(Link.class, remainingQo);
                        if (remaining == 0 && isSafeToDeleteDummy(ctx, dummyName)) {
                            log.info("OrphanCorrelatorResource: deleting empty dummy [" + forLog(dummyName) + "].");
                            ctx.removeObject(dummyIdentity);
                            ctx.commitTransaction();
                            dummyDeleted = true;
                        } else if (remaining == 0) {
                            log.warn("OrphanCorrelatorResource: dummy [" + forLog(dummyName)
                                    + "] has 0 links but owns other relationships (manager, workitems). Skipping deletion.");
                        }
                    }
                } catch (Exception dummyEx) {
                    log.warn("OrphanCorrelatorResource: dummy cleanup failed for [" + forLog(dummyName)
                            + "] (correlation already succeeded; leaving the empty dummy for Prune Identity Cubes). "
                            + forLog(dummyEx.getMessage()));
                    try { ctx.rollbackTransaction(); } catch (Exception ignore) {}
                    dummyDeleted = false;
                }
            }

            // Only the server's score is recorded as the score. Text sent by the
            // client is kept, but labelled as the operator's own.
            StringBuilder nb = new StringBuilder();
            if (dummyName != null) {
                nb.append("Re-pointed from dummy [").append(dummyName).append("]")
                  .append(dummyDeleted ? " (dummy deleted). " : " (dummy kept). ");
            }
            nb.append("Verified score ").append(serverScore).append("/100");
            if (!Util.isNullOrEmpty(serverReasons)) { nb.append(": ").append(serverReasons); }
            if (!Util.isNullOrEmpty(matchDetail)) {
                nb.append(". Operator-asserted: ").append(matchDetail);
            }
            String auditNotes = nb.toString();

            r.put("status",       "success");
            r.put("dummyName",    dummyName);
            r.put("dummyDeleted", Boolean.valueOf(dummyDeleted));
            r.put("verifiedScore", serverScore);

            // Tell the operator if the score they saw is well off the verified one.
            if (!Util.isNullOrEmpty(scoreStr)) {
                try {
                    int diff = Math.abs(Integer.parseInt(scoreStr.trim()) - verified.score);
                    if (diff >= 10) {
                        r.put("scoreWarning", "Displayed score (" + scoreStr.trim()
                                + ") differs from server-verified score (" + serverScore
                                + "). The verified score was recorded.");
                    }
                } catch (NumberFormatException ignore) { /* the client sent something that is not a number */ }
            }

            // Shows up in Audit Search. No custom table is needed.
            auditEvent(ctx, "OrphanCorrelate", nativeIdentity, appName,
                    identityName, serverScore, adminUser, auditNotes);

            // Entitlements, detected roles and risk are rolled up by the next scheduled
            // Identity Refresh, as for any account that correlates in aggregation.
            return r;

        } catch (Exception ex) {
            // Full detail goes to the log. The client gets a generic message, because
            // exception text can contain database internals.
            log.error("OrphanCorrelatorResource: correlateOne() error for [" + forLog(nativeIdentity)
                      + "]. Error: " + forLog(ex.getMessage()), ex);
            r.put("status", "error");
            r.put("error", "Correlation failed due to an internal error. Check server logs for details.");
            return r;
        } finally {
            if (orphanLink     != null) { try { ctx.decache(orphanLink);     } catch (Exception ignore) {} }
            if (targetIdentity != null) { try { ctx.decache(targetIdentity); } catch (Exception ignore) {} }
            if (dummyIdentity  != null && !dummyDeleted) {
                try { ctx.decache(dummyIdentity); } catch (Exception ignore) {}
            }
        }
    }

    /**
     * False if deleting the dummy would leave something behind: identities it
     * manages, or work items it owns or requested.
     */
    private boolean isSafeToDeleteDummy(SailPointContext ctx, String dummyName)
            throws GeneralException {
        QueryOptions mgrQo = new QueryOptions();
        mgrQo.addFilter(Filter.eq("manager.name", dummyName));
        if (ctx.countObjects(Identity.class, mgrQo) > 0) { return false; }

        QueryOptions wiOwnerQo = new QueryOptions();
        wiOwnerQo.addFilter(Filter.eq("owner.name", dummyName));
        if (ctx.countObjects(WorkItem.class, wiOwnerQo) > 0) { return false; }

        QueryOptions wiReqQo = new QueryOptions();
        wiReqQo.addFilter(Filter.eq("requester.name", dummyName));
        if (ctx.countObjects(WorkItem.class, wiReqQo) > 0) { return false; }

        return true;
    }

    /**
     * Clean a value for the log. Request and account data can contain line breaks,
     * which would let a caller forge log lines.
     */
    private String forLog(String s) {
        return ApprovalGuard.clean(s);
    }

    /** Name of the user making the request, or null if unknown. */
    private String resolveAdminUser(SailPointContext ctx) {
        String adminUser;
        try {
            Identity loggedIn = getLoggedInUser();
            adminUser = (loggedIn != null) ? loggedIn.getName() : ctx.getUserName();
        } catch (Exception ex) {
            adminUser = ctx.getUserName();
        }
        // No default: the approval checks refuse an unknown requester.
        return Util.isNullOrEmpty(adminUser) ? null : adminUser;
    }

    // =========================================================================
    // POST /orphan/request-approval
    // Asks for approval through Workflow-OrphanCorrelationApproval.
    // =========================================================================
    @POST
    @Path("request-approval")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @RequiredRight("CorrelateOrphanAccount")
    public Response requestApproval(Map<String, String> body) {

        if (body == null) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity("{\"error\":\"Request body is required\"}")
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }

        String nativeIdentity = body.get("nativeIdentity");
        String appName        = body.get("applicationName");
        String identityName   = body.get("identityName");
        String approvalTarget = body.get("approvalTarget");
        String overrideReason = body.get("overrideReason");

        // Validate before logging, as in correlate().
        if (Util.isNullOrEmpty(nativeIdentity) || Util.isNullOrEmpty(appName)
                || Util.isNullOrEmpty(identityName)) {
            log.warn("OrphanCorrelatorResource: requestApproval() rejected - missing required fields.");
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity("{\"error\":\"nativeIdentity, applicationName and identityName are required\"}")
                    .type(MediaType.APPLICATION_JSON)
                    .build();
        }

        log.info("OrphanCorrelatorResource: requestApproval() called for nativeIdentity=["
                 + forLog(nativeIdentity) + "] identityName=[" + forLog(identityName)
                 + "] approvalTarget=[" + forLog(approvalTarget) + "]");

        try {
            SailPointContext ctx = getContext();
            Map<String, Object> r = requestApprovalOne(ctx, nativeIdentity, appName,
                    identityName, resolveAdminUser(ctx), approvalTarget, overrideReason);
            String st = (String) r.get("status");
            if ("conflict".equals(st)) {
                return Response.status(Response.Status.CONFLICT).entity(r)
                        .type(MediaType.APPLICATION_JSON).build();
            }
            if (Boolean.TRUE.equals(r.get("belowThreshold")) && "error".equals(st)) {
                // 400 with the details, so the UI can ask for a reason.
                return Response.status(Response.Status.BAD_REQUEST).entity(r)
                        .type(MediaType.APPLICATION_JSON).build();
            }
            if ("error".equals(st)) {
                return errorResponse(r.get("error"));
            }
            return Response.ok(r).build();
        } catch (Exception ex) {
            log.error("OrphanCorrelatorResource: requestApproval() error.", ex);
            return internalError("requestApproval");
        }
    }

    // =========================================================================
    // POST /orphan/request-approval-bulk
    // Starts one approval workflow per item.
    // =========================================================================
    @POST
    @Path("request-approval-bulk")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @RequiredRight("CorrelateOrphanAccount")
    @SuppressWarnings("unchecked")
    public Response requestApprovalBulk(Map<String, Object> body) {
        List<Map<String, String>> items = null;
        if (body != null && body.get("items") instanceof List) {
            items = (List<Map<String, String>>) body.get("items");
        }
        if (items == null || items.isEmpty()) {
            return jsonError(Response.Status.BAD_REQUEST, "No items supplied for bulk approval.");
        }
        // Lower than for bulk correlate, because launching a workflow takes longer.
        int MAX_BULK_APPROVAL = 50;
        if (items.size() > MAX_BULK_APPROVAL) {
            return jsonError(Response.Status.BAD_REQUEST, "Bulk approval exceeds the maximum of "
                    + MAX_BULK_APPROVAL + " items. Split into smaller batches.");
        }

        log.info("OrphanCorrelatorResource: requestApprovalBulk() called for " + items.size() + " item(s).");
        try {
            SailPointContext ctx = getContext();
            String adminUser = resolveAdminUser(ctx);
            int ok = 0, failed = 0;
            List<Map<String, Object>> results = new ArrayList<Map<String, Object>>();
            for (Map<String, String> it : items) {
                // Report a malformed item as failed and carry on.
                if (it == null) {
                    Map<String, Object> r = new HashMap<String, Object>();
                    r.put("status", "error");
                    r.put("error", "Bulk item was null or malformed.");
                    results.add(r);
                    failed++;
                    continue;
                }
                Map<String, Object> r = requestApprovalOne(ctx,
                        it.get("nativeIdentity"), it.get("applicationName"),
                        it.get("identityName"), adminUser, it.get("approvalTarget"),
                        it.get("overrideReason"));
                if ("approval_requested".equals(r.get("status"))) { ok++; } else { failed++; }
                results.add(r);
            }
            log.info("OrphanCorrelatorResource: requestApprovalBulk() complete - sent=" + ok + " failed=" + failed);
            Map<String, Object> resp = new HashMap<String, Object>();
            resp.put("status",  "done");
            resp.put("success", Integer.valueOf(ok));
            resp.put("failed",  Integer.valueOf(failed));
            resp.put("results", results);
            return Response.ok(resp).build();
        } catch (Exception ex) {
            log.error("OrphanCorrelatorResource: requestApprovalBulk() error.", ex);
            return internalError("requestApprovalBulk");
        }
    }

    /**
     * Launch one approval workflow. Used by the single and bulk endpoints.
     * Returns a status map and never throws. status is "approval_requested",
     * "conflict" (already pending) or "error".
     *
     * The client's own score, explanation and strategy are ignored. What the
     * approver sees is computed here.
     */
    private Map<String, Object> requestApprovalOne(SailPointContext ctx, String nativeIdentity,
            String appName, String identityName, String adminUser, String approvalTarget,
            String overrideReason) {
        Map<String, Object> r = new HashMap<String, Object>();
        r.put("nativeIdentity", nativeIdentity);
        r.put("identityName",   identityName);
        boolean launchAudited = false;
        try {
            String safeTarget = "manager";
            if ("identity".equals(approvalTarget) || "both".equals(approvalTarget)) {
                safeTarget = approvalTarget;
            }

            // The workflow repeats these checks before it links.
            ApprovalGuard.Check check = ApprovalGuard.check(engine, ctx, nativeIdentity, appName,
                    identityName, adminUser, overrideReason);
            if (check.problem != null) {
                if (check.belowThreshold) {
                    r.put("belowThreshold", Boolean.TRUE);
                    r.put("verifiedScore",  String.valueOf(check.match.score));
                    r.put("matchThreshold", Integer.valueOf(check.threshold));
                }
                return refuseApproval(r, nativeIdentity, identityName, adminUser, check.problem);
            }

            // Use the names stored in IIQ, which may differ in case from the request.
            Identity target   = check.target;
            String account    = check.link.getNativeIdentity();
            String targetName = target.getName();
            String matchedDisplay = Util.isNullOrEmpty(target.getDisplayName())
                    ? targetName : target.getDisplayName();

            if (!"manager".equals(safeTarget) && ApprovalGuard.sameName(targetName, adminUser)) {
                return refuseApproval(r, account, targetName, adminUser,
                        "You cannot send an ownership confirmation to your own identity. "
                        + "Choose 'Manager only' or have another administrator submit the request.");
            }

            Workflow wf = ctx.getObjectByName(Workflow.class, "Workflow-OrphanCorrelationApproval");
            if (wf == null) {
                r.put("status", "error"); r.put("error", "Approval workflow not installed. Re-import plugin."); return r;
            }

            // Refuse now if the only possible approver is the requester.
            ApprovalGuard.Owner owner = null;
            if (!"identity".equals(safeTarget)) {
                String group = fallbackApproverGroup(wf);
                owner = ApprovalGuard.resolveOwner(ctx, target, adminUser, group);
                if (owner == null) {
                    return refuseApproval(r, account, targetName, adminUser,
                            "Nobody else can approve this request, and you cannot approve your own."
                            + " Add someone else to the " + group + " workgroup, and make sure you"
                            + " are not a member of it. Or ask another administrator to send the"
                            + " request.");
                }
            }
            String ownerName    = (owner != null) ? owner.name : targetName;
            String ownerDisplay = (owner != null) ? owner.display : matchedDisplay;

            try { ctx.decache(check.link); } catch (Exception ignore) {}
            try { ctx.decache(target); }     catch (Exception ignore) {}

            // Refuse if an approval is already open for this account. '%' and '_'
            // in an account name are LIKE wildcards, and no escape character works
            // on every database IIQ supports. So the query uses only the constant
            // prefix and the account name is compared in Java.
            String casePrefixForAccount = CASE_PREFIX + account + " -> ";
            QueryOptions existQo = new QueryOptions();
            existQo.addFilter(Filter.like("name", CASE_PREFIX, Filter.MatchMode.START));

            boolean duplicatePending = false;
            Iterator<Object[]> caseIter = ctx.search(WorkflowCase.class, existQo,
                    Arrays.asList("name"));
            try {
                while (caseIter != null && caseIter.hasNext()) {
                    Object[] row = caseIter.next();
                    String caseName = (row != null && row.length > 0 && row[0] != null)
                                      ? row[0].toString() : null;
                    if (caseName != null && caseName.startsWith(casePrefixForAccount)) {
                        duplicatePending = true;
                        break;
                    }
                }
            } finally {
                Util.flushIterator(caseIter);
            }

            if (duplicatePending) {
                r.put("status", "conflict");
                r.put("error", "An approval is already pending for account [" + account
                        + "]. Check the approver's Approvals inbox.");
                return r;
            }

            String serverScore  = String.valueOf(check.match.score);
            String matchDetail  = Util.isNullOrEmpty(check.match.reasons)
                    ? "Best score " + serverScore + "/100."
                    : "Best score " + serverScore + "/100: " + check.match.reasons;

            // Audited before the launch, so the verified score is on record even if
            // the launch fails.
            // The reason comes first so that it is never the part that gets cut.
            String notes = (check.overrideReason == null)
                    ? "Approval requested. " + matchDetail
                    : "Approval requested below the threshold of " + check.threshold
                      + ". Override reason: " + check.overrideReason + ". " + matchDetail;
            launchAudited = auditEvent(ctx, "OrphanApprovalRequested", account, appName,
                    targetName, serverScore, adminUser, notes);
            if (check.overrideReason != null && !launchAudited) {
                return refuseApproval(r, account, targetName, adminUser,
                        "The override could not be written to the audit log, so the request was refused.");
            }

            Map<String, Object> launchArgs = new HashMap<String, Object>();
            launchArgs.put("orcNativeIdentity",   account);
            launchArgs.put("orcApplicationName",  appName);
            launchArgs.put("orcIdentityName",     targetName);
            launchArgs.put("orcIdentityDisplay",  matchedDisplay);
            launchArgs.put("orcStrategy",         MatchResult.STRATEGY_SCORED);
            launchArgs.put("orcScore",            serverScore);
            launchArgs.put("orcMatchDetail",      matchDetail);
            launchArgs.put("orcRequestedBy",      adminUser);
            launchArgs.put("orcApprovalTarget",   safeTarget);
            launchArgs.put("orcOverrideReason",   check.overrideReason);

            WorkflowLaunch wfLaunch = new WorkflowLaunch();
            wfLaunch.setWorkflowName(wf.getName());
            wfLaunch.setWorkflowRef(wf.getName());
            wfLaunch.setCaseName(CASE_PREFIX + account + " -> " + matchedDisplay);
            wfLaunch.setLauncher(adminUser);
            wfLaunch.setVariables(launchArgs);

            Workflower workflower = new Workflower(ctx);
            WorkflowLaunch result = workflower.launch(wfLaunch);
            if (result != null && "Failed".equalsIgnoreCase(result.getStatus())) {
                auditEvent(ctx, "OrphanApprovalLaunchFailed", account, appName,
                        targetName, serverScore, adminUser, "Workflow launch failed.");
                r.put("status", "error"); r.put("error", "The approval workflow could not be started. Check the IIQ logs."); return r;
            }
            String taskResultId = (result != null && result.getTaskResult() != null)
                                  ? result.getTaskResult().getId() : null;

            log.info("OrphanCorrelatorResource: approval launched for [" + forLog(account)
                     + "]. Owner=[" + forLog(ownerName) + "] TaskResult=[" + taskResultId + "]");
            r.put("status",         "approval_requested");
            r.put("approvalTarget", safeTarget);
            r.put("managerName",    ownerName);
            r.put("managerDisplay", ownerDisplay);
            // Lets the UI say when the approval did not go to a line manager.
            if (owner != null) {
                r.put("approvalOwnerKind", owner.kind);
                if (!"manager".equals(owner.kind)) {
                    r.put("approvalOwnerWarning", ownerWarning(owner, fallbackApproverGroup(wf)));
                }
            }
            r.put("taskResultId",  taskResultId);
            List<String> approvers = new ArrayList<String>();
            if (!"manager".equals(safeTarget)) { approvers.add(targetName); }
            if (owner != null)                 { approvers.add(owner.name); }
            r.put("emailWarning", emailWarning(ctx, approvers, adminUser));
            return r;
        } catch (Exception ex) {
            log.error("OrphanCorrelatorResource: requestApprovalOne() error for [" + forLog(nativeIdentity)
                      + "]. " + forLog(ex.getMessage()), ex);
            if (launchAudited) {
                auditEvent(ctx, "OrphanApprovalLaunchFailed", nativeIdentity, appName,
                        identityName, null, adminUser, "Workflow launch failed.");
            }
            r.put("status", "error");
            r.put("error", "Approval request failed due to an internal error. Check server logs for details.");
            return r;
        }
    }

    private Map<String, Object> refuseApproval(Map<String, Object> r, String account,
            String identityName, String adminUser, String why) {
        log.warn("OrphanCorrelatorResource: approval request refused. requester=[" + forLog(adminUser)
                 + "] account=[" + forLog(account) + "] identity=[" + forLog(identityName)
                 + "] reason=[" + forLog(why) + "]");
        r.put("status", "error");
        r.put("error", why);
        return r;
    }

    /** The workflow's orcFallbackApproverGroup, so this class and the workflow agree. */
    private String fallbackApproverGroup(Workflow wf) {
        List<Workflow.Variable> vars = wf.getVariableDefinitions();
        if (vars != null) {
            for (Workflow.Variable v : vars) {
                if ("orcFallbackApproverGroup".equals(v.getName())
                        && !Util.isNullOrEmpty(v.getInitializer())) {
                    String s = v.getInitializer().trim();
                    return s.startsWith("string:") ? s.substring("string:".length()) : s;
                }
            }
        }
        return FALLBACK_APPROVER_GROUP;
    }

    private String ownerWarning(ApprovalGuard.Owner owner, String group) {
        String lead = "The matched identity has no active line manager who can approve this request";
        if ("workgroup".equals(owner.kind)) {
            return lead + ", so it was routed to the " + owner.name + " workgroup. If that workgroup"
                    + " has no members, nobody will see the approval. Add members under"
                    + " Setup > Groups > Workgroups.";
        }
        return lead + " and the " + group + " workgroup " + owner.note
                + ", so it was routed to spadmin.";
    }

    // ----------------------- candidate retrieval ----------------------------

    /**
     * Add up to `limit` correlated identities to `out`. The database can only
     * match exact values and prefixes, so fuzzy comparison happens later, in
     * memory. The dummy owner is excluded.
     */
    private void collectCandidates(SailPointContext ctx, Map<String, Identity> out, String dummy,
            int limit, String acctEmail, String acctUpn, String acctLogin, String acctFirst,
            String acctLast, String acctDisplay, String acctEmpId, String idEmpAttr)
            throws GeneralException {

        if (!Util.isNullOrEmpty(acctEmail)) {
            addCandidates(out, queryIdentities(ctx, Filter.ignoreCase(Filter.eq("email", acctEmail)), dummy, 5), limit);
        }
        if (out.size() < limit && !Util.isNullOrEmpty(acctUpn)) {
            addCandidates(out, queryIdentities(ctx, Filter.ignoreCase(Filter.eq("email", acctUpn)), dummy, 5), limit);
        }
        if (out.size() < limit && !Util.isNullOrEmpty(acctLogin)) {
            addCandidates(out, queryIdentities(ctx, Filter.ignoreCase(Filter.eq("name", acctLogin)), dummy, 5), limit);
        }
        // Fails if the configured attribute is not searchable. Skip it in that case.
        if (out.size() < limit && !Util.isNullOrEmpty(acctEmpId) && !Util.isNullOrEmpty(idEmpAttr)) {
            try {
                addCandidates(out, queryIdentities(ctx,
                        Filter.ignoreCase(Filter.eq(idEmpAttr, acctEmpId)), dummy, 5), limit);
            } catch (Exception ex) {
                log.warn("OrphanCorrelatorResource: employeeId candidate query failed (is ["
                        + idEmpAttr + "] a searchable identity attribute?). Skipping. " + forLog(ex.getMessage()));
            }
        }
        if (out.size() < limit && !Util.isNullOrEmpty(acctFirst) && !Util.isNullOrEmpty(acctLast)) {
            addCandidates(out, queryIdentities(ctx, Filter.and(
                    Filter.ignoreCase(Filter.eq("firstname", acctFirst)),
                    Filter.ignoreCase(Filter.eq("lastname", acctLast))), dummy, 10), limit);
        }
        if (out.size() < limit && !Util.isNullOrEmpty(acctDisplay)) {
            addCandidates(out, queryIdentities(ctx,
                    Filter.ignoreCase(Filter.eq("displayName", acctDisplay)), dummy, 10), limit);
        }
        if (out.size() < limit && !Util.isNullOrEmpty(acctLogin)) {
            String[] toks = acctLogin.split("[._\\-\\s@\\\\]");
            String token = (toks.length > 0) ? toks[0] : acctLogin;
            if (token.length() >= 3) {
                addCandidates(out, queryIdentities(ctx,
                        Filter.ignoreCase(Filter.like("name", token, Filter.MatchMode.START)), dummy, 10), limit);
            }
        }
    }

    private void addCandidates(Map<String, Identity> out, List<Identity> found, int limit) {
        if (found == null) { return; }
        for (Identity i : found) {
            if (out.size() >= limit) { return; }
            if (i != null && i.getName() != null && !out.containsKey(i.getName())) {
                out.put(i.getName(), i);
            }
        }
    }

    private List<Identity> queryIdentities(SailPointContext ctx, Filter f, String dummy, int limit)
            throws GeneralException {
        QueryOptions qo = new QueryOptions();
        qo.addFilter(f);
        qo.addFilter(Filter.eq("correlated", new Boolean(true)));
        if (dummy != null) { qo.addFilter(Filter.ne("name", dummy)); }
        qo.setResultLimit(limit);
        return ctx.getObjects(Identity.class, qo);
    }

    /**
     * Add correlated identities whose `attr` is one of `values` to the pool.
     * Queries 50 values at a time to keep the IN clause short.
     */
    private void batchQueryIdentities(SailPointContext ctx, Map<String, Identity> pool,
            String attr, List<String> values, int maxTotal) throws GeneralException {
        if (values == null || values.isEmpty()) { return; }
        int CHUNK = 50;
        for (int i = 0; i < values.size() && pool.size() < maxTotal; i += CHUNK) {
            List<String> chunk = values.subList(i, Math.min(i + CHUNK, values.size()));
            QueryOptions qo = new QueryOptions();
            qo.addFilter(Filter.ignoreCase(Filter.in(attr, chunk)));
            qo.addFilter(Filter.eq("correlated", new Boolean(true)));
            // Allows for several identities sharing a value. Sorting makes the same
            // ones survive the cap every time.
            qo.setResultLimit(Math.min(CHUNK * 3, maxTotal - pool.size()));
            qo.addOrdering("name", true);
            List<Identity> found = ctx.getObjects(Identity.class, qo);
            if (found != null) {
                for (Identity id : found) {
                    if (id != null && id.getName() != null && !pool.containsKey(id.getName())) {
                        pool.put(id.getName(), id);
                    }
                }
            }
        }
    }

    /**
     * IIQ skips a notification without an error if the recipient has no email
     * address. This says who will not get one.
     *
     * @return null if everybody has an address, or if it cannot be checked
     */
    private String emailWarning(SailPointContext ctx, List<String> approvers, String requester) {
        try {
            StringBuilder names = new StringBuilder();
            for (String name : approvers) {
                Identity who = ctx.getObjectByName(Identity.class, name);
                if (who != null && Util.isEmpty(ObjectUtil.getEffectiveEmails(ctx, who))) {
                    if (names.length() > 0) { names.append(", "); }
                    names.append(Util.isNullOrEmpty(who.getDisplayName()) ? name : who.getDisplayName());
                }
            }
            StringBuilder text = new StringBuilder();
            if (names.length() > 0) {
                text.append("No email address in IdentityIQ for: ").append(names)
                    .append(". Tell them about the request, because IdentityIQ cannot.");
            }
            Identity me = Util.isNullOrEmpty(requester) ? null : ctx.getObjectByName(Identity.class, requester);
            if (me != null && Util.isEmpty(ObjectUtil.getEffectiveEmails(ctx, me))) {
                if (text.length() > 0) { text.append(" "); }
                text.append("You have no email address in IdentityIQ, so you will not be emailed the result.");
            }
            return text.length() == 0 ? null : text.toString();
        } catch (Exception ex) {
            log.warn("OrphanCorrelatorResource: could not check email addresses. " + forLog(ex.getMessage()));
            return null;
        }
    }

    /**
     * Write an AuditEvent. A failure is logged and does not undo the action.
     *
     * @return false if it could not be saved
     */
    private boolean auditEvent(SailPointContext ctx, String action, String target,
                            String app, String matched, String score,
                            String adminUser, String detail) {
        return ApprovalGuard.audit(ctx, adminUser, action, target, app, matched, score, detail);
    }

    /**
     * A 500 response with a generic message. The caller has logged the detail.
     */
    private Response internalError(String operation) {
        Map<String, String> body = new HashMap<String, String>();
        body.put("error", "An internal error occurred during [" + operation
                + "]. Check server logs for details.");
        return Response.serverError().entity(body).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * An error response. The message is serialized from a Map, so quotes or
     * braces in an account name cannot break the JSON.
     */
    private Response jsonError(Response.Status status, String message) {
        Map<String, String> body = new HashMap<String, String>();
        body.put("error", message);
        return Response.status(status).entity(body).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * A 500 response with the given message.
     */
    private Response errorResponse(Object message) {
        Map<String, String> body = new HashMap<String, String>();
        body.put("error", message != null ? message.toString() : "Unknown error");
        return Response.serverError().entity(body).type(MediaType.APPLICATION_JSON).build();
    }

    private List<Map<String, Object>> toMapList(List<MatchResult> results) {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        for (MatchResult r : results) {
            Map<String, Object> m = new HashMap<String, Object>();
            m.put("nativeIdentity",            r.getNativeIdentity());
            m.put("applicationName",           r.getApplicationName());
            m.put("displayName",               r.getDisplayName());
            m.put("distinguishedName",         r.getDistinguishedName());
            m.put("dummyIdentityName",         r.getDummyIdentityName());
            m.put("matchedIdentityId",         r.getMatchedIdentityId());
            m.put("matchedIdentityName",       r.getMatchedIdentityName());
            m.put("matchedIdentityDisplayName",r.getMatchedIdentityDisplayName());
            m.put("matchedIdentityEmail",      r.getMatchedIdentityEmail());
            m.put("strategy",                  r.getStrategy());
            m.put("matchDetail",               r.getMatchDetail());
            m.put("score",                     Integer.valueOf(r.getScore()));
            m.put("secondScore",               Integer.valueOf(r.getSecondScore()));
            m.put("ambiguous",                 Boolean.valueOf(r.isAmbiguous()));
            m.put("reasons",                   r.getReasons());
            m.put("warnings",                  r.getWarnings());
            m.put("approvalPending",           Boolean.valueOf(r.isApprovalPending()));
            m.put("testAccount",               Boolean.valueOf(r.isTestAccount()));
            m.put("matchedIdentityInactive",   Boolean.valueOf(r.isMatchedIdentityInactive()));
            m.put("errorMessage",              r.getErrorMessage());
            list.add(m);
        }
        return list;
    }
}