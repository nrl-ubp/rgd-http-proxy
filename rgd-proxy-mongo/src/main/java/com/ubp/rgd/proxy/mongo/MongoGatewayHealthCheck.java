package com.ubp.rgd.proxy.mongo;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.HealthCheckResponseBuilder;
import org.eclipse.microprofile.health.Readiness;

/** Ready when the MongoDB gateway listens, or when it is disabled. */
@Readiness
@ApplicationScoped
public class MongoGatewayHealthCheck implements HealthCheck {

    @Inject
    MongoGatewayService service;

    @Override
    public HealthCheckResponse call() {
        HealthCheckResponseBuilder builder = HealthCheckResponse.named("MongoDB gateway")
                .withData("enabled", service.isEnabled());
        if (!service.isEnabled()) {
            return builder.up().build();
        }
        if (service.isRunning()) {
            return builder.up().withData("port", service.port()).withData("sessions", service.activeSessions()).build();
        }
        return builder.down().withData("error", String.valueOf(service.failure())).build();
    }
}
