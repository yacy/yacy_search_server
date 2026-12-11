// This file is part of YaCy and is licensed under the GNU GPL version 2 or later.
"use strict";

// Count each value once per admitted URL. A navigator retains alternatives when one
// of its own values is selected; selections in different navigators intersect.
function facetValues(hit) {
    const values = new Map(Object.entries(hit.facets || {}).map(([k, v]) => [k, new Set(v)]));
    const url = resultURL(hit.url);
    if (url) {
        values.set("hosts", new Set([url.hostname]));
        values.set("protocol", new Set([url.protocol.slice(0, -1)]));
        const filename = url.pathname.slice(url.pathname.lastIndexOf("/") + 1);
        const dot = filename.lastIndexOf(".");
        if (dot >= 0) {
            const ext = filename.slice(dot + 1).split(";", 1)[0].toLowerCase();
            if (/^[a-z\d]+$/.test(ext)) values.set("filetype", new Set([ext]));
        }
        const namespace = url.pathname.match(/\/([^/:]+):[^/]+$/);
        if (namespace) values.set("namespace", new Set([namespace[1]]));
    }
    if (hit.language) values.set("language", new Set([hit.language]));
    if (hit.modified) values.set("year", new Set([hit.modified.slice(0, 4)]));
    for (const [key, dates] of values) {
        if (key.startsWith("year:")) values.set(key, new Set([...dates].map((date) => date.slice(0, 4))));
    }
    if (values.has("year")) values.set("year:last_modified", values.get("year"));
    if (values.has("dates"))
        values.set("year:dates_in_content_dts", new Set([...values.get("dates")].map((date) => date.slice(0, 4))));
    values.set("source", new Set(hit.sources.map((s) => (s === "local" ? "Local index" : "YaCy peers"))));
    return values;
}
function resultURL(value) {
    try {
        const url = new URL(value);
        return ["http:", "https:", "ftp:"].includes(url.protocol) && !url.username && !url.password ? url : null;
    } catch {
        return null;
    }
}
function collectView(hits, selections, order) {
    const counts = new Map(),
        rows = [];
    for (const hit of hits) {
        const values = facetValues(hit),
            missed = [];
        for (const [key, chosen] of selections) {
            if (![...chosen].some((v) => values.get(key)?.has(v))) missed.push(key);
        }
        if (!missed.length) rows.push(hit);
        if (missed.length > 1) continue;
        for (const [key, labels] of values) {
            if (missed.length && key !== missed[0]) continue;
            if (!counts.has(key)) counts.set(key, new Map());
            const group = counts.get(key);
            for (const label of labels) group.set(label, (group.get(label) || 0) + 1);
        }
    }
    if (order === "date") {
        const timestamps = new Map();
        for (const hit of rows) {
            const time = Date.parse(hit.modified);
            timestamps.set(hit.id, Number.isFinite(time) ? time : -Infinity);
        }
        rows.sort((a, b) => timestamps.get(b.id) - timestamps.get(a.id) || b.score - a.score || a.id.localeCompare(b.id));
    }
    return { rows, counts };
}
function selectionsOf(params) {
    const selected = new Map();
    for (const token of params.getAll("facet")) {
        try {
            const pair = JSON.parse(token);
            if (!Array.isArray(pair) || pair.length !== 2 || !pair.every((x) => typeof x === "string")) continue;
            if (!selected.has(pair[0])) selected.set(pair[0], new Set());
            selected.get(pair[0]).add(pair[1]);
        } catch {
            /* Ignore malformed bookmark entries. */
        }
    }
    return selected;
}
function searchPage() {
    const $ = (id) => document.getElementById(id);
    const cfg = JSON.parse(document.body.dataset.settings);
    const dateFormat = new Intl.DateTimeFormat(undefined, {
        weekday: "short",
        day: "numeric",
        month: "short",
        year: "numeric"
    });
    const el = (tag, text, cls) => {
        const n = document.createElement(tag);
        if (text != null) n.textContent = text;
        if (cls) n.className = cls;
        return n;
    };
    const link = (label, href) => {
        const a = el("a", label);
        a.href = href;
        return a;
    };
    const button = (label, fn, cls = "btn btn-default btn-xs") => {
        const b = el("button", label, cls);
        b.type = "button";
        b.addEventListener("click", fn);
        return b;
    };
    let params = new URLSearchParams(location.search),
        current = null,
        pending = null;
    let controller,
        lastRequest,
        fetching = false,
        failure = "",
        updateTimer,
        queued,
        listDomain,
        lastFacets,
        lastActiveFilters,
        lastLocations,
        lastPagination,
        playing,
        previewItems = [],
        previewIndex = 0,
        previewOrigin,
        alternatives = [];
    const cards = new Map(); // Only the current page owns DOM nodes.
    const pageImages = new Map(); // Original image URL -> metadata and all referring hits on this page.
    let galleryLayout = "pages";
    const brand = $("brand"), logo = brand.querySelector("img");
    const topbar = $("nav-search").closest("nav");
    const rootURL = new URL("../", location.href);
    const standardLarge = logo.src, standardSmall = new URL("env/grafics/YaCyLogo_60ppi.png", rootURL).href;
    function brandingURL(value) {
        if (!value) return null;
        try {
            const url = resultURL(new URL(value, rootURL).href);
            return url && url.protocol !== "ftp:" ? url.href : null;
        } catch {
            return null;
        }
    }
    let largeLogo = brandingURL(cfg.largeLogo) || standardLarge;
    let smallLogo = brandingURL(cfg.logo) || standardSmall;
    let landing;
    const pinnedSlots = new Map(); // Absolute position -> visited URL hash within this query and filter selection.
    let pageView, lastPage, lastDepth, paging = false;
    const depthKey = state => JSON.stringify([params.toString(), state.run, state.solrOffset, state.remainingPrimary]);
    const results = $("resultscontainer");
    function readingViewportTop() {
        if (!window.scrollY || !cards.size) return null;
        const top = Math.max(0, topbar.getBoundingClientRect().bottom);
        return results.getBoundingClientRect().top < top ? top : null;
    }
    let displayRun, displayObserver;
    const reported = new Set();
    // Observe the actual ranked rows (or the referring document of a gallery tile).
    // Polling, preloaded pages and background tabs do not submit crawl work.
    function observeDisplayed() {
        if (!window.IntersectionObserver) return;
        const run = current?.reportDisplayed ? current.run : null;
        displayObserver?.disconnect();
        if (run !== displayRun) {
            displayRun = run;
            reported.clear();
            displayObserver = run && new IntersectionObserver(async (entries, observer) => {
                if (displayObserver !== observer || document.hidden) return;
                const ids = new Set();
                for (const { target, isIntersecting, intersectionRect } of entries) {
                    if (!isIntersecting || !intersectionRect.width || !intersectionRect.height || !target.isConnected
                            || target.hidden || $("preview").open !== $("preview").contains(target)) continue;
                    const id = target.dataset.remoteHit;
                    if (id && !reported.has(id)) {
                        ids.add(id);
                        reported.add(id);
                    }
                }
                const hashes = [...ids];
                for (let offset = 0; offset < hashes.length; offset += 100) {
                    const batch = hashes.slice(offset, offset + 100);
                    for (let attempt = 0; displayRun === run; attempt++) {
                        try {
                            const response = await fetch("yacysearch.json", {
                                method: "POST", credentials: "same-origin", mode: "same-origin", keepalive: true,
                                referrerPolicy: "strict-origin",
                                headers: { "X-YaCy-Display": "1" },
                                body: new URLSearchParams({ run, displayed: batch.join(",") })
                            });
                            if (response.ok || (response.status >= 400 && response.status < 500)) break;
                        } catch { /* Retry a transient transport failure independently of the search. */ }
                        if (attempt === 1) {
                            if (displayRun === run) for (const hash of batch) reported.delete(hash);
                            break;
                        }
                        await new Promise((resolve) => setTimeout(resolve, 1000));
                    }
                }
            });
        }
        if (!displayObserver || document.hidden) return;
        const list = $("preview").open ? $("preview-document") : results;
        for (const node of list.querySelectorAll("[data-remote-hit]")) {
            if (!reported.has(node.dataset.remoteHit)) displayObserver.observe(node);
        }
    }
    document.addEventListener("visibilitychange", observeDisplayed);
    const scope = () => params.get("resource") || (cfg.global ? "global" : "local");
    const domain = () => params.get("contentdom") || (cfg.domains.includes("text") ? "all" : cfg.domains[0] || "all");
    const documentDomain = (kind) => kind === "text" || kind === "all";
    const size = () =>
        Math.max(
            1,
            Math.min(
                100,
                Number.parseInt(params.get("maximumRecords") || params.get("count"), 10) || cfg.pageSize || 10
            )
        );
    const query = () => (params.get("query") || params.get("search") || "").trim();
    const strict = () => params.get("strictContentDom") ?? String(cfg.strict);
    const order = () =>
        params.get("sort") || (/(?:^|\s)\/date(?:\s|$)/.test(query().replace(/"[^"]*"/g, "")) ? "date" : "rank");
    const selected = () => selectionsOf(params);
    const pressed = (parent, val) => {
        for (const b of $(parent).querySelectorAll("button")) {
            const active = b.value === val;
            b.setAttribute("aria-pressed", String(active));
            if (parent === "resource") {
                b.classList.toggle("btn-default", !active);
                b.classList.toggle("btn-warning", active && val === "global");
                b.classList.toggle("btn-success", active && val === "local");
            } else b.classList.toggle("active", active);
        }
    };
    function save(replace = false) {
        const next = new URL(location.href);
        next.search = params.toString();
        if (next.href !== location.href) history[replace ? "replaceState" : "pushState"](null, "", next);
    }
    function classicParams() {
        // Carry search options only. Result-changing actions must originate from an explicit click.
        const copy = new URLSearchParams();
        for (const k of [
            "query",
            "lr",
            "resource",
            "contentdom",
            "strictContentDom",
            "maximumRecords",
            "startRecord",
            "verify",
            "nav",
            "prefermaskfilter",
            "urlmaskfilter",
            "constraint",
            "indexof",
            "depth",
            "meanCount",
            "collection",
            "timezoneOffset",
            "auth"
        ]) {
            if (params.has(k)) copy.set(k, params.get(k));
        }
        copy.set("query", query() + (params.get("site") ? " site:" + params.get("site") : ""));
        if (order() === "date" && !copy.get("query").includes(" /date"))
            copy.set("query", copy.get("query") + " /date");
        return copy;
    }
    function choices() {
        const idle = !query();
        document.body.classList.toggle("search-idle", idle);
        const form = $("searchform");
        const enteringView = landing !== idle;
        if (!idle || enteringView) $("search").value = query();
        if (enteringView) {
            const focused = document.activeElement;
            topbar.classList.toggle("navbar-fixed-top", idle);
            topbar.classList.toggle("navbar-static-top", !idle);
            if (idle) $("home-brand").append(brand);
            else $("account").parentNode.insertBefore(brand, $("account"));
            brand.className = idle ? "yacylogo" : "navbar-brand";
            const src = idle ? largeLogo : smallLogo;
            if (logo.src !== src) logo.src = src;
            const formParent = idle ? $("home-search") : $("nav-search");
            if (form.parentElement !== formParent) formParent.append(form);
            form.classList.toggle("search", idle);
            form.classList.toggle("form-inline", idle);
            form.querySelector("fieldset").classList.toggle("maininput", idle);
            $("Enter").classList.toggle("btn-primary", idle);
            $("Enter").classList.toggle("btn-default", !idle);
            $("home-types").hidden = !idle;
            $("search").placeholder = idle ? "" : cfg.greeting || "Search the YaCy index";
            $("sidebar").classList.remove("open");
            $("filter-toggle").setAttribute("aria-expanded", "false");
            $("home-options").setAttribute("aria-expanded", "false");
            if (form.contains(focused)) focused.focus({ preventScroll: true });
            landing = idle;
        }
        for (const key of ["site", "collection", "meanCount", "constraint", "urlmaskfilter", "prefermaskfilter"]) {
            const input = $(key);
            const value = params.get(key) ?? (key === "meanCount" ? "5" : "");
            // A pre-search radio or scope change must preserve unsubmitted options.
            if (!idle || enteringView || input.defaultValue !== value) input.value = value;
            input.defaultValue = value;
        }
        $("indexof").checked = params.get("indexof") === "on";
        const lang = params.get("lr") || "";
        if (lang && !Array.from($("lang-select").options).some((o) => o.value === lang))
            $("lang-select").add(new Option(lang.replace(/^lang_/, ""), lang));
        $("lang-select").value = lang;
        if (!Array.from($("page-size").options).some((o) => Number(o.value) === size()))
            $("page-size").add(new Option(size(), size()));
        $("page-size").value = String(size());
        $("auto-rank").checked = params.get("autoRank") == null ? cfg.autoRank : params.get("autoRank") === "true";
        $("verify").value = params.get("verify") || "false";
        $("verify-note").hidden = $("verify").value === "false";
        pressed("resource", scope());
        $("resource").querySelector('[value="local"]').textContent = scope() === "local" ? "Stealth Mode" : "Privacy";
        pressed("order", order());
        pressed("strict", strict());
        for (const b of $("domains").querySelectorAll("button")) {
            b.parentElement.hidden = !cfg.domains.includes(b.dataset.domain);
            const active = b.dataset.domain === (domain() === "all" ? "text" : domain());
            b.setAttribute("aria-pressed", String(active));
            b.classList.toggle("active", active);
        }
        for (const radio of $("home-types").querySelectorAll("input")) {
            radio.parentElement.hidden = !cfg.domains.includes(radio.value);
            radio.checked = radio.value === (domain() === "all" ? "text" : domain());
        }
        const gallery = domain() === "image";
        document.body.classList.toggle("image-search", gallery);
        if (!gallery && $("preview").open) $("preview").close();
        $("media-mode").hidden = ["text", "all"].includes(domain());
        $("resource").querySelector('[value="global"]').disabled = !cfg.global;
        $("classic").href = "../yacysearch.html?" + classicParams();
        $("file-search").href = "../yacyinteractive.html?" + new URLSearchParams({ handover: query() });
        const login = new URLSearchParams(params);
        login.set("auth", "");
        $("login").href = "yacysearch.html?" + login;
        $("classic-options").href = "../index.html?searchoptions=1&former=" + encodeURIComponent(query());
        $("feed").hidden = !query() || !!classicOption();
        $("feed").href = "yacysearch.rss?" + requestParams();
        const apiParams = requestParams();
        if (!query()) apiParams.set("query", "www");
        $("json-link").href = "yacysearch.json?" + apiParams;
        $("rss-link").href = "yacysearch.rss?" + apiParams;
        $("json-link").hidden = $("rss-link").hidden = !!classicOption();
        document.querySelector('link[type="application/rss+xml"]')?.remove();
        if (!$("feed").hidden) {
            const rss = el("link");
            rss.rel = "alternate";
            rss.type = "application/rss+xml";
            rss.href = $("feed").href;
            document.head.append(rss);
        }
        $("feed").title = "Subscribe to the ranked search before window filters";
        document.title = query() ? query() + " · YaCy Search" : "YaCy Search";
    }
    function requestParams() {
        const p = new URLSearchParams({
            query: query()
                .replace(/"[^"]*"|(?:^|\s)\/date(?=\s|$)/g, (part) => (part.startsWith('"') ? part : " "))
                .trim(),
            resource: scope(),
            contentdom: domain(),
            strictContentDom: strict(),
            lr: params.get("lr") || ""
        });
        if (params.get("site")) p.set("query", p.get("query") + " site:" + params.get("site"));
        if (params.get("collection")) p.set("collection", params.get("collection"));
        if (params.get("indexof") === "on") p.set("indexof", "on");
        if (params.has("auth")) p.set("auth", "");
        return p;
    }
    function change(key, value, newQuery = false) {
        if (newQuery && query() && key !== "query" && $("search").value.trim() !== query()) {
            params.set("query", $("search").value.trim());
            params.delete("search");
        }
        if (value === null) params.delete(key);
        else params.set(key, value);
        if (key !== "startRecord") params.delete("startRecord");
        if (newQuery) params.delete("facet");
        save();
        refresh();
    }
    function facetParams(key, value, chosen = selected()) {
        const next = new URLSearchParams(params);
        const selection = new Map(chosen);
        const labels = new Set(selection.get(key));
        if (!labels.delete(value)) labels.add(value);
        selection.set(key, labels);
        next.delete("facet");
        for (const [name, values] of selection)
            for (const label of values) next.append("facet", JSON.stringify([name, label]));
        next.delete("startRecord");
        return next;
    }
    // Facets and pagination have bookmarkable URLs and share the currently collected results.
    function viewLink(label, next) {
        const a = link(label, "?" + next);
        a.addEventListener("click", (e) => {
            // Some browsers carry the access-key modifiers into the generated link click.
            const accessKeyClick = a.accessKey && e.detail === 0 && e.altKey;
            if (e.button !== 0 || e.metaKey || (!accessKeyClick && (e.ctrlKey || e.shiftKey || e.altKey))) return;
            e.preventDefault();
            if (next.has("startRecord")) {
                if (lastPage && order() !== "date") {
                    lastPage.ids.forEach((id, i) => pinnedSlots.set(lastPage.offset + i, id));
                    history.replaceState({ ...history.state, irPages: { view: pageView, slots: [...pinnedSlots] } }, "");
                }
                if (pending) {
                    current = pending;
                    pending = null;
                }
                lastDepth = null;
                failure = "";
            }
            params = new URLSearchParams(next);
            save();
            refresh();
        });
        return a;
    }
    function highlights(parent, text) {
        // Older snapshots only support highlighting unambiguous plain-word queries.
        const terms = new Set(current?.positiveTerms ?? (/^[\p{L}\p{M}\p{N}\s]+$/u.test(query())
            ? query().toLowerCase().match(/[\p{L}\p{N}][\p{L}\p{M}\p{N}]*/gu) : []));
        for (const word of text.split(/([\p{L}\p{N}][\p{L}\p{M}\p{N}]*)/u)) {
            parent.append(terms.has(word.toLowerCase()) ? el("strong", word) : document.createTextNode(word));
        }
    }
    function external(label, url) {
        const a = link(label, url.href);
        a.target = cfg.target || "_self";
        a.rel = "noopener noreferrer";
        return a;
    }
    const facetNames = {
        hosts: "Domains",
        authors: "Authors",
        collections: "Collections",
        filetype: "File type",
        protocol: "Protocol",
        topics: "Topics",
        namespace: "Wiki namespace",
        dates: "Dates in content",
        year: "Year",
        language: "Language",
        source: "Result source"
    };
    const languageNames = typeof Intl.DisplayNames === "function" ?
        new Intl.DisplayNames(document.documentElement.lang || "en", { type: "language" }) : null;
    function facetLabel(key, value) {
        if (key === "language" && languageNames) {
            try {
                return languageNames.of(value);
            } catch {
                // An older bookmark or peer can contain a label outside BCP 47.
            }
        }
        return value;
    }
    function facets(counts, chosen) {
        const container = $("facets"),
            previousBar = container.querySelector('.chart a[tabindex="0"]'),
            chartFocused = previousBar && document.activeElement === previousBar,
            wasOpen = new Map(
                Array.from(container.children, (group) => [
                    group.dataset.key,
                    group.querySelector("button").getAttribute("aria-expanded") === "true"
                ])
            );
        container.replaceChildren();
        $("protocols").replaceChildren();
        $("tagcloud").replaceChildren();
        const nav = params.get("nav") || cfg.navigation;
        const definitions = new Map(),
            titles = { ...facetNames };
        for (const entry of nav.split(",")) {
            let [name, ...opts] = entry.trim().split(":");
            if (name === "year") {
                const [field, label] = opts.filter((o) => !["label", "count", "desc", "asc"].includes(o));
                if (field) {
                    name = "year:" + field;
                    titles[name] = label || "Year · " + field;
                }
                if (!opts.includes("count") && !opts.includes("label")) opts.push("label");
                if (!opts.includes("asc") && !opts.includes("desc")) opts.push("desc");
            }
            definitions.set(name, opts);
        }
        if (definitions.has("keywords")) definitions.set("topics", definitions.get("keywords"));
        const titleOf = (key) => Object.hasOwn(titles, key) ? titles[key] : key.replace(/^vocabulary:/, "");
        const withoutPage = new URLSearchParams(params);
        withoutPage.delete("startRecord");
        const filterView = withoutPage.toString();
        const activeFilters = $("active-filters");
        // Result counts can change on every peer reply. Keep the active controls alive across those updates.
        if (lastActiveFilters !== filterView) {
            lastActiveFilters = filterView;
            const focusIndex = [...activeFilters.querySelectorAll("a")].indexOf(document.activeElement);
            activeFilters.replaceChildren();
            activeFilters.hidden = !chosen.size;
            for (const [key, labels] of chosen) {
                if (activeFilters.childElementCount) activeFilters.append(el("span", "and"));
                const title = titleOf(key);
                const group = el("div", null, "active-filter-group");
                group.setAttribute("role", "group");
                group.setAttribute("aria-label", title);
                group.append(el("strong", title));
                for (const value of labels) {
                    if (group.childElementCount > 1) group.append(el("span", "or"));
                    const label = facetLabel(key, value);
                    const a = viewLink(label + " ×", facetParams(key, value, chosen));
                    a.className = "btn btn-default btn-xs";
                    a.setAttribute("aria-label", "Remove filter " + title + " · " + label);
                    group.append(a);
                }
                activeFilters.append(group);
            }
            if (chosen.size) {
                withoutPage.delete("facet");
                const clear = viewLink("Clear all facets", withoutPage);
                clear.className = "btn btn-link btn-xs";
                activeFilters.append(clear);
            }
            if (focusIndex >= 0) {
                const links = activeFilters.querySelectorAll("a");
                (links[Math.min(focusIndex, links.length - 1)] || $("search")).focus({ preventScroll: true });
            }
        }
        // An applied value remains reversible even when another facet reduces its count to zero.
        for (const [key, labels] of chosen) {
            if (!counts.has(key)) counts.set(key, new Map());
            const group = counts.get(key);
            for (const label of labels) if (!group.has(label)) group.set(label, 0);
        }
        for (const [key, group] of counts) {
            const vocab = key.startsWith("vocabulary:");
            if (
                !group.size ||
                !(
                    key === "source" ||
                    vocab ||
                    definitions.has(key) ||
                    (definitions.has("all") && !key.startsWith("year:")) ||
                    (key === "dates" && definitions.has("date"))
                )
            )
                continue;
            const title = titleOf(key);
            const active = chosen.get(key);
            const opts = definitions.get(key) || [];
            const entries = [...group].sort((a, b) =>
                opts.includes("label")
                    ? a[0].localeCompare(b[0]) * (opts.includes("desc") ? -1 : 1)
                    : (opts.includes("asc") ? a[1] - b[1] : b[1] - a[1]) || a[0].localeCompare(b[0])
            );
            const limit = Math.max(1, cfg.navLimit);
            const visible = entries.filter(([value], i) => i < limit || active?.has(value));
            if (key === "protocol") {
                for (const [label, n] of visible) {
                    const group = el("div", null, "btn-group btn-group-xs");
                    const a = viewLink(label + " (" + n + ")", facetParams(key, label, chosen));
                    a.className = "btn btn-default";
                    if (active?.has(label)) {
                        a.classList.add("active");
                        a.setAttribute("aria-current", "true");
                    }
                    group.append(a);
                    $("protocols").append(group);
                }
                continue;
            }
            if (key === "topics") {
                const cloud = visible.filter(([value], i) => i < 16 || active?.has(value));
                const frequencies = cloud.map((entry) => entry[1]);
                const low = Math.min(...frequencies),
                    range = Math.max(1, Math.max(...frequencies) - low);
                for (const [label, n] of cloud) {
                    const a = viewLink(label, facetParams(key, label, chosen));
                    a.title = label + " (" + n + ")";
                    a.style.fontSize = 11 + (5 * (n - low)) / range + "px";
                    if (active?.has(label)) a.setAttribute("aria-current", "true");
                    $("tagcloud").append(a);
                }
                if (cloud.length === visible.length) continue;
            }
            const groupList = el("ul", null, "nav nav-sidebar menugroup");
            groupList.dataset.key = key;
            const headingItem = el("li"),
                heading = el("h3");
            const open = wasOpen.get(key) ?? (!!active?.size || entries.length <= 8);
            const chevron = el("span", null, "pull-right glyphicon");
            const toggle = button(
                null,
                () => {
                    const expanded = toggle.getAttribute("aria-expanded") === "false";
                    toggle.setAttribute("aria-expanded", String(expanded));
                    chevron.className = "pull-right glyphicon glyphicon-chevron-" + (expanded ? "up" : "down");
                    for (const item of groupList.children) if (item !== headingItem) item.hidden = !expanded;
                },
                "facet-heading"
            );
            toggle.setAttribute("aria-expanded", String(open));
            chevron.classList.add("glyphicon-chevron-" + (open ? "up" : "down"));
            const byLabel = opts.includes("label");
            const desc = opts.includes("desc") || (!opts.includes("asc") && !byLabel);
            toggle.title = "Sorted by " + (byLabel ? "label" : "count") + (desc ? ", descending" : ", ascending");
            toggle.append(title, el("span", "[" + entries.length + "]", "facet-count"), chevron);
            heading.append(toggle);
            headingItem.append(heading);
            groupList.append(headingItem);
            for (const [label, n] of visible) {
                const item = el("li"),
                    a = viewLink(null, facetParams(key, label, chosen));
                a.className = "MenuItemLink";
                if (active?.has(label)) a.setAttribute("aria-current", "true");
                a.append(el("span", facetLabel(key, label)), " ", el("span", "(" + n + ")", "facet-count"));
                item.hidden = !open;
                item.append(a);
                groupList.append(item);
            }
            container.append(groupList);
            if (key === "dates") {
                const days = [...group].filter(([, n]) => n > 0).sort((a, b) => a[0].localeCompare(b[0])).slice(-60);
                if (!days.length) continue;
                const chart = el("div", null, "chart");
                chart.setAttribute("role", "group");
                chart.setAttribute("aria-label", "Dates in collected documents");
                const max = Math.max(...days.map((x) => x[1]));
                const tabDate = days.some(([date]) => date === previousBar?.dataset.date) ? previousBar.dataset.date : days[0]?.[0];
                for (const [date, n] of days) {
                    const b = viewLink("", facetParams(key, date, chosen));
                    b.dataset.date = date;
                    b.tabIndex = date === tabDate ? 0 : -1;
                    b.title = date + " · " + n + " documents";
                    b.setAttribute("aria-label", b.title);
                    if (active?.has(date)) b.setAttribute("aria-current", "true");
                    b.style.height = 8 + (52 * n) / max + "px";
                    chart.append(b);
                }
                chart.addEventListener("focus", (e) => {
                    if (e.target.tabIndex === 0) return;
                    chart.querySelector('[tabindex="0"]').tabIndex = -1;
                    e.target.tabIndex = 0;
                }, true);
                chart.addEventListener("keydown", (e) => {
                    if (e.defaultPrevented || e.isComposing || e.altKey || e.ctrlKey || e.metaKey || e.shiftKey) return;
                    if (e.key !== "ArrowLeft" && e.key !== "ArrowRight") return;
                    e.preventDefault();
                    const bar = e.key === "ArrowLeft" ? e.target.previousElementSibling : e.target.nextElementSibling;
                    bar?.focus();
                });
                const chartItem = el("li");
                chartItem.hidden = !open;
                chartItem.append(chart);
                groupList.append(chartItem);
                if (open && chartFocused) chart.querySelector('[tabindex="0"]')?.focus({ preventScroll: true });
            }
        }
    }
    function showPreview(index) {
        if (index < 0 || index >= previewItems.length) return;
        previewIndex = index;
        const { documents, src, label, peerNames } = previewItems[index];
        const stage = $("preview-stage"),
            img = el("img");
        const zoom = $("preview-zoom");
        stage.classList.remove("actual-size");
        zoom.setAttribute("aria-pressed", "false");
        zoom.disabled = true;
        $("preview-size").textContent = "";
        stage.setAttribute("aria-busy", "true");
        img.alt = label;
        img.addEventListener(
            "load",
            () => {
                if (stage.firstChild !== img) return;
                stage.setAttribute("aria-busy", "false");
                zoom.disabled = false;
                if (img.naturalWidth && img.naturalHeight)
                    $("preview-size").textContent = img.naturalWidth + " × " + img.naturalHeight;
            },
            { once: true }
        );
        img.addEventListener(
            "error",
            () => {
                if (stage.firstChild !== img) return;
                stage.setAttribute("aria-busy", "false");
                stage.replaceChildren(el("p", "This image could not be loaded."));
            },
            { once: true }
        );
        stage.replaceChildren(img);
        img.src = src.href;
        $("preview-title").textContent = label;
        $("preview-host").textContent = src.hostname;
        $("preview-original").href = src.href;
        $("preview-position").textContent = index + 1 + " / " + previewItems.length;
        $("preview-jump").selectedIndex = index;
        const source = $("preview-source");
        source.hidden = true;
        source.removeAttribute("href");
        source.removeAttribute("title");
        for (const hit of documents) {
            const page = resultURL(hit.url);
            if (!page || page.href === src.href) continue;
            source.hidden = false;
            source.href = page.href;
            source.title = hit.title || page.hostname;
            break;
        }
        const previous = $("preview-prev"),
            next = $("preview-next"),
            focused = document.activeElement;
        previous.disabled = index === 0;
        next.disabled = index + 1 === previewItems.length;
        if (focused === previous && previous.disabled && !next.disabled) next.focus({ preventScroll: true });
        if (focused === next && next.disabled && !previous.disabled) previous.focus({ preventScroll: true });
        $("preview-details").querySelector("summary").textContent =
            documents.length === 1 ? "Source page" : documents.length + " source pages";
        const docs = documents.map((hit) => {
            const doc = result(hit, "text");
            if (!hit.sources.includes("local")) doc.dataset.remoteHit = hit.id;
            updateByline(doc, hit, peerNames);
            return doc;
        });
        $("preview-document").replaceChildren(...docs);
        if (!$("preview").open) $("preview").showModal();
        observeDisplayed();
    }
    function updateByline(node, hit, peerNames, origins = hit.sources) {
        const source = node.querySelector(".result-source");
        const peers = origins.filter((id) => id !== "local");
        const label = origins
            .map((id) => (id === "local" ? "Local index" : "Peer " + (peerNames?.[id] || id)))
            .join(" · ");
        if (source.textContent !== label) source.textContent = label;
        source.classList.toggle("from-peer", peers.length > 0);
        source.title = peers.join(", ");
        const rank = node.querySelector(".result-score");
        if (rank) rank.textContent = "Score " + hit.score.toFixed(3);
    }
    function result(hit, kind = domain()) {
        const card = el("div", null, "searchresults"),
            url = resultURL(hit.url);
        const h = el("h4", null, "linktitle"),
            title = hit.title || url?.hostname || hit.id;
        h.append(url ? external(title, url) : document.createTextNode(title));
        const line = el("p", null, "url");
        line.append(url ? external((documentDomain(kind) && hit.urlLabel) || url.href, url) : document.createTextNode(hit.id));
        line.title = url?.href || hit.id;
        card.append(h, line);
        const passage = hit.passage || hit.snippet;
        if (passage) {
            const p = el("p", null, "snippet"),
                text = el("span", null, "snippetLoaded");
            highlights(text, passage);
            p.append(text);
            card.append(p);
        }
        if (cfg.show.keywords || cfg.show.vocabulary) {
            const tags = el("p", null, "tags");
            for (const [key, labels] of Object.entries(hit.facets)) {
                if ((key === "topics" && cfg.show.keywords) || (key.startsWith("vocabulary:") && cfg.show.vocabulary)) {
                    for (const label of labels) {
                        const tag = button(
                            label,
                            () => {
                                params = facetParams(key, label);
                                save();
                                refresh();
                            },
                            "tag label label-default"
                        );
                        tags.append(tag, " ");
                    }
                }
            }
            if (tags.childElementCount) card.append(tags);
        }
        const by = el("div", null, "urlinfo");
        if (cfg.show.date && hit.modified) {
            const date = new Date(hit.modified);
            if (Number.isFinite(date.getTime())) {
                const time = el("time", dateFormat.format(date));
                time.dateTime = hit.modified;
                by.append(time);
            }
        }
        if (cfg.show.size && hit.bytes != null) by.append(el("span", Number(hit.bytes).toLocaleString() + " bytes"));
        if (cfg.show.ranking) by.append(el("span", null, "result-score"));
        by.append(el("span", null, "result-source"));
        if (url) {
            const args = new URLSearchParams({ url: url.href });
            const paths = {
                metadata: [
                    "Metadata",
                    "../solr/select?" +
                        new URLSearchParams({ q: 'id:"' + hit.id + '"', rows: 1, core: "collection1", wt: "html" })
                ],
                parser: ["Parser", "../ViewFile.html?" + new URLSearchParams({ urlHash: hit.id, words: query() })],
                citation: ["Citations", "../api/citation.html?hash=" + encodeURIComponent(hit.id)],
                pictures: [
                    "Pictures",
                    "yacysearch.html?" +
                        new URLSearchParams({ query: query(), site: url.hostname, contentdom: "image" })
                ],
                cache: ["Cache", "../CacheResource_p.html?" + args],
                proxy: ["View via proxy", "../proxy.html?" + args],
                indexbrowser: ["Browse index", "../IndexBrowser_p.html?path=" + encodeURIComponent(url.href)]
            };
            const tools = el("details", null, "result-tools"),
                actions = el("div", null, "tool-list");
            for (const [k, [label, href]] of Object.entries(paths)) {
                if (cfg.show[k] && (k !== "cache" || hit.cached)) actions.append(link(label, href));
            }
            if (cfg.admin && hit.encodedUrl) {
                actions.append(
                    button(
                        "Blacklist host",
                        () => {
                            if (!window.confirm("Blacklist host for " + url.href + "?")) return;
                            const p = classicParams();
                            p.set("blacklisturl", hit.encodedUrl);
                            location.assign("../yacysearch.html?" + p);
                        },
                        "btn btn-link btn-xs"
                    )
                );
            }
            if (actions.childElementCount) {
                tools.append(el("summary", "Tools"), actions);
                by.append(tools);
            }
        }
        card.append(by);
        if (!["audio", "video", "app"].includes(kind)) return card;
        const media = new Set(hit.media || []);
        const mediaItems = el("div", null, "clearfix");
        if (url && (hit.mime || "").startsWith((kind === "app" ? "application" : kind) + "/")) media.add(url.href);
        for (const item of media) {
            const src = resultURL(item);
            if (!src || src.protocol === "ftp:") continue;
            if (kind === "audio" || kind === "video") {
                const player = el(kind);
                player.controls = true;
                player.preload = "none";
                player.src = src.href;
                mediaItems.append(player);
            } else if (kind === "app") mediaItems.append(external(src.pathname.split("/").pop() || title, src));
        }
        const row = el("tr");
        const name = el("td"),
            address = el("td");
        name.append(h);
        // Keep the IR evidence and configured actions alongside the classic media columns.
        address.append(...Array.from(card.children));
        row.append(name, address);
        if (kind !== "app") {
            const playback = el("td", null, "text-center");
            playback.append(mediaItems);
            row.append(playback);
        } else address.append(mediaItems);
        return row;
    }
    function thumbnail(entry, node) {
        const { hit, src, label, documents } = entry;
        if (!node) {
            node = el("figure", null, "thumbcontainer gallery-tile");
            const thumb = el("button", null, "thumblink");
            thumb.type = "button";
            const img = el("img");
            img.alt = "";
            img.loading = "lazy";
            img.decoding = "async";
            img.addEventListener(
                "error",
                () => {
                    if (!node.isConnected) return;
                    node.classList.add("unavailable");
                    node.hidden = $("toggle-errors").getAttribute("aria-expanded") !== "true";
                    img.replaceWith(el("span", "Preview unavailable"));
                    updateThumbnailErrors();
                },
                { once: true }
            );
            thumb.append(img, el("span", null, "enlarge glyphicon glyphicon-fullscreen"));
            const caption = el("figcaption");
            caption.append(el("strong"), el("span", null, "image-host"), el("span", null, "result-source"));
            node.append(thumb, caption);
            node.dataset.imageKey = src.href;
            img.src = entry.thumbnail;
        }
        const host = documents.length === 1 ? resultURL(hit.url)?.hostname || src.hostname : documents.length + " source pages";
        const hostLine = node.querySelector(".image-host");
        if (hostLine.textContent !== host) hostLine.textContent = host;
        const title = node.querySelector("figcaption strong");
        if (title.textContent !== label) {
            title.textContent = label;
            const thumb = node.querySelector(".thumblink");
            thumb.setAttribute("aria-label", "Preview " + label);
            thumb.title = label;
        }
        const sources = documents.length === 1 ? hit.sources : [...new Set(documents.flatMap((doc) => doc.sources))];
        updateByline(node, hit, current.peerNames, sources);
        return node;
    }
    results.addEventListener("click", (event) => {
        const thumb = event.target.closest(".thumblink");
        if (!thumb) return;
        // Freeze the visible sequence when opening the viewer. A shared image appears in it once.
        const keys = new Set();
        for (const tile of results.querySelectorAll(".gallery-tile:not([hidden])")) keys.add(tile.dataset.imageKey);
        const urls = [...keys];
        previewItems = urls.map((url) => ({ ...pageImages.get(url), peerNames: current.peerNames }));
        previewOrigin = thumb;
        const jump = $("preview-jump");
        jump.replaceChildren(...previewItems.map(({ label }, index) => new Option((index + 1) + " · " + label)));
        jump.hidden = previewItems.length < 3;
        $("preview-details").open = false;
        showPreview(urls.indexOf(thumb.parentElement.dataset.imageKey));
    });
    function updateThumbnailErrors() {
        const count = results.querySelectorAll(".thumbcontainer.unavailable").length;
        const toggle = $("toggle-errors");
        $("image-errors").hidden = count === 0;
        if (!count) toggle.setAttribute("aria-expanded", "false");
        toggle.textContent =
            (toggle.getAttribute("aria-expanded") === "true" ? "Hide" : "Show") +
            " unavailable thumbnails (" +
            count +
            ")";
    }
    $("toggle-errors").onclick = () => {
        const reveal = $("toggle-errors").getAttribute("aria-expanded") !== "true";
        $("toggle-errors").setAttribute("aria-expanded", String(reveal));
        for (const tile of results.querySelectorAll(".thumbcontainer.unavailable")) tile.hidden = !reveal;
        updateThumbnailErrors();
    };
    async function playNext(player) {
        playing = player;
        $("play-all").textContent = player ? "Pause all" : "Play all";
        if (player) {
            try {
                await player.play();
            } catch {
                if (playing === player) playNext(null);
            }
        }
    }
    $("play-all").onclick = () => {
        const players = [...results.querySelectorAll("audio")];
        if (playing) {
            players.forEach((p) => p.pause());
            playNext(null);
        } else playNext(players.find((p) => !p.ended && p.currentTime > 0) || players[0]);
    };
    $("stop-all").onclick = () => {
        playNext(null);
        for (const player of results.querySelectorAll("audio")) {
            player.pause();
            player.currentTime = 0;
        }
    };
    results.addEventListener(
        "ended",
        (e) => {
            if (e.target !== playing) return;
            const players = [...results.querySelectorAll("audio")];
            playNext(players[players.indexOf(playing) + 1]);
        },
        true
    );

    function updateResults(pageRows, offset) {
        const kind = domain();
        if (kind === "image") {
            const layout = params.get("imageLayout");
            const nextLayout = layout === "grid" || layout === "mosaic" ? layout : "pages";
            if (galleryLayout !== nextLayout) {
                if (galleryLayout === "pages" || nextLayout === "pages") listDomain = null;
                galleryLayout = nextLayout;
            }
            pressed("gallery-tools", galleryLayout);
        }
        results.classList.toggle("compact-gallery", kind === "image" && galleryLayout === "grid");
        if (listDomain !== kind || !pageRows.length) {
            cards.clear();
            results.replaceChildren();
            results.classList.toggle("image-results", kind === "image");
            results.classList.toggle("document-results", documentDomain(kind));
            listDomain = kind;
        }
        let list = results;
        if (pageRows.length && ["audio", "video", "app"].includes(kind)) {
            if (!results.firstElementChild) {
                const table = el("table", null, "media-results"),
                    columns = el("tr", null, "TableHeader");
                columns.append(el("th", "Media"), el("th", "URL"));
                if (kind !== "app") columns.append(el("th", kind === "audio" ? "Audio" : "Video"));
                table.createTHead().append(columns);
                table.createTBody();
                results.append(table);
            }
            list = results.firstElementChild.tBodies[0];
        }
        // All three image views share the same document page and image metadata.
        const grouped = kind === "image" && galleryLayout === "pages";
        results.classList.toggle("grouped-images", grouped);
        const entries = new Map();
        pageImages.clear();
        if (kind === "image") {
            const documentRows = new Map();
            for (const hit of pageRows) {
                const media = new Set(hit.media || []);
                if (hit.mime?.startsWith("image/")) media.add(hit.url);
                const images = new Set();
                for (const item of media) {
                    const src = resultURL(item);
                    if (!src || src.protocol === "ftp:") continue;
                    let entry = pageImages.get(src.href);
                    if (!entry) {
                        let name = src.pathname.split("/").pop() || "";
                        try {
                            name = decodeURIComponent(name);
                        } catch {
                            /* Keep an undecodable path readable. */
                        }
                        name = name
                            .replace(/\.(?:avif|webp|png|jpe?g|gif|svg|bmp|tiff?)$/i, "")
                            .replace(/[-_]+/g, " ")
                            .trim();
                        entry = {
                            hit,
                            documents: [],
                            src,
                            label: name || hit.title || src.hostname,
                            thumbnail: hit.previews?.[item] || src.href
                        };
                        pageImages.set(src.href, entry);
                    }
                    if (item === hit.url && hit.title) entry.label = hit.title;
                    if (!images.has(entry)) {
                        images.add(entry);
                        entry.documents.push(hit);
                    }
                }
                if (grouped || !images.size) documentRows.set(hit.id, { hit, images });
            }
            if (!grouped) for (const [url, entry] of pageImages) entries.set(url, entry);
            for (const [id, row] of documentRows) entries.set(id, row);
            const imageCount = pageImages.size;
            $("gallery-count").textContent = imageCount
                ? imageCount + (imageCount === 1 ? " image" : " images") + " on this page"
                : "These pages supplied no image URLs.";
            $("gallery-tools").querySelector(".gallery-layouts").hidden = !imageCount;
        } else {
            for (const hit of pageRows) entries.set(hit.id, { hit });
        }
        $("gallery-tools").hidden = kind !== "image" || !pageRows.length;
        for (const [id, card] of cards) {
            if (!entries.has(id)) {
                card.node.remove();
                cards.delete(id);
            }
        }
        let cursor = list.firstElementChild;
        const active = [...list.querySelectorAll("audio,video")].find((p) => !p.paused) || document.activeElement;
        let ordinal = offset;
        for (const [key, entry] of entries) {
            const { hit, src } = entry;
            let card = cards.get(key);
            if (src) {
                if (!card) {
                    card = { node: thumbnail(entry) };
                    cards.set(key, card);
                } else thumbnail(entry, card.node);
                card.node.dataset.hit = hit.id;
            } else {
                // Preview licenses can rotate between snapshots. Source and rank changes only touch the byline.
                const { previews, favicon, sources, score, ...metadata } = hit;
                const signature = JSON.stringify(metadata);
                if (!card || signature !== card.signature) {
                    const fresh = result(hit);
                    if (card) {
                        // Keep the row and its unchanged children, especially links and media controls,
                        // when a peer supplies better metadata for a URL already on this page.
                        for (const open of card.row.querySelectorAll("details[open]")) {
                            const disclosure = fresh.querySelector("details." + open.className);
                            if (disclosure) disclosure.open = true;
                        }
                        const children = Array.from(fresh.children);
                        for (const [index, child] of children.entries()) {
                            const prior = card.row.children[index];
                            if (!prior) card.row.append(child);
                            else if (!prior.isEqualNode(child)) {
                                const focusedTitle = prior.matches(".linktitle") && prior.contains(active);
                                prior.replaceWith(child);
                                if (focusedTitle) child.querySelector("a")?.focus({ preventScroll: true });
                            }
                        }
                        while (card.row.children.length > children.length) card.row.lastElementChild.remove();
                        card.row.className = fresh.className;
                        card.signature = signature;
                    } else {
                        const node = grouped ? el("section", null, "image-result") : fresh;
                        node.dataset.hit = hit.id;
                        card = { node, row: fresh, signature };
                        if (grouped) {
                            card.thumbnails = el("div", null, "image-page-thumbnails");
                            card.imageCount = el("span", null, "image-page-count");
                            node.append(fresh, card.imageCount, card.thumbnails);
                        }
                    }
                    cards.set(key, card);
                }
                updateByline(card.row, hit, current.peerNames);
                if (grouped) {
                    const thumbnails = card.thumbnails;
                    const count = entry.images.size;
                    card.imageCount.textContent = count + (count === 1 ? " image" : " images");
                    card.imageCount.hidden = count === 0;
                    const previous = new Map(Array.from(thumbnails.children, (tile) => [tile.dataset.imageKey, tile]));
                    let next = thumbnails.firstElementChild;
                    for (const image of entry.images) {
                        const url = image.src.href;
                        const tile = thumbnail(image, previous.get(url));
                        previous.delete(url);
                        if (tile !== next) {
                            if (tile.parentNode && thumbnails.moveBefore) thumbnails.moveBefore(tile, next);
                            else thumbnails.insertBefore(tile, next);
                        }
                        next = tile.nextElementSibling;
                    }
                    for (const tile of previous.values()) tile.remove();
                }
            }
            const node = card.node;
            if (current?.reportDisplayed && !hit.sources.includes("local") && /^https?:\/\//i.test(hit.url)) node.dataset.remoteHit = hit.id;
            else delete node.dataset.remoteHit;
            if (node.tagName === "TR") node.className = ordinal % 2 ? "TableCellDark" : "TableCellLight";
            ordinal++;
            if (node !== cursor) {
                if (!node.parentNode) list.insertBefore(node, cursor);
                else if (list.moveBefore) list.moveBefore(node, cursor);
                // On older browsers move the other rows around the active row to retain focus or playback.
                else if (!node.contains(active)) list.insertBefore(node, cursor);
            }
            cursor = node.nextElementSibling;
        }
        $("player-tools").hidden = !results.querySelector("audio");
        if (playing && !playing.isConnected) playNext(null);
        updateThumbnailErrors();
        observeDisplayed();
    }
    function render(animate = false, keepPosition = false) {
        // Read the on-screen positions before a changing peer report or result can shift the list.
        const before = new Map();
        const viewportTop = keepPosition ? readingViewportTop() : null;
        const motion = animate && results.animate && !window.matchMedia?.("(prefers-reduced-motion: reduce)").matches;
        let anchor;
        if (motion || viewportTop !== null) {
            for (const [id, { node }] of cards) {
                if (node.hidden) continue;
                const rect = node.getBoundingClientRect();
                if (motion) before.set(id, rect);
                if (viewportTop !== null && rect.bottom > viewportTop && rect.top < window.innerHeight
                        && (!anchor || rect.top < anchor.top)) {
                    anchor = { id, top: rect.top };
                }
            }
        }
        for (const card of cards.values()) card.animation?.cancel();
        const sortMode = order();
        const rankOrder = sortMode !== "date";
        const hits = current?.hits || [],
            chosen = selected(),
            { rows, counts } = collectView(hits, chosen, sortMode);
        const count = size(),
            pages = Math.ceil(rows.length / count);
        let requestedPage = Math.max(0, Math.floor((parseInt(params.get("startRecord"), 10) || 0) / count));
        if (requestedPage > 0 && requestedPage >= pages && !fetching && !failure && !pending && !queued
                && current?.state === "FINISHED" && current.hasMore === false) {
            requestedPage = Math.max(0, pages - 1);
            if (requestedPage) params.set("startRecord", String(requestedPage * count));
            else params.delete("startRecord");
            history.replaceState(history.state, "", "?" + params);
        }
        const offset = Math.min(Math.max(0, pages - 1), requestedPage) * count;
        const viewScope = [current ? lastRequest : null, params.getAll("facet").sort()];
        // Only relevance views reuse saved positions. Date order follows the collected timestamps.
        const viewKey = JSON.stringify(rankOrder ? viewScope : [...viewScope, "date"]);
        const savedPages = history.state?.irPages;
        let slotsChanged = false;
        if (viewKey !== pageView) {
            pageView = viewKey;
            pinnedSlots.clear();
            lastPage = null;
            paging = rankOrder && savedPages?.view === viewKey;
            if (paging) for (const [slot, id] of savedPages.slots) pinnedSlots.set(slot, id);
        }
        if (rankOrder && lastPage && requestedPage !== lastPage.requestedPage) {
            paging = true;
            slotsChanged = true;
            lastPage.ids.forEach((id, i) => pinnedSlots.set(lastPage.offset + i, id));
        }
        const readingPage = keepPosition && lastPage?.requestedPage === requestedPage &&
            (viewportTop !== null || results.contains(document.activeElement)) ? lastPage : null;
        if (pinnedSlots.size || readingPage) {
            const byId = new Map(rows.map((hit) => [hit.id, hit])), fixed = new Map();
            for (const [slot, id] of pinnedSlots) {
                const hit = byId.get(id);
                if (slot >= rows.length || !hit) {
                    pinnedSlots.delete(slot);
                    slotsChanged = true;
                } else {
                    fixed.set(slot, hit);
                    byId.delete(id);
                }
            }
            // This page's positions are held only for a background update. Visited pages have their own pins.
            if (readingPage) for (const [i, id] of readingPage.ids.entries()) {
                const slot = readingPage.offset + i;
                const hit = byId.get(id);
                if (!hit || slot >= rows.length || fixed.has(slot)) continue;
                fixed.set(slot, hit);
                byId.delete(id);
            }
            const unread = byId.values();
            for (let i = 0; i < rows.length; i++) {
                rows[i] = fixed.get(i) || unread.next().value;
            }
        }
        const pageRows = rows.slice(offset, offset + count);
        if (pageRows.length) {
            lastPage = { requestedPage, offset, ids: pageRows.map((hit) => hit.id) };
            if (rankOrder && requestedPage > 0 && requestedPage * count === offset) paging = true;
            if (paging) {
                lastPage.ids.forEach((id, i) => {
                    if (pinnedSlots.get(offset + i) === id) return;
                    pinnedSlots.set(offset + i, id);
                    slotsChanged = true;
                });
                if (slotsChanged || savedPages?.view !== viewKey) {
                    history.replaceState({ ...history.state, irPages: { view: viewKey, slots: [...pinnedSlots] } }, "");
                }
            }
        }
        const state = pending || current;
        const running = !!query() && !failure && (fetching || !state || state.state === "RUNNING");
        const more = !!state?.hasMore;
        if (requestedPage > 0 && rows.length < (requestedPage + 1) * count && more && !running && !failure
                && !queued && lastDepth !== depthKey(state)) {
            lastDepth = depthKey(state);
            const view = params.toString();
            Promise.resolve().then(() => {
                if ((pending || current) === state && params.toString() === view && !fetching) refresh(false, state);
            });
        }
        $("progress").hidden = !running;
        $("resort").hidden = !pending;
        $("result-heading").textContent =
            domain() === "image" ? "Image search" : query() ? "Search results" : "Search the index";
        let resultSummary;
        if (failure && !hits.length) resultSummary = failure;
        else if (!query()) resultSummary = "Enter a word or phrase to find indexed pages.";
        else if (!current && running) resultSummary = "Searching…";
        else {
            if (rows.length) resultSummary = (offset + 1) + "–" + Math.min(offset + count, rows.length) + " of " + rows.length + " collected results";
            else if (running) resultSummary = "Waiting for results…";
            else if (!hits.length && (["TIMED_OUT", "CANCELLED"].includes(state?.state) ||
                    state?.reports.some((r) => ["FAILED", "TIMED_OUT", "CANCELLED"].includes(r.outcome)))) {
                resultSummary = "Search incomplete. No results collected.";
            } else if (chosen.size) resultSummary = "No collected results match these filters.";
            else resultSummary = more ? "No matching results in the collected window." : "No matching results.";
            if (rows.length && running && requestedPage > 0 && rows.length < (requestedPage + 1) * count) resultSummary += " · Loading more results…";
            if (state?.state === "TIMED_OUT") resultSummary += " Search time limit reached.";
            if (state?.state === "CANCELLED") resultSummary += " Search cancelled.";
            if (failure) resultSummary += " · " + failure;
        }
        if (pending) resultSummary += " · Updated ranking ready";
        if ($("summary").textContent !== resultSummary) $("summary").textContent = resultSummary;
        // Keep the reader's sidebar and pager focus on revisions that only change peer activity.
        const view = params.toString();
        const facetView = JSON.stringify([view, Array.from(counts, ([key, values]) => [key, [...values]])]);
        if (lastFacets !== facetView) {
            lastFacets = facetView;
            facets(counts, chosen);
        }
        $("feedback").replaceChildren();
        if (failure && query())
            $("feedback").append(link("Open this query in classic search", "../yacysearch.html?" + classicParams()));
        const report = $("source-report");
        report.hidden = !state;
        if (state) {
            const local = state.reports.find((r) => r.stage === "SOLR");
            const waiting = new Set(state.pendingPeers || []);
            const operationsByPeer = new Map([...waiting].map((id) => [id, []]));
            for (const r of state.reports) {
                if (!r.peer) continue;
                if (!operationsByPeer.has(r.peer)) operationsByPeer.set(r.peer, []);
                operationsByPeer.get(r.peer).push(r);
            }
            // Operations describe this round. The collected URLs can also include earlier replies.
            const replied = [...operationsByPeer.values()].filter((operations) => operations.some((r) => r.matches >= 0)).length;
            const contributions = new Map();
            let remoteOnly = 0,
                shared = 0;
            for (const hit of state.hits) {
                const peers = hit.sources.filter((id) => id !== "local");
                if (!peers.length) continue;
                if (hit.sources.includes("local")) shared++;
                else remoteOnly++;
                for (const id of peers) {
                    contributions.set(id, (contributions.get(id) || 0) + 1);
                }
            }
            const added = remoteOnly.toLocaleString() + (remoteOnly === 1 ? " extra result from peers" : " extra results from peers");
            let summary;
            if (state.resource === "local") {
                summary = scope() === "global" ? "Local search only · Peer search unavailable for this request" : "Local search only";
            } else if (operationsByPeer.size) {
                summary = added + " · " + replied + " of " + operationsByPeer.size + " replied" + (waiting.size ? " so far" : " this round");
            } else if (running) {
                summary = contributions.size ? added + " · Looking for peers…" : "Looking for peers…";
            } else if (contributions.size) {
                summary = added + " · From earlier replies";
            } else if (state.reports.some((r) => r.stage === "ROUTING" && r.outcome === "UNSUPPORTED")) {
                summary = "Peer search does not support this query";
            } else {
                summary = "No peers selected";
            }
            if ($("source-summary").textContent !== summary) $("source-summary").textContent = summary;
            const details = [];
            if (local?.matches >= 0)
                details.push(
                    el("li", (local.exact ? "" : "About ") + local.matches.toLocaleString() + " local matches")
                );
            if (shared)
                details.push(el("li", shared.toLocaleString() + (shared === 1 ? " peer result also found locally" : " peer results also found locally")));
            const targets = new Set([...operationsByPeer.keys(), ...contributions.keys()]);
            for (const id of [...targets].sort()) {
                const name = state.peerNames?.[id];
                const lines = [(contributions.get(id) || 0) + " collected URLs"];
                for (const r of operationsByPeer.get(id) || []) {
                    const counts = [];
                    if (r.matches >= 0) counts.push(r.matches + " matches");
                    if (r.admitted > 0) counts.push(r.admitted + " admitted");
                    if (r.skipped > 0) counts.push(r.skipped + " skipped");
                    lines.push(r.stage + " " + r.outcome + (counts.length ? " (" + counts.join(", ") + ")" : ""));
                }
                if (waiting.has(id)) lines.push("Pending");
                if (!operationsByPeer.has(id)) lines.push("Earlier replies");
                details.push(el("li", (name ? name + " (" + id + ")" : id) + " · " + lines.join(" · ")));
            }
            for (const r of state.reports.filter((r) => !r.peer))
                details.push(el("li", r.stage + " " + r.outcome + (r.skipped ? " · " + r.skipped + " skipped" : "")));
            $("source-operations").replaceChildren(...details);
        }
        if (current && !chosen.size && alternatives.length) {
            for (const term of alternatives)
                $("feedback").append(button("Did you mean “" + term + "”?", () => change("query", term, true)));
        }
        const locations = (params.get("nav") || cfg.navigation).match(/\blocation\b|\ball\b/)
            ? rows.filter((h) => h.location).slice(0, 4)
            : [];
        const mapView = JSON.stringify(locations.map((hit) => [hit.location, hit.title || hit.url]));
        if (lastLocations !== mapView) {
            lastLocations = mapView;
            $("locations").replaceChildren();
            for (const hit of locations) {
                const parts = hit.location.split(",").map(Number);
                if (
                    parts.length !== 2 ||
                    !parts.every(Number.isFinite) ||
                    Math.abs(parts[0]) > 90 ||
                    Math.abs(parts[1]) > 180
                )
                    continue;
                const [lat, lon] = parts;
                const a = link(
                    hit.title || hit.url,
                    "https://www.openstreetmap.org/?mlat=" + lat + "&mlon=" + lon + "#map=12/" + lat + "/" + lon
                );
                a.prepend(el("span", null, "glyphicon glyphicon-map-marker"), " ");
                a.title = "Open map at " + lat + ", " + lon;
                $("locations").append(a);
            }
        }
        updateResults(pageRows, offset);
        // The row stays put on screen even when a longer snippet or an open peer report grows above it.
        const anchorNode = anchor && cards.get(anchor.id)?.node;
        if (anchorNode && !anchorNode.hidden) {
            const delta = anchorNode.getBoundingClientRect().top - anchor.top;
            if (Math.abs(delta) >= 1) window.scrollBy({ top: delta, behavior: "instant" });
        }
        if (before.size) {
            const moves = [];
            for (const [id, card] of cards) {
                const old = before.get(id);
                if (card.node.hidden) continue;
                if (!old) moves.push([card, [{ opacity: 0 }, { opacity: 1 }]]);
                else {
                    const rect = card.node.getBoundingClientRect(),
                        x = old.left - rect.left,
                        y = old.top - rect.top;
                    if (x || y) moves.push([card, [{ transform: "translate(" + x + "px," + y + "px)" }, { transform: "none" }]]);
                }
            }
            for (const [card, frames] of moves) {
                card.animation = card.node.animate(frames, { duration: 220, easing: "ease-out" });
            }
        }
        const fill = more && requestedPage === 0 && rows.length < count;
        const pageLinks = JSON.stringify([view, offset, pages, more, fill, fill && running]);
        if (lastPagination === pageLinks) return;
        lastPagination = pageLinks;
        const nav = $("pagination");
        nav.replaceChildren();
        if (fill) {
            const li = el("li");
            const load = button("Find more results", () => {
                if (!fetching) refresh(false, pending || current);
            });
            load.accessKey = "n";
            load.disabled = running;
            li.append(load);
            nav.append(li);
            return;
        }
        if (pages > 1 || more) {
            const page = offset / count;
            const knownPages = Math.max(1, pages);
            const first = Math.max(0, Math.min(page - 4, knownPages - 10));
            const links = new Set([-1, 0]);
            for (let i = first; i < Math.min(knownPages, first + 10); i++) links.add(i);
            links.add(knownPages - 1);
            links.add(knownPages);
            let previous = -1;
            for (const i of links) {
                if (i > previous + 1) {
                    const gap = el("li", null, "disabled");
                    gap.append(el("span", "…"));
                    nav.append(gap);
                }
                previous = i;
                const prev = i === -1,
                    next = i === knownPages;
                const n = prev ? page - 1 : next ? Math.max(page + 1, requestedPage) : i;
                const li = el("li"),
                    label = prev ? "«" : next ? "»" : String(n + 1);
                if (n < 0 || (n >= knownPages && !(next && more)) || (!prev && !next && n === page)) {
                    li.className = n === page ? "active" : "disabled";
                    const span = el("span", label);
                    span.setAttribute(n === page ? "aria-current" : "aria-disabled", n === page ? "page" : "true");
                    li.append(span);
                } else {
                    const p = new URLSearchParams(params);
                    p.set("startRecord", String(n * count));
                    const a = viewLink(label, p);
                    if (prev || next) {
                        a.accessKey = prev ? "p" : "n";
                        const action = prev ? "Previous page" : "Next page";
                        a.setAttribute("aria-label", action);
                        a.title = a.accessKeyLabel ? action + " (" + a.accessKeyLabel + ")" : action;
                    }
                    li.append(a);
                }
                nav.append(li);
            }
        }
    }
    async function applyMasks(data, signal) {
        const filter = params.get("urlmaskfilter"),
            prefer = params.get("prefermaskfilter");
        if ((!filter || filter === ".*") && !prefer) return;
        if ((filter?.length || 0) > 256 || (prefer?.length || 0) > 256)
            throw new Error("URL expressions are limited to 256 characters.");
        const worker = new Worker("search-masks.js");
        let timer, onAbort;
        try {
            const ids = await new Promise((resolve, reject) => {
                onAbort = () => reject(new Error("Search superseded."));
                signal.addEventListener("abort", onAbort, { once: true });
                timer = setTimeout(() => reject(new Error("URL filtering exceeded its time limit.")), 1000);
                worker.onerror = () => reject(new Error("Could not start the URL filter."));
                worker.onmessage = ({ data: reply }) =>
                    reply.error ? reject(new Error("Invalid URL expression: " + reply.error)) : resolve(reply.ids);
                worker.postMessage({ rows: data.hits.map((h) => [h.id, h.url]), filter, prefer });
            });
            const byId = new Map(data.hits.map((h) => [h.id, h]));
            data.hits = ids.map((id) => byId.get(id));
        } finally {
            clearTimeout(timer);
            signal.removeEventListener("abort", onAbort);
            worker.terminate();
        }
    }
    function classicOption() {
        if (params.get("verify") && !["false", "off"].includes(params.get("verify"))) return "verify";
        if (params.get("constraint") && params.get("constraint") !== "______") return "constraint";
        // Recognize classic modifiers at token boundaries outside quoted IR phrases.
        for (const token of query().match(/(?:[^\s"]+|"[^"]*")+/g) || []) {
            if (
                /^(?:inurl|inlink|author|tld|on|from|to|keyword):|^\/(?:https?|ftp|smb|file|location|near|heuristic|radius)(?:\/|$)/i.test(
                    token
                )
            )
                return token;
        }
        return null;
    }
    function publish(data, pageRequested = false) {
        const sameRun = current && current.run === data.run && current.resource === data.resource;
        const hadVisibleHits = cards.size > 0;
        const automatic = $("auto-rank").checked;
        const reading = sameRun && hadVisibleHits && !pageRequested &&
            (readingViewportTop() !== null || results.contains(document.activeElement));
        const holdDateOrder = reading && order() === "date";
        if (
            !hadVisibleHits || pageRequested || !sameRun ||
            (automatic && !reading) ||
            (((automatic && !holdDateOrder) || current.hits.length === data.hits.length) &&
                current.hits.every((hit, i) => {
                    const next = data.hits[i];
                    return hit.id === next?.id && (!holdDateOrder || (hit.modified === next.modified && hit.score === next.score));
                }))
        ) {
            current = data;
            pending = null;
        } else {
            // Hold the order while reading and keep refreshing metadata for the displayed URLs.
            const byId = new Map(data.hits.map((hit) => [hit.id, hit]));
            current = {
                ...data,
                hits: current.hits.filter((hit) => byId.has(hit.id)).map((hit) => byId.get(hit.id))
            };
            pending = data;
        }
        render(hadVisibleHits && !pending && !reading, sameRun && !pageRequested);
    }
    async function refresh(force = false, extension = null) {
        choices();
        const req = requestParams();
        const legacy = classicOption();
        const key = JSON.stringify([
            req.toString(),
            legacy,
            params.get("urlmaskfilter"),
            params.get("prefermaskfilter")
        ]);
        const same = lastRequest === key;
        if (same && !extension && (!force || fetching)) {
            if (pending && $("auto-rank").checked) {
                current = pending;
                pending = null;
                render(true);
            } else render();
            return;
        }
        lastRequest = key;
        if ($("preview").open) $("preview").close();
        if (same && queued) publish(queued);
        controller?.abort();
        clearTimeout(updateTimer);
        queued = null;
        controller = new AbortController();
        const signal = controller.signal;
        if (!same) {
            current = null;
            pending = null;
            $("source-report").open = false;
        }
        if (!extension) lastDepth = null;
        alternatives = [];
        fetching = !!query() && !legacy;
        failure = "";
        render(false, same && !extension);
        if (!query()) return;
        if (legacy) {
            failure = "The “" + legacy + "” option uses classic search.";
            render();
            return;
        }
        const meanCount = Math.min(30, Math.max(0, parseInt(params.get("meanCount"), 10) || 0));
        const submitted = query();
        // The legacy suggester treats quotes as text and can put them inside its own quoted Solr filter.
        if (meanCount && !extension && !submitted.includes('"')) {
            fetch("../suggest.json?" + new URLSearchParams({ q: submitted, count: meanCount }), { signal })
                .then((response) => response.ok ? response.json() : null)
                .then((data) => {
                    if (!signal.aborted && Array.isArray(data?.[1])) {
                        alternatives = data[1].filter((word) => typeof word === "string" && word !== submitted).slice(0, meanCount);
                        render(false, true);
                    }
                })
                .catch(() => {
                    /* Suggestions are optional. */
                });
        }
        try {
            let cursor;
            do {
                const next = new URLSearchParams(extension ? {run: extension.run} : req);
                if (cursor) {
                    next.delete("query");
                    next.set("run", cursor.run);
                    next.set("after", cursor.revision);
                } else if (extension) next.set("more", extension.revision);
                const response = await fetch("yacysearch.json?" + next, {
                    signal,
                    cache: "no-store",
                    credentials: "same-origin"
                });
                if (signal.aborted) return;
                if (!response.ok) {
                    if (response.status === 401 || response.status === 403) {
                        queued = pending = current = null;
                        clearTimeout(updateTimer);
                    }
                    throw new Error(
                        {
                            400: "Check the query syntax and selected options.",
                            401: "Log in to search this peer.",
                            403: "Search access is disabled for this request.",
                            410: "This search expired. Submit it again.",
                            429: "Search rate limit reached. Try again later.",
                            503: "Search is temporarily unavailable."
                        }[response.status] || "Search failed (" + response.status + ")."
                    );
                }
                const data = await response.json();
                if (signal.aborted) return;
                if (cursor?.revision !== data.revision || cursor?.state !== data.state) {
                    data.received = data.hits.length;
                    await applyMasks(data, signal);
                    if (signal.aborted) return;
                    fetching = data.state === "RUNNING";
                    // A wave of stale peers or rejected rows can yield nothing publishable.
                    // Keep Next available, but ask for a new click before spending another budget.
                    if (extension && !fetching && data.received <= extension.received) lastDepth = depthKey(data);
                    // Show the first hits immediately. Keep polling while a burst of later replies
                    // settles into a single visual update, including the final revision of the run.
                    if (extension || !cards.size || !$("auto-rank").checked) {
                        clearTimeout(updateTimer);
                        queued = null;
                        publish(data, !!extension);
                    } else {
                        if (!queued)
                            updateTimer = setTimeout(() => {
                                if (signal.aborted || !queued) return;
                                const next = queued;
                                queued = null;
                                publish(next);
                            }, 300);
                        queued = data;
                    }
                }
                cursor = data;
            } while (cursor.state === "RUNNING" && !signal.aborted);
        } catch (e) {
            if (signal.aborted) return;
            fetching = false;
            failure = e.message;
            if (queued) {
                clearTimeout(updateTimer);
                const latest = queued;
                queued = null;
                publish(latest);
            } else render(false, true);
        }
    }
    $("searchform").addEventListener("submit", (e) => {
        e.preventDefault();
        const previousQuery = requestParams().toString();
        params.set("query", $("search").value.trim());
        params.delete("search");
        if ($("site").value.trim()) params.set("site", $("site").value.trim());
        else params.delete("site");
        if ($("collection").value.trim()) params.set("collection", $("collection").value.trim());
        else params.delete("collection");
        params.set("meanCount", $("meanCount").value || "0");
        for (const k of ["urlmaskfilter", "prefermaskfilter", "constraint"]) {
            if ($(k).value.trim()) params.set(k, $(k).value.trim());
            else params.delete(k);
        }
        if (requestParams().toString() !== previousQuery) {
            params.delete("startRecord");
            params.delete("facet");
        }
        save();
        refresh(true);
    });
    $("lang-select").addEventListener("change", () => {
        const lr = $("lang-select").value;
        document.cookie =
            "yacy-language=" + encodeURIComponent(lr) + "; Path=/; SameSite=Lax; Max-Age=" + (lr ? 31536000 : 0);
        change("lr", lr || null, true);
    });
    $("verify").addEventListener("change", () => change("verify", $("verify").value, true));
    $("indexof").addEventListener("change", () => change("indexof", $("indexof").checked ? "on" : null, true));
    $("domains").addEventListener("click", (e) => {
        const b = e.target.closest("button");
        if (b) change("contentdom", b.dataset.domain, true);
    });
    $("home-types").addEventListener("change", (e) => {
        if (e.target.name === "contentdom") change("contentdom", e.target.value);
    });
    for (const [id, key] of [
        ["resource", "resource"],
        ["strict", "strictContentDom"]
    ]) {
        $(id).addEventListener("click", (e) => {
            const b = e.target.closest("button");
            if (b) change(key, b.value, true);
        });
    }
    $("order").addEventListener("click", (e) => {
        const b = e.target.closest("button");
        if (!b) return;
        // An explicit sort uses all collected results, including the latest unpainted revision.
        current = queued || pending || current;
        queued = pending = null;
        clearTimeout(updateTimer);
        change("sort", b.value);
    });
    $("page-size").addEventListener("change", () => change("maximumRecords", $("page-size").value));
    $("auto-rank").addEventListener("change", () => change("autoRank", String($("auto-rank").checked)));
    $("resort").addEventListener("click", () => {
        if (pending) {
            current = pending;
            pending = null;
            render(true);
        }
    });
    $("close-preview").onclick = () => $("preview").close();
    $("preview-prev").onclick = () => showPreview(previewIndex - 1);
    $("preview-next").onclick = () => showPreview(previewIndex + 1);
    $("preview-jump").setAttribute("aria-label", "Jump to image");
    $("preview-jump").onchange = (e) => showPreview(e.target.selectedIndex);
    $("preview-source").textContent = "Visit source page ↗";
    $("preview-zoom").textContent = "Actual size";
    $("preview-zoom").onclick = () => {
        const stage = $("preview-stage");
        const actualSize = stage.classList.toggle("actual-size");
        $("preview-zoom").setAttribute("aria-pressed", String(actualSize));
        stage.scrollTop = stage.scrollLeft = 0;
    };
    $("preview").addEventListener("keydown", (e) => {
        if (e.defaultPrevented || e.isComposing || e.altKey || e.ctrlKey || e.metaKey || e.shiftKey) return;
        if (e.target.closest('input, textarea, select, [contenteditable]:not([contenteditable="false"]), audio, video')) return;
        // Enter and Space keep their native activation on links, buttons and disclosures.
        if ((e.key === "Enter" || e.key === " ") && e.target.closest("a, button, summary")) return;
        switch (e.key) {
            case "Backspace": case "PageUp": case "ArrowLeft": case "ArrowUp":
                e.preventDefault();
                showPreview(previewIndex - 1);
                break;
            case " ": case "PageDown": case "ArrowRight": case "ArrowDown":
                e.preventDefault();
                showPreview(previewIndex + 1);
                break;
            case "Escape": case "Enter":
                e.preventDefault();
                $("preview").close();
                break;
            case "f": case "F":
                e.preventDefault();
                $("preview-zoom").click();
                break;
        }
    });
    $("preview").addEventListener("close", () => {
        if ($("preview").open) return;
        previewItems = [];
        $("preview-jump").replaceChildren();
        $("preview-stage").removeAttribute("aria-busy");
        $("preview-stage").replaceChildren();
        $("preview-document").replaceChildren();
        // A peer update may have moved or replaced the thumbnail while the dialog was open.
        if (previewOrigin && (document.activeElement === document.body || $("preview").contains(document.activeElement))) {
            let tile = previewOrigin.closest(".gallery-tile");
            if (!tile?.isConnected || tile.hidden) {
                const key = tile?.dataset.imageKey;
                tile = [...results.querySelectorAll(".gallery-tile:not([hidden])")].find((item) => item.dataset.imageKey === key);
            }
            (tile?.querySelector("button") || $("gallery-tools").querySelector('[aria-pressed="true"]'))?.focus({ preventScroll: true });
        }
        previewOrigin = null;
        observeDisplayed();
    });
    $("gallery-tools").addEventListener("click", (e) => {
        const choice = e.target.closest("button");
        if (!choice) return;
        if (choice.value === galleryLayout) return;
        if (choice.value === "pages") params.delete("imageLayout");
        else params.set("imageLayout", choice.value);
        save();
        render();
    });
    $("filter-toggle").onclick = () => {
        $("filter-toggle").setAttribute("aria-expanded", String($("sidebar").classList.toggle("open")));
    };
    $("home-options").onclick = (e) => {
        e.preventDefault();
        const open = $("sidebar").classList.toggle("open");
        $("home-options").setAttribute("aria-expanded", String(open));
        $("advanced").open = open;
    };
    window.addEventListener("popstate", () => {
        params = new URLSearchParams(location.search);
        refresh();
    });
    window.addEventListener("pagehide", () => {
        controller?.abort();
        fetching = false;
        clearTimeout(updateTimer);
        queued = null;
    });
    window.addEventListener("pageshow", (e) => {
        if (e.persisted) refresh(true);
    });
    $("topmenu").hidden = !cfg.topmenu;
    $("account").hidden = !cfg.topmenu;
    $("menu-toggle").hidden = !cfg.topmenu;
    $("login").hidden = cfg.admin || cfg.login === false;
    $("home-greeting").textContent = cfg.greeting ?? "Your Own Search Engine";
    $("home-greeting").hidden = !$("home-greeting").textContent;
    $("chat").hidden = !cfg.chat;
    if (cfg.admin && cfg.username && cfg.login) {
        $("account-name").textContent = cfg.username;
        $("username").hidden = false;
    }
    const homepage = brandingURL(cfg.homepage);
    if (homepage) brand.href = homepage;
    if (cfg.logoAlt) {
        logo.alt = cfg.logoAlt;
        $("brand").title = cfg.logoAlt;
    }
    logo.addEventListener("error", () => {
        if (landing) largeLogo = standardLarge;
        else smallLogo = standardSmall;
        const fallback = landing ? largeLogo : smallLogo;
        if (logo.src !== fallback) logo.src = fallback;
    });
    if (!params.has("lr")) {
        const stored = document.cookie.match(/(?:^|;\s*)yacy-language=(lang_[a-z]{2,3})(?:;|$)/);
        if (stored) params.set("lr", stored[1]);
    }
    if (cfg.about) {
        $("about").hidden = false;
        $("about").querySelector("h3").textContent = cfg.aboutTitle;
        $("about").querySelector("p").textContent = cfg.about;
    }
    refresh();
    if (params.get("focus") !== "0") $("search").focus({ preventScroll: true });
}
if (typeof document !== "undefined") searchPage();
if (typeof module !== "undefined") module.exports = { collectView, facetValues, resultURL, selectionsOf };
