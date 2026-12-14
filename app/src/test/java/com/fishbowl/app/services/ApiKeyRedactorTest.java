package com.fishbowl.app.services;

import org.junit.Assert;
import org.junit.Test;

public class ApiKeyRedactorTest {

    private static final String KEY = "0123456789abcdef0123456789abcdef";

    @Test
    public void removesTheKeyFromUrls() {
        Assert.assertEquals("http://127.0.0.1:7878/api/v3/rootfolder",
                ApiKeyRedactor.stripFromUrl("http://127.0.0.1:7878/api/v3/rootfolder?apiKey=" + KEY));
        Assert.assertEquals("http://h/lookup?term=a&page=2",
                ApiKeyRedactor.stripFromUrl("http://h/lookup?term=a&apikey=" + KEY + "&page=2"));
        Assert.assertEquals("http://h/lookup?term=a",
                ApiKeyRedactor.stripFromUrl("http://h/lookup?term=a&apiKey=" + KEY));
        Assert.assertEquals("http://h/lookup?term=a",
                ApiKeyRedactor.stripFromUrl("http://h/lookup?apiKey=" + KEY + "&term=a"));
    }

    @Test
    public void masksKeysInErrorText() {
        String body = "{\"name\":\"apiKey\",\"value\":\"" + KEY + "\"} at http://h?apikey=short";
        String clean = ApiKeyRedactor.redact(body);
        Assert.assertFalse(clean.contains(KEY));
        Assert.assertFalse(clean.contains("short"));
    }
}