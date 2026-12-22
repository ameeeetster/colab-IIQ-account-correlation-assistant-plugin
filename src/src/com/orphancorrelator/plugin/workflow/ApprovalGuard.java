package com.orphancorrelator.plugin.workflow;

import com.orphancorrelator.plugin.correlator.MatchEngine;
import sailpoint.api.SailPointContext;
import sailpoint.object.Application;
import sailpoint.object.AuditEvent;
import sailpoint.object.Capability;
import sailpoint.object.Filter;
import sailpoint.object.Identity;
import sailpoint.object.Link;
import sailpoint.object.QueryOptions;
import sailpoint.tools.GeneralException;
import sailpoint.tools.Util;

import org.apache.log4j.Logger;

import java.util.Collection;
import java.util.Iterator;
import java.util.List;

/**
 * The rules an orphan correlation must satisfy. The REST endpoints and
 * Workflow-OrphanCorrelationApproval both use this class, so that the direct and
 * the approval path cannot drift apart.
 *
 * manifest.xml lists this package under scriptPackages, which is what lets the
 * workflow call it. Everything public here can be called from any BeanShell
 * rule, so keep it small.
 */
public final class ApprovalGuard {

    /** Right needed to request approval for a match below matchThreshold. */
    public static final String OVERRIDE_RIGHT = "OverrideOrphanMatchThreshold";

    /** Longest override reason accepted. Must fit in an audit note. */
    public static final int MAX_REASON = 300;

    /** AuditEvent.string3 holds 450 characters. Saving a longer value fails. */
    private static final int MAX_AUDIT_NOTE = 450;

    private static final Logger log = Logger.getLogger("com.orphancorrelator.plugin.workflow.ApprovalGuard");

    private static final String SYSTEM_ADMIN = "spadmin";

    private ApprovalGuard() {
    }

    // ------------------------------------------------------------ logging ----

    /**
     * Make a value safe to write to a log: control characters and Unicode line
     * separators become '_' so it cannot start a new line, and it is truncated.
     */
    public static String clean(Object value) {
        if (value == null) { return "null"; }
        String s = String.valueOf(value).replaceAll("[\\p{Cc}\\u2028\\u2029]", "_");
        return (s.length() > 128) ? s.substring(0, 128) + "...(truncated)" : s;
    }

    /** Account and identity names are not case sensitive on every database. */
    public static boolean sameName(String a, String b) {
        return a != null && b != null && a.equalsIgnoreCase(b);
    }

    // ---------------------------------------------------------- audit log ----

    /**
     * Write one AuditEvent. Values are cut to their column size, because the
     * database rejects the whole record otherwise and a long comment would then
     * leave no trace of the action. A note that had to be cut is also stored
     * in full as the event attribute "fullNote".
     *
     * @return false if the event could not be saved. The failure is logged.
     */
    public static boolean audit(SailPointContext ctx, String source, String action, String account,
                                String appName, String identityName, Object score, String note) {
        AuditEvent ev = new AuditEvent();
        try {
            ev.setSource(cut(Util.isNullOrEmpty(source) ? "OrphanCorrelator" : source, 128));
            ev.setAction(action);
            ev.setTarget(cut(account, 255));
            ev.setApplication(cut(appName, 128));
            ev.setString1(cut(identityName, 450));
            ev.setString2(score == null ? null : cut(String.valueOf(score), 450));
            ev.setString3(cut(note, MAX_AUDIT_NOTE));
            if (note != null && note.length() > MAX_AUDIT_NOTE) {
                ev.setAttribute("fullNote", cut(note, 10000));
            }
            ctx.saveObject(ev);
            ctx.commitTransaction();
            return true;
        } catch (Exception ex) {
            log.error("ApprovalGuard: audit event [" + clean(action) + "] for [" + clean(account)
                      + "] could not be saved. " + clean(ex.getMessage()));
            // Otherwise the failed event stays in the session and breaks the next commit.
            try { ctx.rollbackTransaction(); } catch (Exception ignore) {}
            try { ctx.decache(ev); } catch (Exception ignore) {}
            return false;
        }
    }

    private static String cut(String s, int max) {
        return (s == null || s.length() <= max) ? s : s.substring(0, max - 3) + "...";
    }

    // ------------------------------------------------------- orphan guards ----

