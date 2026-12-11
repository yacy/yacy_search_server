// SPDX-License-Identifier: GPL-2.0-or-later
// Run with Node.js. Only capture needs Playwright and a browser.
"use strict";
const fs = require("node:fs");
const path = require("node:path");
const {parseArgs} = require("node:util");
const {createHash} = require("node:crypto");
const readline = require("node:readline/promises");

const engines = ["classic", "ir"];
const read = file => JSON.parse(fs.readFileSync(file, "utf8"));

function queries() {
    return fs.readFileSync(path.join(__dirname, "queries.tsv"), "utf8").trimEnd().split("\n").slice(1).map(line => {
        const [id, domain, query, intent] = line.split("\t");
        return {id, domain, query, intent};
    });
}

// Installed before navigation. performance.now() starts at navigation, so it includes server wait.
// Observe the ranked page (including rows below the fold) at most once per 50 ms.
function observe({domain, engine, windowMs}) {
    if (window !== window.top) return;
    const seen = new Map();
    const sample = window.yacyComparison = {top: [], seen: [], atMs: null, ready: false, error: "", scope: null};
    let previous = -Infinity;
    function frame() {
        const now = performance.now();
        if (now > windowMs) return;
        requestAnimationFrame(frame);
        if (now - previous < 50) return;
        previous = now;
        sample.atMs = Math.round(now);
        const ir = engine === "ir";
        sample.ready = !!document.querySelector(ir ? "#resultscontainer" : "input#search[name=query]");
        if (!ir) {
            sample.error = document.querySelector(".alert-danger")?.textContent.trim() || "";
            sample.scope = document.querySelector("input[name=resource]#resource")?.value;
            const count = document.getElementById("remotePeerCount")?.textContent.trim();
            if (count && /^\d+$/.test(count)) sample.contributingPeers = Number(count);
        }
        const image = domain === "image";
        const selector = image ? (ir ? "#resultscontainer .gallery-tile" : ".thumbcontainer")
                               : (ir ? "#resultscontainer .searchresults" : ".searchresults");
        const top = new Set();
        for (const row of document.querySelectorAll(selector)) {
            const box = row.getBoundingClientRect();
            if (!box.width || !box.height || row.closest("[hidden], .hidden, .laterpage, .earlierpage")
                    || getComputedStyle(row).visibility === "hidden") continue;
            const link = row.querySelector(".linktitle a[href]");
            const raw = image ? row.dataset.imageKey || row.querySelector("img[data-original]")?.dataset.original : link?.href;
            if (!raw) continue;
            let url;
            try { url = new URL(raw, document.baseURI); } catch { continue; }
            if (!["http:", "https:", "ftp:"].includes(url.protocol)) continue;
            url.hash = "";
            const key = url.href;
            if (top.has(key)) continue;
            top.add(key);
            const title = image ? row.querySelector("figcaption strong, .highslide-caption a")?.textContent : link.textContent;
            const snippet = image ? "" : row.querySelector(".snippet")?.textContent;
            const item = seen.get(key) || {url: key, firstMs: sample.atMs};
            item.title = (title || "").trim();
            item.snippet = (snippet || "").trim();
            seen.set(key, item);
            if (top.size === 10) break;
        }
        sample.top = [...top];
        sample.seen = [...seen.values()];
    }
    requestAnimationFrame(frame);
}

async function capturePage(browser, base, test, scope, engine, windowMs) {
    const context = await browser.newContext({viewport: {width: 1280, height: 900}, locale: "de-DE"});
    try {
        const page = await context.newPage();
        const url = new URL(engine === "ir" ? "ir/yacysearch.html" : "yacysearch.html", base);
        url.search = new URLSearchParams({query: test.query, contentdom: test.domain, resource: scope,
            maximumRecords: "10", startRecord: "0", strictContentDom: "false", meanCount: "0", verify: "false", autoRank: "true"});
        const api = new URL("ir/yacysearch.json", base);
        const replies = [];
        const failures = new Set();
        // Keep a benchmark observation from submitting displayed-result URLs to the crawler.
        await page.route(u => u.origin === api.origin && u.pathname === api.pathname, route => {
            if (route.request().method() === "POST" && route.request().headers()["x-yacy-display"] === "1") {
                return route.fulfill({json: {acknowledged: true}});
            }
            return route.continue();
        });
        let irScope, irState, reports = [];
        const contributingPeers = new Set();
        page.on("response", response => {
            const u = new URL(response.url());
            if (u.origin !== api.origin) return;
            if (u.pathname === api.pathname && response.request().method() === "GET") {
                replies.push(response.json().then(data => {
                    if (data.resource) irScope = data.resource;
                    if (data.state) irState = data.state;
                    if (data.reports) reports = data.reports.map(({stage, outcome}) => ({stage, outcome}));
                    for (const hit of data.hits || []) {
                        for (const source of hit.sources) if (source !== "local") contributingPeers.add(source);
                    }
                }).catch(() => failures.add("Unreadable IR response")));
                if (!response.ok()) failures.add("IR HTTP " + response.status());
            } else if (u.pathname.endsWith("/yacysearchitem.html") && !response.ok()) {
                failures.add("Classic result HTTP " + response.status());
            }
        });
        page.on("pageerror", e => failures.add(e.message));
        await page.addInitScript(observe, {domain: test.domain, engine, windowMs});
        const response = await page.goto(url.href, {waitUntil: "commit", timeout: windowMs});
        if (!response?.ok() || new URL(page.url()).pathname !== url.pathname) {
            throw new Error("Navigation: HTTP " + response?.status() + " at " + page.url());
        }
        await page.waitForFunction(ms => performance.now() >= ms, windowMs, {timeout: windowMs + 2000});
        const sample = await page.evaluate(() => window.yacyComparison);
        await Promise.race([Promise.all(replies), new Promise(resolve => setTimeout(resolve, 200))]);
        if (!sample?.ready) throw new Error("Results page unavailable within observation window");
        const effective = engine === "ir" ? irScope : sample.scope;
        if (effective !== scope) failures.add("Effective scope: " + (effective || "unknown"));
        if (sample.error) failures.add(sample.error);
        const incomplete = reports.filter(r => ["FAILED","TIMED_OUT","UNSUPPORTED","CANCELLED"].includes(r.outcome));
        if (reports.length && incomplete.length === reports.length && !sample.seen.length && irState !== "RUNNING") {
            failures.add("Retrieval did not complete: " + [...new Set(incomplete.map(r => r.outcome))].join(", "));
        }
        return {...sample, scope: effective, error: [...failures].join("; "), irState, incomplete,
            contributingPeers: engine === "ir" ? contributingPeers.size : sample.contributingPeers};
    } catch (e) {
        return {error: e.message, top: [], seen: []};
    } finally {
        await context.close();
    }
}

