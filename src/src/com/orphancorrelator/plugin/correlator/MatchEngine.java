package com.orphancorrelator.plugin.correlator;

import com.orphancorrelator.plugin.workflow.ApprovalGuard;
import sailpoint.api.SailPointContext;
import sailpoint.object.Identity;
import sailpoint.object.Link;
import sailpoint.plugin.PluginBaseHelper;
import sailpoint.tools.Util;

import org.apache.log4j.Logger;

import java.util.*;

/**
 * Scores how well an account matches an identity, from 0 to 100.
 *
 * Only fields present on both sides count: score = earned / available * 100,
 * minus penalties. A missing attribute therefore lowers nothing, and the same
 * code works for AD, LDAP, JDBC, SCIM and so on.
 *
 *   Weights   : employee ID 30, email/UPN 25, username 20, display name 15,
 *               first + last name 5, organisation 5
 *   Penalties : employee ID conflict 40, service account 25, admin account 20,
 *               test account 15, no strong identifier 10
 *   Caps      : thin evidence, 5 below matchThreshold; a single signal, 94
 *
 * Do not use web classes here. The approval workflow scores the match again
 * before linking, and it can run where there are none (iiq console, a task
 * server). Loading the REST resource there throws NoClassDefFoundError, which
 * would refuse every approval.
 */
public class MatchEngine {

    private static final Logger log = Logger.getLogger("com.orphancorrelator.plugin.correlator.MatchEngine");

    static final String PLUGIN_NAME = "OrphanCorrelator";

    /** Where plugin setting values come from. */
    public interface Settings {
        String get(String key);
    }

    private final Settings settings;

    /** Uses the installed plugin's settings. Works outside a REST request. */
    public MatchEngine() {
        this(new Settings() {
            public String get(String key) {
                return PluginBaseHelper.getSettingString(PLUGIN_NAME, key);
            }
        });
    }

    public MatchEngine(Settings settings) {
        this.settings = settings;
    }

    // ---- Account attributes ----
    // Each setting is a comma-separated list. The first attribute with a value is
    // used. The defaults cover common AD, LDAP, JDBC and SCIM names.
    static final String SETTING_EMAIL_ATTRS   = "emailAccountAttributes";
    static final String SETTING_UPN_ATTRS     = "upnAccountAttributes";
    static final String SETTING_LOGIN_ATTRS   = "loginAccountAttributes";
    static final String SETTING_FIRST_ATTRS   = "firstNameAccountAttributes";
    static final String SETTING_LAST_ATTRS    = "lastNameAccountAttributes";
    static final String SETTING_DISPLAY_ATTRS = "displayNameAccountAttributes";
    static final String SETTING_EMPID_ATTRS   = "employeeIdAccountAttributes";
    static final String SETTING_DEPT_ATTRS    = "departmentAccountAttributes";
    static final String SETTING_COMPANY_ATTRS = "companyAccountAttributes";
    static final String SETTING_MANAGER_ATTRS = "managerAccountAttributes";
    static final String SETTING_SERVICE_PATTS = "serviceAccountPatterns";
    static final String SETTING_ADMIN_PATTS   = "adminAccountPatterns";
    static final String SETTING_TEST_PATTS    = "testAccountPatterns";
    static final String SETTING_MAX_SCAN      = "maxScanResults";

    // ---- Identity attributes (optional) ----
    // Names of identity attributes. Blank means the signal is not used.
    static final String SETTING_ID_EMPID_ATTR   = "identityEmployeeIdAttribute";
    static final String SETTING_ID_DEPT_ATTR    = "identityDepartmentAttribute";
    static final String SETTING_ID_COMPANY_ATTR = "identityCompanyAttribute";

    // ---- Scoring ----
    static final String SETTING_CAND_LIMIT      = "candidateLimit";
    static final String SETTING_MATCH_THRESHOLD = "matchThreshold";
    static final String SETTING_GAP             = "ambiguityGap";

