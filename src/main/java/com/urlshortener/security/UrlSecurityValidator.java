package com.urlshortener.security;

import com.urlshortener.exception.InvalidUrlException;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Set;

public final class UrlSecurityValidator {
    private static final int MAX_URL_LENGTH = 2048;
    private static final Set<String> BLOCKLISTED_DOMAINS = Set.of(
            "phishing.test",
            "malware.test",
            "botnet.test",
            "phishing.example",
            "malware.example"
    );

    private final boolean blockPrivateAddresses;

    public UrlSecurityValidator() {
        this(true);
    }

    public UrlSecurityValidator(boolean blockPrivateAddresses) {
        this.blockPrivateAddresses = blockPrivateAddresses;
    }

    public void validate(String url) {
        if (url == null || url.isBlank()) {
            throw new InvalidUrlException("URL must not be blank");
        }
        if (url.length() > MAX_URL_LENGTH) {
            throw new InvalidUrlException("URL exceeds maximum length of " + MAX_URL_LENGTH);
        }

        final URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            throw new InvalidUrlException("URL is malformed", e);
        }

        String scheme = uri.getScheme();
        if (scheme == null
                || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw new InvalidUrlException("URL scheme must be http or https");
        }
        if (uri.getRawUserInfo() != null) {
            throw new InvalidUrlException("User information is not allowed in URL");
        }
        if (uri.getHost() == null) {
            throw new InvalidUrlException("URL must contain a valid host");
        }

        String host = uri.getHost().toLowerCase(Locale.ROOT);
        validateHostSyntax(host);

        if (isBlocklisted(host)) {
            throw new InvalidUrlException("Domain is blocklisted");
        }

        if (blockPrivateAddresses) {
            validateAddress(host);
        }
    }

    public void validateUrl(String url) {
        validate(url);
    }

    private void validateHostSyntax(String host) {
        if (host.isEmpty() || host.length() > 253) {
            throw new InvalidUrlException("URL must contain a valid host");
        }
        if (host.indexOf('%') >= 0) {
            throw new InvalidUrlException("URL must contain a valid host");
        }
        if (host.contains(":")) {
            return;
        }
        if (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        if (host.isEmpty()) {
            throw new InvalidUrlException("URL must contain a valid host");
        }
        for (String label : host.split("\\.", -1)) {
            if (label.isEmpty() || label.length() > 63) {
                throw new InvalidUrlException("URL must contain a valid host");
            }
            if (label.charAt(0) == '-' || label.charAt(label.length() - 1) == '-') {
                throw new InvalidUrlException("URL must contain a valid host");
            }
            for (int i = 0; i < label.length(); i++) {
                char c = label.charAt(i);
                if (!(Character.isLetterOrDigit(c) || c == '-')) {
                    throw new InvalidUrlException("URL must contain a valid host");
                }
            }
        }
    }

    private boolean isBlocklisted(String host) {
        for (String domain : BLOCKLISTED_DOMAINS) {
            if (host.equals(domain) || host.endsWith("." + domain)) {
                return true;
            }
        }
        return false;
    }

    private void validateAddress(String host) {
        if (host.equals("localhost") || host.endsWith(".localhost")) {
            throw new InvalidUrlException("Private or local addresses are not allowed");
        }

        try {
            InetAddress[] addresses = InetAddress.getAllByName(host);
            for (InetAddress address : addresses) {
                if (address.isAnyLocalAddress()
                        || address.isLoopbackAddress()
                        || address.isLinkLocalAddress()
                        || address.isSiteLocalAddress()) {
                    throw new InvalidUrlException("Private or local addresses are not allowed");
                }
            }
        } catch (UnknownHostException e) {
            throw new InvalidUrlException("URL host could not be resolved", e);
        }
    }
}
