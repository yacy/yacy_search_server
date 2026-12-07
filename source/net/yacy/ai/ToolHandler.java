/**
 *  ToolHandler
 *  Copyright 2026 by Michael Peter Christen
 *  First released 06.02.2026 at https://yacy.net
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

package net.yacy.ai;

import java.net.InetAddress;

import org.json.JSONException;
import org.json.JSONObject;

public interface ToolHandler {

    JSONObject definition() throws JSONException;

    String execute(String arguments);

    int maxCallsPerTurn();
    
    public static String errorJson(String message) {
        try {
            JSONObject err = new JSONObject(true);
            err.put("error", message == null ? "error" : message);
            return err.toString();
        } catch (JSONException e) {
            return "{\"error\":\"" + (message == null ? "error" : message.replace("\"", "'")) + "\"}";
        }
    }

    /**
     * Check if a host resolves to a loopback, wildcard, link-local or private address.
     * Tools must not reach such hosts: requests from the peer itself to localhost are
     * granted administrator rights and private ranges expose internal services.
     *
     * @param host host name or IP literal
     * @return true if the host must not be contacted by a tool
     */
    public static boolean isBlockedHost(final String host) {
        if (host == null || host.isEmpty()) return true;
        try {
            for (final InetAddress a : InetAddress.getAllByName(host)) {
                if (a.isLoopbackAddress() || a.isAnyLocalAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress()
                        || (a.getAddress().length == 16 && (a.getAddress()[0] & 0xfe) == 0xfc)) return true;
            }
            return false;
        } catch (final Exception e) {
            return true;
        }
    }
}
