/**
 *  searchfeed
 *  Copyright 2026 by Michael Peter Christen
 *  First released 02.12.2026 at https://yacy.net
 *
 *  This library is free software; you can redistribute it and/or
 *  modify it under the terms of the GNU Lesser General Public
 *  License as published by the Free Software Foundation; either
 *  version 2.1 of the License, or (at your option) any later version.
 *
 *  This library is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU
 *  Lesser General Public License for more details.
 *
 *  You should have received a copy of the GNU Lesser General Public License
 *  along with this program in the file lgpl21.txt
 *  If not, see <http://www.gnu.org/licenses/>.
 */

package net.yacy.htroot.ir;

import java.net.URI;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Pattern;

import net.yacy.cora.protocol.RequestHeader;
import net.yacy.document.parser.html.CharacterCoding;
import net.yacy.ir.SearchCandidate;
import net.yacy.ir.SearchExecution;
import net.yacy.server.serverObjects;
import net.yacy.server.serverSwitch;

/** Script-free reading view of the same search snapshot that is published as RSS. */
public final class searchfeed {
    private static final Pattern INVALID_XML = Pattern.compile("[^\\x09\\x0A\\x0D\\x20-\\x{D7FF}\\x{E000}-\\x{FFFD}\\x{10000}-\\x{10FFFF}]");

    public static serverObjects respond(final RequestHeader header, final serverObjects post, final serverSwitch env) throws org.json.JSONException {
        return yacysearch.respond(header, post, env, true);
    }

    static void putText(final serverObjects prop, final String key, final String text) {
        // A single invalid character from an indexed document would break the whole XML feed.
        prop.putXML(key, INVALID_XML.matcher(text).replaceAll(""));
    }

    static void putResults(final serverObjects prop, final SearchExecution.Snapshot snapshot, final Set<String> excludedHosts,
            final boolean images, final boolean preview, final boolean fullViewingRights) {
        int count = 0;
        int localCount = 0;
        int remoteCount = 0;
        for (final var hit : snapshot.hits()) {
            final var doc = hit.document();
            if (!yacysearch.visible(doc, excludedHosts)) continue;
            final String key = "items_" + count++ + "_";
            final String url = doc.url().toString();
            prop.putXML(key + "url", url);
            putText(prop, key + "title", doc.title() == null || doc.title().isBlank() ? url : doc.title());
            final List<String> topics = doc.display().facets().getOrDefault("topics", List.of());
            final String snippet = doc.display().snippet().strip();
            final String passage = doc.display().passage();
            String description = snippet;
            if (!passage.isEmpty() && !passage.equalsIgnoreCase(doc.title())) {
                final String shortText = snippet.toLowerCase(Locale.ROOT);
                final String longText = passage.toLowerCase(Locale.ROOT);
                if (!shortText.contains(longText)) description = longText.contains(shortText) ? passage : snippet + " … " + passage;
            }
            if (description.isEmpty()) {
                final StringJoiner metadata = new StringJoiner(" · ");
                if (!topics.isEmpty()) metadata.add(String.join(", ", topics));
                if (!doc.display().mime().isBlank()) metadata.add(doc.display().mime());
                if (doc.language() != null && !doc.language().isBlank()) metadata.add(doc.language());
                if (doc.bodyLength() != null && doc.bodyLength() > 0) metadata.add(doc.bodyLength() + " words");
                description = metadata.toString();
            }
            // RSS readers can interpret descriptions as HTML after parsing the XML.
            putText(prop, key + "description", preview ? description : CharacterCoding.unicode2xml(description, true));
            if (!preview) {
                prop.put(key + "topics", topics.size());
                for (int i = 0; i < topics.size(); i++) putText(prop, key + "topics_" + i + "_name", topics.get(i));
            }

            final List<String> authors = doc.display().facets().getOrDefault("authors", List.of());
            prop.put(key + "authors", authors.size());
            for (int i = 0; i < authors.size(); i++) putText(prop, key + "authors_" + i + "_name", authors.get(i));
            prop.put(key + "language", doc.language() != null && !doc.language().isBlank());
            if (doc.language() != null) putText(prop, key + "language_value", doc.language());
            prop.put(key + "modified", doc.modified() != null);
            if (doc.modified() != null) {
                prop.put(key + "modified_iso", doc.modified().toString());
                if (preview) prop.put(key + "modified_day", doc.modified().atZone(ZoneOffset.UTC).toLocalDate().toString());
            }

            final boolean local = hit.sources().contains(SearchCandidate.Source.LOCAL_SOLR);
            final boolean remote = hit.sources().size() > (local ? 1 : 0);
            if (local) localCount++;
            if (remote) remoteCount++;
            if (preview) {
                prop.put(key + "origin", local && remote ? "Local index + peers" : local ? "Local index" : "Peers");
            } else {
                int sourceCount = 0;
                for (final var source : hit.sources()) {
                    prop.put(key + "sources_" + sourceCount++ + "_id", source.peerHash() == null ? "local" : source.peerHash());
                }
                prop.put(key + "sources", sourceCount);
            }

            if (images) {
                final Set<String> candidates = new LinkedHashSet<>();
                if (doc.display().mime().startsWith("image/")) candidates.add(url);
                candidates.addAll(doc.display().media());
                int mediaCount = 0;
                for (final String candidate : candidates) {
                    try {
                        final URI image = URI.create(candidate);
                        if (image.getHost() == null || image.getUserInfo() != null
                                || !("http".equalsIgnoreCase(image.getScheme()) || "https".equalsIgnoreCase(image.getScheme()))) continue;
                    } catch (final IllegalArgumentException invalid) { continue; }
                    if (preview) {
                        final String thumb = yacysearch.imageUrl(candidate, false, fullViewingRights);
                        if (thumb.isEmpty()) continue;
                        prop.put(key + "thumbnail", true);
                        prop.putXML(key + "thumbnail_src", thumb);
                        break;
                    }
                    prop.putXML(key + "media_" + mediaCount++ + "_url", candidate);
                }
                prop.put(key + "media", mediaCount);
            }
        }
        final boolean partial = snapshot.state() != SearchExecution.State.FINISHED || snapshot.reports().stream()
                .anyMatch(r -> switch (r.outcome()) {
                    case FAILED, TIMED_OUT, CANCELLED, UNSUPPORTED -> true;
                    default -> false;
                });
        prop.put("items", count);
        if (preview) {
            prop.put("searched_count", count);
            prop.put("searched_localCount", localCount);
            prop.put("searched_remoteCount", remoteCount);
        } else {
            prop.put("count", count);
            prop.put("feedInfo_partial", Boolean.toString(partial));
        }
        prop.put("partial", partial);
        prop.put("empty", count == 0);
    }
}