    public static Link findLink(SailPointContext ctx, String nativeIdentity, String appName)
            throws GeneralException {
        QueryOptions qo = new QueryOptions();
        qo.addFilter(Filter.eq("nativeIdentity", nativeIdentity));
        qo.addFilter(Filter.eq("application.name", appName));
        Iterator<Link> it = ctx.search(Link.class, qo);
        try {
            return (it != null && it.hasNext()) ? it.next() : null;
        } finally {
            Util.flushIterator(it);
        }
    }

    /** Why this account may not be re-pointed, or null if it may. */
    public static String orphanProblem(SailPointContext ctx, Link link, String nativeIdentity,
                                       String appName) throws GeneralException {
        if (link == null) {
            return "Link not found: " + nativeIdentity + " on " + appName;
        }
        Application app = ctx.getObjectByName(Application.class, appName);
        if (app != null && app.isAuthoritative()) {
            return "Cannot correlate on authoritative application [" + appName + "].";
        }
        Identity owner = link.getIdentity();
        if (owner == null || owner.isCorrelated()) {
            return "Account [" + nativeIdentity + "] is not an uncorrelated orphan; refusing to re-point.";
        }
        return null;
    }

    // ------------------------------------------------------ approval owner ----

    /** Who will own the manager-approval work item. */
    public static final class Owner {
        public final String name;
        public final String display;
        /** "manager", "workgroup" or "spadmin". */
        public final String kind;
        /** For "spadmin": why the workgroup was not used. */
        public final String note;

        private Owner(String name, String display, String kind, String note) {
            this.name = name;
            this.display = display;
            this.kind = kind;
            this.note = note;
        }
    }

    /**
     * The first approver who is not the requester: an active manager (up to two
     * levels), then the fallback workgroup (unless the requester belongs to it,
     * because members can action its work items), then spadmin.
     *
     * @return null when nobody qualifies. Callers must then refuse: an approval
     *         with no owner is completed by IdentityIQ without anyone seeing it.
     */
    public static Owner resolveOwner(SailPointContext ctx, Identity matched, String requester,
                                     String fallbackGroup) throws GeneralException {
        if (Util.isNullOrEmpty(requester)) { return null; }

        Identity mgr = (matched != null) ? matched.getManager() : null;
        for (int level = 0; mgr != null && level < 2; level++, mgr = mgr.getManager()) {
            if (!mgr.isInactive() && !sameName(mgr.getName(), requester)) {
                String display = Util.isNullOrEmpty(mgr.getDisplayName()) ? mgr.getName() : mgr.getDisplayName();
                return new Owner(mgr.getName(), display, "manager", null);
            }
        }

        String note = "does not exist";
        Identity group = Util.isNullOrEmpty(fallbackGroup)
                ? null : ctx.getObjectByName(Identity.class, fallbackGroup);
        if (group != null) {
            Identity me = ctx.getObjectByName(Identity.class, requester);
            if (me != null && !sameName(group.getName(), requester) && !isMember(me, group)) {
                return new Owner(group.getName(), group.getName() + " (approver workgroup)", "workgroup", null);
            }
            note = "includes you";
        }

        if (!sameName(SYSTEM_ADMIN, requester)
                && ctx.getObjectByName(Identity.class, SYSTEM_ADMIN) != null) {
            return new Owner(SYSTEM_ADMIN, SYSTEM_ADMIN + " (system administrator)", "spadmin", note);
        }
        return null;
    }

    private static boolean isMember(Identity person, Identity group) {
        List<Identity> groups = person.getWorkgroups();
        if (groups != null) {
            for (Identity g : groups) {
                if (g != null && sameName(g.getName(), group.getName())) { return true; }
            }
        }
        return false;
    }

    // ------------------------------------------------------ match quality ----

    /** True if this identity may request approval below the match threshold. */
    public static boolean mayOverride(Identity who) {
        if (who == null) { return false; }
        Identity.CapabilityManager manager = who.getCapabilityManager();
        Collection<String> rights = manager.getEffectiveFlattenedRights();
        if (rights != null && rights.contains(OVERRIDE_RIGHT)) { return true; }
        return Capability.hasSystemAdministrator(manager.getEffectiveCapabilities());
    }

