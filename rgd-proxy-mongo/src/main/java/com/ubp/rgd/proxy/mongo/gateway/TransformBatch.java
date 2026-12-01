package com.ubp.rgd.proxy.mongo.gateway;

import com.ubp.rgd.proxy.sqlgateway.PhaseContexts;
import com.ubp.rgd.proxy.sqlgateway.config.PhaseConfig;
import com.ubp.rgd.proxy.transform.EndPointTransformer;
import com.ubp.rgd.proxy.transform.TransformException;
import com.ubp.rgd.proxy.transform.model.MappedValue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.List;
import java.util.Map;

/**
 * The values of a message to transform, grouped by phase: one transformer call per phase, then every
 * value is written back where it was found.
 */
final class TransformBatch {

    /** A value to transform and how to write its result back. */
    interface Slot {
        List<MappedValue> values();

        void apply() throws TransformException;
    }

    private record Group(PhaseConfig phase, UUID secretsManager, String defaultAction, String label, List<Slot> slots) {
    }

    /** A phase object and a secrets manager. */
    private record Key(PhaseIdentity phase, UUID secretsManager) {
    }

    /** Compares phases by identity, as two phases may be equal without being the same. */
    private record PhaseIdentity(PhaseConfig phase) {
        @Override
        public boolean equals(Object other) {
            return other instanceof PhaseIdentity that && that.phase == phase;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(phase);
        }
    }

    private final Map<Key, Group> groups = new LinkedHashMap<>();

    /**
     * @param secretsManager the secrets manager to transform with; {@code null} for the engine's default when
     *                       protecting, and for the secrets manager of each token when unprotecting
     */
    void add(PhaseConfig phase, UUID secretsManager, String defaultAction, String label, Slot slot) {
        groups.computeIfAbsent(new Key(new PhaseIdentity(phase), secretsManager),
                key -> new Group(phase, secretsManager, defaultAction, label, new ArrayList<>())).slots().add(slot);
    }

    boolean isEmpty() {
        return groups.values().stream().allMatch(group -> group.slots().isEmpty());
    }

    int size() {
        return groups.values().stream().mapToInt(group -> group.slots().size()).sum();
    }

    /** Transform every value, then write them back. */
    void run(EndPointTransformer transformer) throws TransformException {
        for (Group group : groups.values()) {
            List<MappedValue> values = new ArrayList<>();
            group.slots().forEach(slot -> values.addAll(slot.values()));
            if (values.isEmpty()) {
                continue;
            }
            try {
                transformer.transformData(values.toArray(new MappedValue[0]), PhaseContexts.rightContext(group.phase()),
                        PhaseContexts.processingContext(group.phase(), group.defaultAction(), group.label()),
                        group.secretsManager());
            } catch (TransformException e) {
                throw e;
            } catch (Exception e) {
                throw new TransformException(e);
            }
            for (Slot slot : group.slots()) {
                slot.apply();
            }
        }
    }

    /** The action of a phase: its {@code Action} evidence, or the default one. */
    static String actionOf(PhaseConfig phase, String defaultAction) {
        String action = phase == null ? null : phase.getAction();
        return action == null ? defaultAction : action;
    }
}