    static final String DEF_EMAIL_ATTRS   = "email,mail,emailAddress,email_address,workEmail";
    static final String DEF_UPN_ATTRS      = "userPrincipalName,upn,onPremisesUserPrincipalName";
    static final String DEF_LOGIN_ATTRS    = "accountName,sAMAccountName,uid,userName,user_name,userid,login,user,cn,onPremisesSamAccountName";
    static final String DEF_FIRST_ATTRS    = "firstname,firstName,first_name,givenName,givenname,fname";
    static final String DEF_LAST_ATTRS     = "lastname,lastName,last_name,sn,surname,familyName,lname";
    static final String DEF_DISPLAY_ATTRS  = "displayName,displayname,fullName,fullname,full_name,name,cn";
    static final String DEF_EMPID_ATTRS    = "employeeID,employeeId,employeeNumber,employee_number,emp_no,staff_number,personnelNumber";
    static final String DEF_DEPT_ATTRS     = "department,dept,departmentName";
    static final String DEF_COMPANY_ATTRS  = "company,companyName,organisation,organization,org";
    static final String DEF_MANAGER_ATTRS  = "manager,managerName,manager_email,managerEmail";
    static final String DEF_SERVICE_PATTS  = "svc,sa,bot,service,system,slack,app,batch,robot,integration,api,daemon,noreply";
    static final String DEF_ADMIN_PATTS    = "admin,adm,priv,pua,pa,elevated,root,superuser,sudo";
    static final String DEF_TEST_PATTS     = "test,tst,qa,uat,demo,sample,dummy,training,sandbox";

    /**
     * Score one identity against an orphan link, as scan() does.
     *
     * @return null if the score cannot be computed. Callers must then refuse.
     */
    ScoreCard recomputeScore(SailPointContext ctx, Link orphan, Identity target) {
        try {
            if (orphan == null || target == null) { return null; }
            String nativeId = orphan.getNativeIdentity();
            String dn = firstNonEmpty(attr(orphan, "distinguishedName"), nativeId);

            String acctEmail   = firstAccountValue(orphan, setting(SETTING_EMAIL_ATTRS,   DEF_EMAIL_ATTRS));
            String acctUpn     = firstAccountValue(orphan, setting(SETTING_UPN_ATTRS,     DEF_UPN_ATTRS));
            String acctLogin   = firstAccountValue(orphan, setting(SETTING_LOGIN_ATTRS,   DEF_LOGIN_ATTRS));
            if (Util.isNullOrEmpty(acctLogin)) { acctLogin = cnFromDn(dn); }
            String acctFirst   = firstAccountValue(orphan, setting(SETTING_FIRST_ATTRS,   DEF_FIRST_ATTRS));
            String acctLast    = firstAccountValue(orphan, setting(SETTING_LAST_ATTRS,    DEF_LAST_ATTRS));
            String acctDisplay = firstAccountValue(orphan, setting(SETTING_DISPLAY_ATTRS, DEF_DISPLAY_ATTRS));
            String acctEmpId   = firstAccountValue(orphan, setting(SETTING_EMPID_ATTRS,   DEF_EMPID_ATTRS));
            String acctDept    = firstAccountValue(orphan, setting(SETTING_DEPT_ATTRS,    DEF_DEPT_ATTRS));
            String acctCompany = firstAccountValue(orphan, setting(SETTING_COMPANY_ATTRS, DEF_COMPANY_ATTRS));
            String acctManager = firstAccountValue(orphan, setting(SETTING_MANAGER_ATTRS, DEF_MANAGER_ATTRS));

            String svcKey = firstNonEmpty(acctLogin, nativeId);
            boolean isService = looksLikeServiceAccount(svcKey);
            boolean isAdmin   = looksLikeAdminAccount(svcKey);
            boolean isTest    = looksLikeTestAccount(svcKey);

            String idEmpAttr  = trimToNull(settings.get(SETTING_ID_EMPID_ATTR));
            String idDeptAttr = trimToNull(settings.get(SETTING_ID_DEPT_ATTR));
            String idCompAttr = trimToNull(settings.get(SETTING_ID_COMPANY_ATTR));

            return scoreCandidate(target, acctEmail, acctUpn, acctLogin, acctDisplay,
                    acctFirst, acctLast, acctEmpId, acctDept, acctCompany, acctManager,
                    idEmpAttr, idDeptAttr, idCompAttr, isService, isAdmin, isTest);
        } catch (Exception ex) {
            log.warn("MatchEngine: server-side score recompute failed for ["
                    + ApprovalGuard.clean(orphan != null ? orphan.getNativeIdentity() : "?") + "]. " + ApprovalGuard.clean(ex.getMessage()));
            return null;
        }
    }

    /** A score computed on the server for one account/identity pairing. */
    public static final class Verification {
        public final int score;
        public final String reasons;

        Verification(int score, String reasons) {
            this.score = score;
            this.reasons = reasons;
        }
    }