    /** Result of {@link #check}. {@code problem} is null when everything passes. */
    public static final class Check {
        public String problem;
        public Link link;
        public Identity target;
        public MatchEngine.Verification match;
        public int threshold;
        public boolean belowThreshold;
        /** Set only when the threshold was legitimately overridden. */
        public String overrideReason;

        private Check refuse(String why) {
            problem = why;
            return this;
        }
    }

    /**
     * Check the account, the target identity, and the score against the threshold.
     * Anything that cannot be established is a refusal.
     */
    public static Check check(MatchEngine engine, SailPointContext ctx,
                              String nativeIdentity, String appName, String identityName,
                              String requester, String overrideReason) throws GeneralException {
        Check c = new Check();
        if (Util.isNullOrEmpty(nativeIdentity) || Util.isNullOrEmpty(appName)
                || Util.isNullOrEmpty(identityName)) {
            return c.refuse("nativeIdentity, applicationName and identityName are required");
        }
        Identity me = Util.isNullOrEmpty(requester)
                ? null : ctx.getObjectByName(Identity.class, requester);
        if (me == null) {
            return c.refuse("The requesting user could not be identified.");
        }

        c.link = findLink(ctx, nativeIdentity, appName);
        String problem = orphanProblem(ctx, c.link, nativeIdentity, appName);
        if (problem != null) { return c.refuse(problem); }

        c.target = ctx.getObjectByName(Identity.class, identityName);
        if (c.target == null) {
            return c.refuse("Identity not found: " + identityName);
        }
        if (!c.target.isCorrelated()) {
            return c.refuse("Target identity [" + identityName + "] is not correlated.");
        }

        c.match = engine.verifyMatch(ctx, c.link, c.target);
        if (c.match == null) {
            return c.refuse("The match score could not be verified on the server, so the request"
                    + " was refused. Re-run the scan and try again.");
        }

        c.threshold = engine.matchThreshold();
        if (c.match.score >= c.threshold) { return c; }

        c.belowThreshold = true;
        String below = "Verified match score " + c.match.score + "/100 is below the threshold of "
                + c.threshold + "/100.";
        if (!mayOverride(me)) {
            return c.refuse(below + " Requesting approval anyway needs the right '" + OVERRIDE_RIGHT + "'.");
        }
        String reason = (overrideReason == null) ? "" : overrideReason.trim();
        if (reason.length() == 0) {
            return c.refuse(below + " Give a reason to request approval anyway.");
        }
        if (reason.length() > MAX_REASON) {
            return c.refuse("The override reason is longer than " + MAX_REASON + " characters.");
        }
        c.overrideReason = reason.replaceAll("[\\p{Cc}\\u2028\\u2029]+", " ");
        return c;
    }

    // ---------------------------------------------------- workflow entries ----

    /**
     * All checks the workflow makes, before it creates a work item and again just
     * before it links. They are repeated because a workflow can be launched
     * without the REST endpoint, and data can change while an approval waits.
     *
     * @return the reason to refuse, or null.
     */
    public static String refusal(SailPointContext ctx, String nativeIdentity, String appName,
                                 String identityName, String requester, String overrideReason,
                                 String approvalTarget, String fallbackGroup) throws GeneralException {
        Check c = check(new MatchEngine(), ctx, nativeIdentity, appName,
                identityName, requester, overrideReason);
        if (c.problem != null) { return c.problem; }

        boolean asksIdentity = "identity".equals(approvalTarget) || "both".equals(approvalTarget);
        if (asksIdentity && sameName(c.target.getName(), requester)) {
            return "You cannot send an ownership confirmation to your own identity.";
        }
        if (!"identity".equals(approvalTarget)
                && resolveOwner(ctx, c.target, requester, fallbackGroup) == null) {
            return "No approver other than the requester is available for this account.";
        }
        return null;
    }

    /** Work item owner for the Manager Approval step. */
    public static String approvalOwner(SailPointContext ctx, String identityName, String requester,
                                       String fallbackGroup) throws GeneralException {
        Identity matched = Util.isNullOrEmpty(identityName)
                ? null : ctx.getObjectByName(Identity.class, identityName);
        Owner owner = resolveOwner(ctx, matched, requester, fallbackGroup);
        return (owner == null) ? null : owner.name;
    }
}
