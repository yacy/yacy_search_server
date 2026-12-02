// This file is part of YaCy and is licensed under the GNU GPL version 2 or later.
"use strict";

// Run user-supplied expressions off the UI thread. The caller terminates this worker
// on cancellation or timeout. Only the collected document IDs and URLs cross this boundary.
function matchURLs({ rows, filter, prefer }) {
    const required = filter ? new RegExp("^(?:" + filter + ")$") : null;
    const preferred = prefer ? new RegExp(prefer) : null;
    const first = [],
        rest = [];
    for (const [id, url] of rows) {
        if (!required || required.test(url)) (preferred && preferred.test(url) ? first : rest).push(id);
    }
    return first.concat(rest);
}
if (typeof self !== "undefined")
    self.onmessage = (event) => {
        try {
            self.postMessage({ ids: matchURLs(event.data) });
        } catch (error) {
            self.postMessage({ error: error.message });
        }
    };
if (typeof module !== "undefined") module.exports = { matchURLs };