function metrics(sample, ratings) {
    const helpful = sample.seen.filter(item => ratings[item.url] === true);
    const first = helpful.length ? Math.min(...helpful.map(item => item.firstMs)) : null;
    const pending = sample.seen.some(item => ratings[item.url] == null && (first === null || item.firstMs < first));
    return {
        first, pending,
        relevant: sample.top.filter(url => ratings[url] === true),
        unjudged: sample.top.filter(url => ratings[url] == null).length
    };
}

function report(trace, grades) {
    const lines = [`Peer ${trace.peer} | ${trace.scope} | ${trace.windowMs} ms | ${trace.label} | ${trace.started}`];
    for (const round of new Set(trace.pairs.map(pair => pair.round))) {
        const pairs = trace.pairs.filter(pair => pair.round === round);
        const valid = pairs.filter(pair => engines.every(engine => !pair[engine].error));
        const judged = valid.map(pair => engines.map(engine => metrics(pair[engine], grades[pair.test.id] || {})));
        const quality = judged.filter(pair => pair.every(m => !m.unjudged));
        const times = judged.filter(pair => pair.every(m => m.first !== null && !m.pending));
        lines.push(`Round ${round}: comparable pairs ${valid.length}/${pairs.length}.`);
        if (quality.length) {
            const means = engines.map((_, i) => (quality.reduce((sum, pair) => sum + pair[i].relevant.length, 0) / quality.length).toFixed(2));
            lines.push(`Mean helpful hits in top 10 (classic / ir): ${means.join(" / ")} over ${quality.length} fully judged pairs.`);
        }
        if (times.length) {
            const medians = engines.map((_, i) => {
                const ms = times.map(pair => pair[i].first).sort((a, b) => a - b);
                return (ms[Math.floor((ms.length - 1) / 2)] + ms[Math.floor(ms.length / 2)]) / 2;
            });
            lines.push(`Median first helpful in ms (classic / ir): ${medians.join(" / ")} over ${times.length} pairs with a known time on both sides.`);
        }
    }
    for (const pair of trace.pairs) {
        const q = pair.test;
        lines.push(`\n${q.id} · ${q.query} · round ${pair.round} (${pair.order.join(" → ")})`);
        for (const engine of engines) {
            const sample = pair[engine];
            if (sample.error) { lines.push(engine + " ERROR: " + sample.error); continue; }
            const m = metrics(sample, grades[q.id] || {});
            let time = m.first === null ? "none in window" : m.first + " ms";
            if (m.pending) time = m.first === null ? "unjudged" : "at most " + time;
            const peers = trace.scope === "global" ? "; peer contributors: " + (sample.contributingPeers ?? "unknown") : "";
            lines.push(`${engine}: first helpful ${time}; helpful in top 10: ${m.relevant.length}; unjudged: ${m.unjudged}; returned: ${sample.top.length}${peers}`);
            if (sample.incomplete?.length) lines.push("  incomplete: " + [...new Set(sample.incomplete.map(r => r.stage + " " + r.outcome))].join(", "));
            const other = pair[engine === "classic" ? "ir" : "classic"];
            if (!other.error) {
                for (const url of m.relevant.filter(url => !other.top.includes(url))) {
                    lines.push(`  only in ${engine} final top 10: ${url}`);
                }
            }
        }
    }
    return lines.join("\n");
}