    /** Null if the score cannot be computed. Callers must then refuse. */
    public Verification verifyMatch(SailPointContext ctx, Link orphan, Identity target) {
        ScoreCard card = recomputeScore(ctx, orphan, target);
        return (card == null) ? null : new Verification(card.score, joinCsv(card.reasons));
    }

    public int matchThreshold() {
        return settingInt(SETTING_MATCH_THRESHOLD, 70);
    }

    // ----------------------- scoring ----------------------------------------

    /** The result for one candidate. */
    static class ScoreCard {
        String id, name, displayName, email;
        int score;
        boolean cappedByFloor;
        boolean inactive;   // shown as a warning, does not lower the score
        List<String> reasons = new ArrayList<String>();
    }

    ScoreCard scoreCandidate(Identity id,
            String acctEmail, String acctUpn, String acctLogin, String acctDisplay,
            String acctFirst, String acctLast, String acctEmpId, String acctDept,
            String acctCompany, String acctManager,
            String idEmpAttr, String idDeptAttr, String idCompAttr,
            boolean isService, boolean isAdmin, boolean isTest) {

        ScoreCard sc = new ScoreCard();
        sc.id          = id.getId();
        sc.name        = id.getName();
        sc.displayName = id.getDisplayName();
        sc.email       = id.getEmail();

        double earned = 0, available = 0, penalty = 0, usernameEarned = 0;
        boolean strong = false;

        // Employee ID (30). Leading zeros and separators may differ. The penalty
        // applies only if both sides have digits and the numbers differ.
        String idEmp = (idEmpAttr != null) ? idAttr(id, idEmpAttr) : null;
        double empIdEarned = 0;
        if (!Util.isNullOrEmpty(acctEmpId) && !Util.isNullOrEmpty(idEmp)) {
            available += 30;
            if (StringMatch.normId(acctEmpId).equals(StringMatch.normId(idEmp))) {
                earned += 30; empIdEarned = 30; strong = true; sc.reasons.add("Employee ID exact match");
            } else {
                String digitsA = acctEmpId.replaceAll("[^0-9]", "").replaceFirst("^0+", "");
                String digitsB = idEmp.replaceAll("[^0-9]", "").replaceFirst("^0+", "");
                if (!digitsA.isEmpty() && digitsA.equals(digitsB)) {
                    // Same number, different formatting ("00123" vs "EMP-123").
                    earned += 25; empIdEarned = 25; strong = true;
                    sc.reasons.add("Employee ID match (formatting differs)");
                } else if (!digitsA.isEmpty() && !digitsB.isEmpty()) {
                    penalty += 40; sc.reasons.add("Employee ID is different (penalty applied)");
                }
                // If one side has no digits it is neither a match nor a conflict.
            }
        }

        // Email / UPN (25)
        String idEmail = id.getEmail();
        double emailEarned = 0;
        if ((!Util.isNullOrEmpty(acctEmail) || !Util.isNullOrEmpty(acctUpn)) && !Util.isNullOrEmpty(idEmail)) {
            available += 25;
            double e = emailScore(acctEmail, acctUpn, idEmail, sc);
            earned += e;
            emailEarned = e;
            if (e >= 20) { strong = true; }
        }

        // Username (20)
        String idName = id.getName();
        if (!Util.isNullOrEmpty(acctLogin) && !Util.isNullOrEmpty(idName)) {
            available += 20;
            double u = usernameScore(acctLogin, idName, sc);
            earned += u;
            usernameEarned = u;
            if (u >= 20) { strong = true; }
        }

        // Display name (15)
        String idDisplay = id.getDisplayName();
        double displayEarned = 0;
        if (!Util.isNullOrEmpty(acctDisplay) && !Util.isNullOrEmpty(idDisplay)) {
            available += 15;
            displayEarned = displayScore(acctDisplay, idDisplay, id.getFirstname(), id.getLastname(), sc);
            earned += displayEarned;
        }

        // First + last (5)
        boolean acctHasName = !Util.isNullOrEmpty(acctFirst) || !Util.isNullOrEmpty(acctLast);
        boolean idHasName   = !Util.isNullOrEmpty(id.getFirstname()) || !Util.isNullOrEmpty(id.getLastname());
        double firstLastEarned = 0;
        if (acctHasName && idHasName) {
            available += 5;
            firstLastEarned = firstLastScore(acctFirst, acctLast, id.getFirstname(), id.getLastname(), sc);
            earned += firstLastEarned;
        }

        // Organisation (5)
        String idDept = (idDeptAttr != null) ? idAttr(id, idDeptAttr) : null;
        String idComp = (idCompAttr != null) ? idAttr(id, idCompAttr) : null;
        String idMgr  = (id.getManager() != null)
                ? firstNonEmpty(id.getManager().getDisplayName(), id.getManager().getName(), id.getManager().getEmail())
                : null;
        // Each field counts only if both sides have it.
        double orgEarned = 0;
        if (!Util.isNullOrEmpty(acctManager) && !Util.isNullOrEmpty(idMgr)) {
            available += 2;
            if (StringMatch.normName(acctManager).equals(StringMatch.normName(idMgr))) {
                earned += 2; orgEarned += 2; sc.reasons.add("Same manager");
            }
        }
        if (!Util.isNullOrEmpty(acctDept) && !Util.isNullOrEmpty(idDept)) {
            available += 2;
            if (StringMatch.normName(acctDept).equals(StringMatch.normName(idDept))) {
                earned += 2; orgEarned += 2; sc.reasons.add("Same department");
            }
        }
        if (!Util.isNullOrEmpty(acctCompany) && !Util.isNullOrEmpty(idComp)) {
            available += 1;
            if (StringMatch.normName(acctCompany).equals(StringMatch.normName(idComp))) {
                earned += 1; orgEarned += 1; sc.reasons.add("Same company");
            }
        }

        // Not a penalty: the account may well belong to someone who has left, and
        // the reviewer needs to see that.
        if (id.isInactive()) {
            sc.inactive = true;
            sc.reasons.add("Identity is inactive (likely a leaver's account)");
        }

        // Penalties
        if (isService) { penalty += 25; }
        if (isAdmin)   { penalty += 20; }
        if (isTest)    { penalty += 15; }   // a test account can still belong to a person
        if (!strong)   { penalty += 10; }

        double base = (available > 0) ? (earned / available * 100.0) : 0.0;
        double finalScore = base - penalty;

        // Thin evidence: with no strong identifier and few fields to compare, stay
        // below matchThreshold whatever it is set to.
        int thinCap = settingInt(SETTING_MATCH_THRESHOLD, 70) - 5;
        if (thinCap < 0) { thinCap = 0; }
        if (!strong && available < 40 && finalScore > thinCap) {
            finalScore = thinCap; sc.cappedByFloor = true;
        }
        // A username that matches with nothing else to support it is capped at 94,
        // because different people can share one. If the email's local part is the
        // login, the two are the same string and do not support each other.
        boolean emailIsLogin = !Util.isNullOrEmpty(acctLogin)
                && StringMatch.normLogin(firstNonEmpty(acctEmail, acctUpn)).equals(StringMatch.normLogin(acctLogin))
                && !StringMatch.normLogin(firstNonEmpty(acctEmail, acctUpn)).isEmpty();
        double corroboratingEarned = earned - usernameEarned - (emailIsLogin ? emailEarned : 0.0);
        boolean corroborated = corroboratingEarned > 0.0;
        if (usernameEarned >= 20 && !corroborated && finalScore > 94) {
            finalScore = 94;
            sc.reasons.add("Username-only match, capped at 94 (no other signal agrees)");
        }

        // One kind of evidence is not enough for a score above 94.
        int signalCategories = 0;
        if (empIdEarned     > 0) { signalCategories++; }
        if (emailEarned     > 0) { signalCategories++; }
        if (usernameEarned  > 0) { signalCategories++; }
        if (displayEarned   > 0) { signalCategories++; }
        if (firstLastEarned > 0) { signalCategories++; }
        if (orgEarned       > 0) { signalCategories++; }
        // Same string, so one signal.
        if (emailIsLogin && emailEarned > 0 && usernameEarned > 0) { signalCategories--; }
        if (signalCategories == 1 && finalScore > 94) {
            finalScore = 94;
            sc.reasons.add("Single-signal match, capped at 94");
        }

        if (finalScore > 100) { finalScore = 100; }
        if (finalScore < 0)   { finalScore = 0; }

        sc.score = (int) Math.round(finalScore);
        return sc;
    }

