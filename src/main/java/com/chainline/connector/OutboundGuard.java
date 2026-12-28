package com.chainline.connector;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;

public final class OutboundGuard {
    private OutboundGuard() {}

    public static void check(URI uri) {
        if (uri == null || uri.getScheme() == null) {
            throw new IllegalArgumentException("Outbound URL must use http or https");
        }
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IllegalArgumentException("Outbound URL must use http or https");
        }
        if (uri.getUserInfo() != null) {
            throw new IllegalArgumentException("Outbound URL must not include credentials");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Outbound URL host is required");
        }
        String lower = host.toLowerCase(Locale.ROOT);
        if (lower.equals("metadata")
                || lower.equals("metadata.google.internal")
                || lower.endsWith(".metadata.google.internal")) {
            throw new IllegalArgumentException("Outbound URL host is not allowed");
        }
        try {
            for (InetAddress address : InetAddress.getAllByName(host)) {
                if (address.isAnyLocalAddress() || address.isLinkLocalAddress() || address.isMulticastAddress()) {
                    throw new IllegalArgumentException("Outbound URL resolves to a blocked address");
                }
            }
        } catch (UnknownHostException ex) {
            throw new IllegalArgumentException("Outbound URL host could not be resolved");
        }
    }
}
