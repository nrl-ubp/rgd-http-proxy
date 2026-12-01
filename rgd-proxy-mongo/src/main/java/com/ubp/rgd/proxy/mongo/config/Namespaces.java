package com.ubp.rgd.proxy.mongo.config;

/**
 * Namespaces ({@code database.collection}) and their patterns. A collection name may hold dots: the
 * database is what precedes the first one.
 */
public final class Namespaces {

    public static final String ANY = "*";

    private Namespaces() {
    }

    /** @return {database, collection}, or {@code null} when the namespace holds no dot */
    public static String[] split(String namespace) {
        if (namespace == null) {
            return null;
        }
        int dot = namespace.indexOf('.');
        if (dot <= 0 || dot == namespace.length() - 1) {
            return null;
        }
        return new String[]{namespace.substring(0, dot), namespace.substring(dot + 1)};
    }

    /**
     * @param pattern {@code db.collection}, {@code *.collection}, {@code db.*} or {@code *.*}
     */
    public static boolean matches(String pattern, String database, String collection) {
        String[] parts = split(pattern == null ? null : pattern.trim());
        if (parts == null) {
            return false;
        }
        return (ANY.equals(parts[0]) || parts[0].equals(database)) && (ANY.equals(parts[1]) || parts[1].equals(collection));
    }
}