    /** Email/UPN signal (max 25). */
    private double emailScore(String acctEmail, String acctUpn, String idEmail, ScoreCard sc) {
        String ie = idEmail.trim().toLowerCase();
        if (!Util.isNullOrEmpty(acctEmail) && acctEmail.trim().toLowerCase().equals(ie)) {
            sc.reasons.add("Email exact match"); return 25;
        }
        if (!Util.isNullOrEmpty(acctUpn) && acctUpn.trim().toLowerCase().equals(ie)) {
            sc.reasons.add("UPN equals identity email"); return 23;
        }
        String idLocal   = StringMatch.emailLocalPart(idEmail);
        String acctLocal = firstNonEmpty(StringMatch.emailLocalPart(acctEmail), StringMatch.emailLocalPart(acctUpn));
        if (!Util.isNullOrEmpty(acctLocal) && !Util.isNullOrEmpty(idLocal)) {
            if (acctLocal.equals(idLocal)) { sc.reasons.add("Email local-part exact match"); return 20; }
            double jw = StringMatch.jaroWinkler(StringMatch.normLogin(acctLocal), StringMatch.normLogin(idLocal));
            if (jw >= 0.90) { sc.reasons.add("Email local-part strong fuzzy match"); return 10 + (jw - 0.90) / 0.10 * 8; }
        }
        return 0;
    }

