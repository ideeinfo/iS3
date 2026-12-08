package com.tongji.is3.poc.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.util.regex.Pattern;

final class InternalClientNetwork {
    private static final String HEADER = "X-Real-IP";
    private static final String OCTET = "(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])";
    private static final Pattern LAN = Pattern.compile("192\\.168\\." + OCTET + "\\." + OCTET);

    private InternalClientNetwork() {}

    static boolean allowsDirectory(HttpServletRequest request) {
        // Public 443 overwrites X-Real-IP. The 8443 ingress, API port and Docker peers are already restricted.
        var values = request.getHeaders(HEADER);
        if (!values.hasMoreElements()) return true;
        String peer = values.nextElement();
        return !values.hasMoreElements() && LAN.matcher(peer).matches();
    }
}
