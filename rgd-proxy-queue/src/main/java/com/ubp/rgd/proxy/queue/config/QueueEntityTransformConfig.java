package com.ubp.rgd.proxy.queue.config;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
public class QueueEntityTransformConfig {

    @JsonProperty("json-path")
    private String jsonPath;

    @JsonProperty("path")
    @JsonAlias("xpath")
    private String xmlPath;

    @JsonProperty("rps-class-name")
    private String rpsClassName = "";

    @JsonProperty("rps-property-name")
    private String rpsPropertyName = "";

    @JsonProperty("required")
    private boolean required = true;

    public String getJsonPath() { return jsonPath; }
    public void setJsonPath(String jsonPath) { this.jsonPath = jsonPath; }
    public String getXmlPath() { return xmlPath; }
    public void setXmlPath(String xmlPath) { this.xmlPath = xmlPath; }
    public String getRpsClassName() { return rpsClassName; }
    public void setRpsClassName(String rpsClassName) { this.rpsClassName = rpsClassName; }
    public String getRpsPropertyName() { return rpsPropertyName; }
    public void setRpsPropertyName(String rpsPropertyName) { this.rpsPropertyName = rpsPropertyName; }
    public boolean isRequired() { return required; }
    public void setRequired(boolean required) { this.required = required; }
}