    /** Username signal (max 20). */
    private double usernameScore(String acctLogin, String idName, ScoreCard sc) {
        String a = StringMatch.normLogin(acctLogin);
        String b = StringMatch.normLogin(idName);
        if (a.isEmpty() || b.isEmpty()) { return 0; }
        if (a.equals(b)) { sc.reasons.add("Username exact (normalized) match"); return 20; }
        double sim = Math.max(StringMatch.jaroWinkler(a, b), StringMatch.levenshteinRatio(a, b));
        if (sim >= 0.93) { sc.reasons.add("Username very strong fuzzy match"); return 16 + (sim - 0.93) / 0.07 * 3; }
        if (sim >= 0.85) { sc.reasons.add("Username medium fuzzy match");      return 10 + (sim - 0.85) / 0.08 * 5; }
        if (sim >= 0.70) { sc.reasons.add("Username weak fuzzy match");        return  1 + (sim - 0.70) / 0.15 * 8; }
        return 0;
    }

    /** Display-name signal (max 15). Name order does not matter. */
    private double displayScore(String acctDisplay, String idDisplay, String idFirst,
                                String idLast, ScoreCard sc) {
        String ad = StringMatch.normName(acctDisplay);
        List<String> idForms = new ArrayList<String>();
        if (!Util.isNullOrEmpty(idDisplay)) { idForms.add(StringMatch.normName(idDisplay)); }
        if (!Util.isNullOrEmpty(idFirst) && !Util.isNullOrEmpty(idLast)) {
            idForms.add(StringMatch.normName(idFirst + " " + idLast));
        }
        boolean token = false; double bestSim = 0;
        for (String f : idForms) {
            if (ad.equals(f)) { sc.reasons.add("Display name exact match"); return 15; }
            if (StringMatch.tokenSetRatio(acctDisplay, f) >= 1.0) { token = true; }
            bestSim = Math.max(bestSim, StringMatch.jaroWinkler(ad.replace(" ", ""), f.replace(" ", "")));
        }
        if (token)           { sc.reasons.add("Display name token match");        return 14; }
        if (bestSim >= 0.85) { sc.reasons.add("Display name strong fuzzy match"); return 10 + (bestSim - 0.85) / 0.10 * 2; }
        if (bestSim >= 0.70) { sc.reasons.add("Display name partial match");      return  5 + (bestSim - 0.70) / 0.15 * 4; }
        return 0;
    }

    /** First/last-name signal (max 5). */
    private double firstLastScore(String af, String al, String idf, String idl, ScoreCard sc) {
        // "Bob" and "Robert" count as equal.
        boolean fMatch = !Util.isNullOrEmpty(af) && !Util.isNullOrEmpty(idf)
                && (StringMatch.normName(af).equals(StringMatch.normName(idf))
                    || StringMatch.canonicalFirstName(af).equals(StringMatch.canonicalFirstName(idf)));
        boolean lMatch = !Util.isNullOrEmpty(al) && !Util.isNullOrEmpty(idl)
                && StringMatch.normName(al).equals(StringMatch.normName(idl));
        if (fMatch && lMatch) { sc.reasons.add("First + last name match"); return 5; }
        if (lMatch)           { sc.reasons.add("Last name match");        return 3; }
        if (fMatch)           { sc.reasons.add("First name match");       return 2; }
        double f = (!Util.isNullOrEmpty(af) && !Util.isNullOrEmpty(idf))
                ? StringMatch.jaroWinkler(StringMatch.normLogin(af), StringMatch.normLogin(idf)) : 0;
        double l = (!Util.isNullOrEmpty(al) && !Util.isNullOrEmpty(idl))
                ? StringMatch.jaroWinkler(StringMatch.normLogin(al), StringMatch.normLogin(idl)) : 0;
        if (f >= 0.9 && l >= 0.9) { sc.reasons.add("First/last fuzzy match"); return 4; }
        if (f >= 0.9 || l >= 0.9) { return 1; }
        return 0;
    }

