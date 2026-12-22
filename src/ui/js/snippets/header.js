/**
 * Adds the plugin icon to the IIQ navigation bar. manifest.xml limits it to users
 * with the ViewOrphanCorrelator right.
 *
 * This runs on every IIQ page, so it must never throw or change anything else. If
 * something it needs is missing, it does nothing.
 */
(function () {
    'use strict';
    try {
        if (typeof jQuery === 'undefined' || typeof SailPoint === 'undefined'
                || !SailPoint.CONTEXT_PATH) { return; }

        var pluginPageUrl = SailPoint.CONTEXT_PATH + '/plugins/pluginPage.jsf?pn=OrphanCorrelator';

        jQuery(document).ready(function () {
            try {
                if (jQuery('.orc-nav-icon').length > 0) { return; }      // already there
                var anchor = jQuery('ul.navbar-right li:first');
                if (anchor.length === 0) { return; }                    // no navigation bar
                anchor.before(
                    '<li class="dropdown">' +
                      '<a href="' + pluginPageUrl + '"' +
                        ' tabindex="0" role="menuitem"' +
                        ' title="Orphan Account Correlator" class="orc-nav-icon">' +
                        '<i role="presentation" class="fa fa-user-times fa-lg"></i>' +
                      '</a>' +
                    '</li>'
                );
            } catch (inner) { /* leave the page alone */ }
        });
    } catch (outer) { /* leave the page alone */ }
}());
