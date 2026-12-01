package io.ecochain.weaver.platform.application;

import java.net.URI;
import java.net.URISyntaxException;

/** Runtime and Studio addresses are metadata, never containers for credentials. */
public final class PublicRuntimeUrls {
    private PublicRuntimeUrls() {}

    public static void requireSafe(URI uri) {
        if (!isSafe(uri)) throw new IllegalArgumentException("Runtime URLs require HTTP(S), a host, and no credentials, query or fragment");
    }

    public static boolean isSafe(URI uri) {
        return uri != null && ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                && uri.getHost() != null && uri.getRawUserInfo() == null
                && uri.getRawQuery() == null && uri.getRawFragment() == null;
    }

    /** Legacy rows may predate validation. Expose only their origin; never echo private URL parts. */
    public static URI publicEndpoint(URI uri) {
        if (isSafe(uri)) return uri;
        if (uri == null || uri.getHost() == null || !("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())))
            return URI.create("https://invalid.invalid");
        try { return new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(), null, null, null); }
        catch (URISyntaxException failure) { return URI.create("https://invalid.invalid"); }
    }
}
