package com.fishbowl.app.services;

/** Keeps API keys out of URLs and log messages. */
public final class ApiKeyRedactor {

    private ApiKeyRedactor() {}

    /** Removes the apiKey query parameter; callers send the key in the X-Api-Key header instead. */
    public static String stripFromUrl(String url) {
        if (url == null) return null;
        return url.replaceAll("(?i)([?&])apikey=[^&#]*&?", "$1").replaceAll("[?&](?=#|$)", "");
    }

    /** Masks key values in free text such as an HTTP error body. */
    public static String redact(String text) {
        if (text == null) return null;
        return text.replaceAll("(?i)(api_?key=)[^&\\s\"]+", "$1***")
                .replaceAll("(?i)\\b[0-9a-f]{32}\\b", "***");
    }
}