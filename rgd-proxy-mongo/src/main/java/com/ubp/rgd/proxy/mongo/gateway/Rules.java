package com.ubp.rgd.proxy.mongo.gateway;

import com.jayway.jsonpath.JsonPath;
import com.ubp.rgd.proxy.mongo.config.CollectionTransformConfig;
import com.ubp.rgd.proxy.mongo.config.MongoTransformConfig;
import com.ubp.rgd.proxy.mongo.config.Namespaces;
import com.ubp.rgd.proxy.sqlgateway.config.PhaseConfig;
import com.ubp.rgd.proxy.transform.config.EntityTransformConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.UUID;
import java.util.function.Function;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The transform configuration, compiled once: the JSON paths and the filter fields of each collection set. */
public final class Rules {

    private static final Logger LOG = LoggerFactory.getLogger(Rules.class);

    /** A configured value: its JsonPath, and the field it names in a query, {@code null} when none. */
    record Entry(EntityTransformConfig config, JsonPath path, String field) {
    }

    /** The compiled configuration of a set of collections. */
    static final class Collection {
        final CollectionTransformConfig config;
        /** The secrets manager to protect with, {@code null} for the engine's default. */
        final UUID secretsManager;
        final List<Entry> entries = new ArrayList<>();
        final Map<String, Entry> byField = new LinkedHashMap<>();

        Collection(CollectionTransformConfig config, UUID secretsManager) {
            this.config = config;
            this.secretsManager = secretsManager;
            for (EntityTransformConfig entity : config.getEntityTransformConfigs()) {
                String field = BsonPaths.filterField(entity.getJsonPath());
                Entry entry = new Entry(entity, JsonPath.compile(entity.getJsonPath()), field);
                entries.add(entry);
                if (field == null) {
                    LOG.info("The json path {} names no single field: it is protected in the documents, but neither in"
                            + " the query filters nor in the update operators", entity.getJsonPath());
                } else {
                    byField.putIfAbsent(field, entry);
                }
            }
        }

        PhaseConfig before() {
            return config.isBeforeActive() ? config.getBefore() : null;
        }

        PhaseConfig after() {
            return config.isAfterActive() ? config.getAfter() : null;
        }

        /** @return the entry of a field in dotted notation, {@code null} when it is not protected */
        Entry field(String dotted) {
            return byField.get(dotted);
        }

        /** @return the entries of the fields below a field, such as {@code addresses.city} below {@code addresses} */
        List<Entry> below(String dotted) {
            String prefix = dotted + ".";
            return byField.entrySet().stream().filter(e -> e.getKey().startsWith(prefix)).map(Map.Entry::getValue).toList();
        }
    }

    private final MongoTransformConfig config;
    private final List<Collection> collections = new ArrayList<>();
    private final Function<String, UUID> secretsManagers;
    private final UUID functionSecretsManager;

    /** Rules without secrets managers: the engine's default is used, as with FPE. */
    public Rules(MongoTransformConfig config) {
        this(config, label -> null);
    }

    /**
     * @param secretsManagers resolves a label of the secrets manager mapping file, blank for the default
     * @throws IllegalArgumentException when the configuration names a label the mapping file does not declare
     */
    public Rules(MongoTransformConfig config, Function<String, UUID> secretsManagers) {
        this.config = config;
        this.secretsManagers = secretsManagers;
        for (CollectionTransformConfig collection : config.getCollections()) {
            collections.add(new Collection(collection, resolve(collection.getSecretsManager(),
                    "the collections " + collection.getCollections())));
        }
        this.functionSecretsManager = resolve(config.getTransformFunction() == null ? null
                : config.getTransformFunction().getSecretsManager(), "transform-function");
    }

    private UUID resolve(String label, String where) {
        try {
            return secretsManagers.apply(label);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("secrets-manager of " + where + ": " + e.getMessage(), e);
        }
    }

    public static Rules empty() {
        return new Rules(new MongoTransformConfig());
    }

    PhaseConfig transformFunction() {
        return config.getTransformFunction() == null ? new PhaseConfig() : config.getTransformFunction();
    }

    /**
     * The secrets manager of a transform() call.
     *
     * @param jurisdiction its jurisdiction argument; the transform-function label, then the default, when blank
     * @throws IllegalArgumentException for an unknown jurisdiction
     */
    UUID functionSecretsManager(String jurisdiction) {
        return jurisdiction == null || jurisdiction.isBlank() ? functionSecretsManager : secretsManagers.apply(jurisdiction);
    }

    /** @return the rules of a collection, {@code null} when it is not protected */
    Collection find(String database, String collection) {
        if (database == null || collection == null) {
            return null;
        }
        for (Collection rules : collections) {
            if (rules.config.matches(database, collection)) {
                return rules;
            }
        }
        return null;
    }

    Collection find(String namespace) {
        String[] parts = Namespaces.split(namespace);
        return parts == null ? null : find(parts[0], parts[1]);
    }

    public int size() {
        return collections.size();
    }
}
