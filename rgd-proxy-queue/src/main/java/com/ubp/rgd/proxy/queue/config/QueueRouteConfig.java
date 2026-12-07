package com.ubp.rgd.proxy.queue.config;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.ubp.rgd.proxy.transform.config.EntityTransformConfig;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * One route of {@code mq_transform_config.json}: the messages of the input queue are transformed and
 * sent to the output queue, those that cannot be transformed to the error queue.
 */
@RegisterForReflection
public class QueueRouteConfig {

    @JsonProperty("name")
    private String name;

    @JsonProperty("consumer-enabled")
    private boolean consumerEnabled = true;

    /** Consumers of the input queue. 1 keeps the order of the messages. */
    @JsonProperty("concurrency")
    private int concurrency = 1;

    /** Emits the legacy UBP BUS XML acknowledgement before the transformed output. */
    @JsonProperty("bus-acknowledgement")
    private boolean busAcknowledgement;

    /** Maximum delivery count before a BUS failure acknowledgement commits the input. */
    @JsonProperty("max-redeliveries")
    private int maxRedeliveries = 1;

    @JsonProperty("input")
    private QueueEndpointConfig input;

    @JsonProperty("output")
    private QueueEndpointConfig output;

    /** Where the messages that cannot be transformed go; without it, they are rolled back. */
    @JsonProperty("error")
    private QueueEndpointConfig error;

    @JsonProperty("right-context")
    private Map<String, String> rightContextEvidences = new HashMap<>();

    @JsonProperty("processing-context")
    private Map<String, String> processingContextEvidences = new HashMap<>();

    @JsonProperty("xml-namespaces")
    private Map<String, String> xmlNamespaces = new HashMap<>();

    @JsonProperty("entity-transform-configs")
    private List<QueueEntityTransformConfig> entityTransformConfigs = new ArrayList<>();

    @JsonProperty("max-transform-values")
    private int maxTransformValues = 10000;

    /** @return the entity transformations keyed by JSON path, as {@code EndPointTransformer.transformJson} takes them */
    public Map<String, EntityTransformConfig> sortAttributeTransformsConfig() {
        Map<String, EntityTransformConfig> results = new HashMap<>();
        entityTransformConfigs.stream().filter(cfg -> cfg.getJsonPath() != null && !cfg.getJsonPath().isBlank())
            .forEach(cfg -> {
                EntityTransformConfig jsonConfig = new EntityTransformConfig();
                jsonConfig.setJsonPath(cfg.getJsonPath());
                jsonConfig.setRpsClassName(cfg.getRpsClassName());
                jsonConfig.setRpsPropertyName(cfg.getRpsPropertyName());
                results.put(cfg.getJsonPath(), jsonConfig);
            });
        return results;
    }

    /** @return whether the route unprotects, read from the {@code Action} processing context evidence */
    public boolean unprotects() {
        return processingContextEvidences != null && processingContextEvidences.entrySet().stream()
                .anyMatch(e -> "Action".equalsIgnoreCase(e.getKey()) && "Unprotect".equalsIgnoreCase(e.getValue()));
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public boolean isConsumerEnabled() {
        return consumerEnabled;
    }

    public void setConsumerEnabled(boolean consumerEnabled) {
        this.consumerEnabled = consumerEnabled;
    }

    public int getConcurrency() {
        return concurrency;
    }

    public void setConcurrency(int concurrency) {
        this.concurrency = concurrency;
    }

    public boolean isBusAcknowledgement() {
        return busAcknowledgement;
    }

    public void setBusAcknowledgement(boolean busAcknowledgement) {
        this.busAcknowledgement = busAcknowledgement;
    }

    public int getMaxRedeliveries() {
        return maxRedeliveries;
    }

    public void setMaxRedeliveries(int maxRedeliveries) {
        this.maxRedeliveries = maxRedeliveries;
    }

    public QueueEndpointConfig getInput() {
        return input;
    }

    public void setInput(QueueEndpointConfig input) {
        this.input = input;
    }

    public QueueEndpointConfig getOutput() {
        return output;
    }

    public void setOutput(QueueEndpointConfig output) {
        this.output = output;
    }

    public QueueEndpointConfig getError() {
        return error;
    }

    public void setError(QueueEndpointConfig error) {
        this.error = error;
    }

    public Map<String, String> getRightContextEvidences() {
        return rightContextEvidences;
    }

    public void setRightContextEvidences(Map<String, String> rightContextEvidences) {
        this.rightContextEvidences = rightContextEvidences;
    }

    public Map<String, String> getProcessingContextEvidences() {
        return processingContextEvidences;
    }

    public void setProcessingContextEvidences(Map<String, String> processingContextEvidences) {
        this.processingContextEvidences = processingContextEvidences;
    }

    public Map<String, String> getXmlNamespaces() {
        return xmlNamespaces;
    }

    public void setXmlNamespaces(Map<String, String> xmlNamespaces) {
        this.xmlNamespaces = xmlNamespaces;
    }

    public List<QueueEntityTransformConfig> getEntityTransformConfigs() {
        return entityTransformConfigs;
    }

    public void setEntityTransformConfigs(List<QueueEntityTransformConfig> entityTransformConfigs) {
        this.entityTransformConfigs = entityTransformConfigs;
    }

    public int getMaxTransformValues() {
        return maxTransformValues;
    }

    public void setMaxTransformValues(int maxTransformValues) {
        this.maxTransformValues = maxTransformValues;
    }
}