    /** A Link attribute as text, or null. */
    String attr(Link l, String name) {
        Object v = (l != null) ? l.getAttribute(name) : null;
        return (v != null) ? v.toString().trim() : null;
    }

    /** The first non-empty value among a comma-separated list of attributes. */
    String firstAccountValue(Link l, String csv) {
        if (Util.isNullOrEmpty(csv)) { return null; }
        for (String name : csv.split(",")) {
            name = name.trim();
            if (name.isEmpty()) { continue; }
            String v = "nativeIdentity".equals(name) ? l.getNativeIdentity() : attr(l, name);
            if (!Util.isNullOrEmpty(v)) { return v.trim(); }
        }
        return null;
    }

    /** A plugin setting, or the default if it is not set. */
    String setting(String key, String def) {
        String v = settings.get(key);
        return Util.isNullOrEmpty(v) ? def : v;
    }

    /** The first argument that is not empty. */
    String firstNonEmpty(String... vals) {
        if (vals != null) {
            for (String v : vals) { if (!Util.isNullOrEmpty(v)) { return v; } }
        }
        return null;
    }

    /** The first value of a DN: "CN=foo,OU=..." gives "foo". */
    String cnFromDn(String dn) {
        if (Util.isNullOrEmpty(dn)) { return null; }
        String first = dn.split(",")[0];
        int eq = first.indexOf('=');
        return (eq >= 0) ? first.substring(eq + 1).trim() : first.trim();
    }

    /** A numeric plugin setting, or the default if it is missing or invalid. */
    int settingInt(String key, int def) {
        try {
            String v = settings.get(key);
            if (!Util.isNullOrEmpty(v)) { return Integer.parseInt(v.trim()); }
        } catch (NumberFormatException nfe) {
            log.warn("MatchEngine: invalid int setting [" + key + "]; using " + def);
        }
        return def;
    }

    /** Trimmed text, or null if blank. */
    String trimToNull(String s) {
        if (s == null) { return null; }
        s = s.trim();
        return s.isEmpty() ? null : s;
    }

    /** An Identity attribute as text, or null. */
    String idAttr(Identity id, String name) {
        if (id == null || Util.isNullOrEmpty(name)) { return null; }
        Object v = id.getAttribute(name);
        return (v != null) ? v.toString().trim() : null;
    }

    /** Comma-separated text. */
    String joinCsv(List<String> items) {
        if (items == null || items.isEmpty()) { return ""; }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) { sb.append(", "); }
            sb.append(items.get(i));
        }
        return sb.toString();
    }

    /**
     * True if a whole token of the name equals one of the patterns. The name is
     * split at every character that is not a letter or digit, so "sa" matches the
     * account "sa" and "sa-backup" but not "sam.payne". A pattern that is run
     * together with other text ("svcbackup") is missed; add it as its own pattern.
     */
    private boolean nameHasPattern(String key, String patternsCsv) {
        if (Util.isNullOrEmpty(key) || Util.isNullOrEmpty(patternsCsv)) { return false; }
        String[] toks = key.toLowerCase().split("[^a-z0-9]+");
        java.util.Set<String> tokens = new java.util.HashSet<String>(java.util.Arrays.asList(toks));
        for (String p : patternsCsv.split(",")) {
            p = p.trim().toLowerCase();
            if (!p.isEmpty() && tokens.contains(p)) { return true; }
        }
        return false;
    }

    boolean looksLikeServiceAccount(String key) {
        return nameHasPattern(key, setting(SETTING_SERVICE_PATTS, DEF_SERVICE_PATTS));
    }

    boolean looksLikeAdminAccount(String key) {
        return nameHasPattern(key, setting(SETTING_ADMIN_PATTS, DEF_ADMIN_PATTS));
    }

    boolean looksLikeTestAccount(String key) {
        return nameHasPattern(key, setting(SETTING_TEST_PATTS, DEF_TEST_PATTS));
    }
}
