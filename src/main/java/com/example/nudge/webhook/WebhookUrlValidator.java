package com.example.nudge.webhook;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;

/** Rejects non-public webhook destinations immediately before delivery; outbound network policy is still required. */
final class WebhookUrlValidator {
    private WebhookUrlValidator() {
    }

    static void validate(String value) throws UnknownHostException {
        URI uri = URI.create(value);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getPort() != -1 && uri.getPort() != 443) {
            throw new IllegalArgumentException("Webhook URL is not allowed");
        }
        String host = uri.getHost().toLowerCase(java.util.Locale.ROOT);
        if (host.equals("localhost") || host.endsWith(".localhost") || host.endsWith(".local")) {
            throw new IllegalArgumentException("Webhook hostname is not public");
        }
        for (InetAddress address : InetAddress.getAllByName(host)) {
            if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                    || address.isSiteLocalAddress() || address.isMulticastAddress() || isSpecialIpv4(address)) {
                throw new IllegalArgumentException("Webhook address is not public");
            }
        }
    }

    private static boolean isSpecialIpv4(InetAddress address) {
        if (!(address instanceof Inet4Address)) {
            byte[] bytes = address.getAddress();
            return (bytes[0] & 0xfe) == 0xfc;
        }
        byte[] bytes = address.getAddress();
        int first = Byte.toUnsignedInt(bytes[0]);
        int second = Byte.toUnsignedInt(bytes[1]);
        return first == 0 || first == 100 && second >= 64 && second <= 127
                || first == 192 && second == 0 || first == 198 && (second == 18 || second == 19);
    }
}