function save(file, value) {
    // Replace complete JSON atomically so a stopped run can still be scored.
    const tmp = file + "." + process.pid + ".tmp";
    try {
        fs.writeFileSync(tmp, JSON.stringify(value, null, 2) + "\n", {flag: "wx", mode: 0o600});
        fs.renameSync(tmp, file);
    } finally { fs.rmSync(tmp, {force: true}); }
}

async function main() {
    const {positionals: [action, file, ratings], values} = parseArgs({allowPositionals: true, options: {
        peer: {type: "string", default: "http://localhost:8090/"}, scope: {type: "string", default: "local"},
        case: {type: "string", multiple: true}, seconds: {type: "string", default: "8"}, rounds: {type: "string", default: "1"},
        label: {type: "string", default: ""}, browser: {type: "string"}
    }});
    if (action === "cases") {
        for (const q of queries()) console.log([q.id, q.domain, q.query, q.intent].join("\t"));
        return;
    }
    if (!file || !["capture", "judge", "report"].includes(action) || (action === "judge" && !ratings)) {
        throw new Error("Usage: compare.cjs cases | capture TRACE [--peer URL --case ID --scope local|global --rounds N --seconds N --label ID --browser PATH] | judge TRACE RATINGS | report TRACE [RATINGS]");
    }
    if (action === "capture") {
        const peer = new URL(values.peer);
        if (!["http:", "https:"].includes(peer.protocol) || peer.username || peer.password || peer.search || peer.hash) throw new Error("Expected an HTTP(S) peer base URL");
        if (!peer.pathname.endsWith("/")) peer.pathname += "/";
        const rounds = Number(values.rounds), seconds = Number(values.seconds);
        if (!Number.isInteger(rounds) || rounds < 1 || !Number.isFinite(seconds) || seconds < 1 || seconds > 120
                || !["local", "global"].includes(values.scope)) throw new Error("Check --rounds, --seconds (1–120) and --scope.");
        const cases = queries().filter(q => !values.case || values.case.includes(q.id));
        if (values.case?.some(id => !cases.some(q => q.id === id))) throw new Error("Unknown --case. List IDs with cases.");
        const {chromium} = require("playwright");
        const browser = await chromium.launch({executablePath: values.browser});
        try {
            const trace = {version: 1, suiteSha256: createHash("sha256").update(JSON.stringify(queries())).digest("hex"),
                started: new Date().toISOString(), peer: peer.href, scope: values.scope,
                browser: browser.version(), windowMs: seconds * 1000, label: values.label, pairs: []};
            fs.writeFileSync(file, JSON.stringify(trace), {flag: "wx", mode: 0o600});
            for (let round = 1; round <= rounds; round++) {
                for (const [i, test] of cases.entries()) {
                    const order = (i + round) % 2 ? engines : [...engines].reverse();
                    const pair = {test, round, order};
                    for (const engine of order) {
                        pair[engine] = await capturePage(browser, peer, test, values.scope, engine, trace.windowMs);
                        console.error(test.id, round, engine, pair[engine].error || pair[engine].top.length + " hits");
                        if (pair[engine].error) process.exitCode = 1;
                    }
                    trace.pairs.push(pair);
                    save(file, trace);
                }
            }
        } finally { await browser.close(); }
        return;
    }
    const trace = read(file);
    if (trace.version !== 1 || !Array.isArray(trace.pairs)) throw new Error("Unknown trace format.");
    if (ratings && path.resolve(ratings) === path.resolve(file)) throw new Error("Trace and ratings need separate files.");
    if (action === "judge" && !fs.existsSync(ratings)) fs.writeFileSync(ratings, "{}\n", {flag: "wx", mode: 0o600});
    const grades = ratings ? read(ratings) : {};
    if (action === "report") { console.log(report(trace, grades)); return; }
    const prompt = readline.createInterface({input: process.stdin, output: process.stdout});
    try {
        for (const id of new Set(trace.pairs.map(p => p.test.id))) {
            const pairs = trace.pairs.filter(p => p.test.id === id);
            console.log("\n" + pairs[0].test.query + " — " + pairs[0].test.intent);
            const pool = new Map();
            for (const pair of pairs) for (const engine of engines) {
                if (!pair[engine].error) for (const item of pair[engine].seen) pool.set(item.url, item);
            }
            const labels = grades[id] ||= {};
            for (const url of [...pool.keys()].sort()) {
                if (labels[url] != null) continue;
                const item = pool.get(url);
                // Peer-provided metadata is plain text, including on an interactive terminal.
                for (const value of [item.title, url, item.snippet]) console.log(value.replace(/[\u0000-\u001f\u007f-\u009f]/g, " "));
                let answer;
                do { answer = (await prompt.question("Helpful? [y/n/Enter to skip/q to quit] ")).trim().toLowerCase(); }
                while (!["y", "n", "", "q"].includes(answer));
                if (answer === "q") return;
                if (answer) { labels[url] = answer === "y"; save(ratings, grades); }
            }
        }
    } finally { prompt.close(); }
}

module.exports = {observe, metrics, report, capturePage, queries};
if (require.main === module) main().catch(e => { console.error(e.message); process.exitCode = 1; });
