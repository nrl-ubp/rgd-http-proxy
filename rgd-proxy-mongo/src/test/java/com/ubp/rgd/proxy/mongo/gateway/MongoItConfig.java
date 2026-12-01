package com.ubp.rgd.proxy.mongo.gateway;

import com.mongodb.ConnectionString;
import com.mongodb.MongoCredential;

import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.Properties;

/**
 * The real MongoDB of the integration tests, from {@code mongo-it.properties}, each key overridable by
 * a system property or an environment variable ({@code mongo.it.url} / {@code MONGO_IT_URL}).
 */
record MongoItConfig(String url, String username, String password, String authSource, String database,
                     boolean createTestUser, boolean tls, boolean tlsAllowInvalidCertificates, boolean required) {

    static MongoItConfig load() {
        Properties file = new Properties();
        try (InputStream in = MongoItConfig.class.getResourceAsStream("/mongo-it.properties")) {
            if (in != null) {
                file.load(in);
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return new MongoItConfig(get(file, "url"), get(file, "username"), get(file, "password"),
                get(file, "auth-source"), get(file, "database"), Boolean.parseBoolean(get(file, "create-test-user")),
                Boolean.parseBoolean(get(file, "tls")), Boolean.parseBoolean(get(file, "tls-allow-invalid-certificates")),
                Boolean.parseBoolean(get(file, "required")));
    }

    private static String get(Properties file, String key) {
        String name = "mongo.it." + key;
        String value = System.getProperty(name);
        if (value == null) {
            value = System.getenv(name.toUpperCase(Locale.ROOT).replace('.', '_').replace('-', '_'));
        }
        if (value == null) {
            value = file.getProperty(name, "");
        }
        return value.trim();
    }

    ConnectionString connectionString() {
        return new ConnectionString(url);
    }

    String host() {
        String first = connectionString().getHosts().get(0);
        int colon = first.lastIndexOf(':');
        return colon > 0 && !first.endsWith("]") ? first.substring(0, colon) : first;
    }

    int port() {
        String first = connectionString().getHosts().get(0);
        int colon = first.lastIndexOf(':');
        return colon > 0 && !first.endsWith("]") ? Integer.parseInt(first.substring(colon + 1)) : 27017;
    }

    boolean useTls() {
        Boolean fromUrl = connectionString().getSslEnabled();
        return tls || Boolean.TRUE.equals(fromUrl);
    }

    /** @return the administrative credential, from the properties or the URL, {@code null} when none */
    MongoCredential credential() {
        if (!username.isEmpty()) {
            return MongoCredential.createCredential(username, authSource.isEmpty() ? "admin" : authSource,
                    password.toCharArray());
        }
        return connectionString().getCredential();
    }
}
