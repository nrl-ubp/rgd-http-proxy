package com.ubp.rgd.proxy.queue.route;

import com.ubp.rgd.proxy.queue.*;
import com.ubp.rgd.proxy.queue.payload.QueueTransformedPayload;
import com.ubp.rgd.proxy.queue.config.QueueConfigLoader;
import com.ubp.rgd.proxy.queue.config.QueueConfiguration;
import com.ubp.rgd.proxy.queue.config.QueueRouteConfig;
import com.ubp.rgd.proxy.queue.transport.*;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.runtime.Startup;
import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.Uni;
import io.smallrye.mutiny.subscription.Cancellable;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.jms.JMSException;
import jakarta.jms.Message;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The IBM MQ queue proxy: runs a reactive pipeline per consumer of each route of
 * {@code proxy.queue.config-file} when {@code proxy.queue.enabled=true}.
 * <p>
 * A pipeline opens the sessions of the consumer, then repeatedly:
 * <ol>
 *   <li>receives a message from the input queue ({@link QueueListener}),</li>
 *   <li>transforms its payload ({@link QueueMessageTransformer}),</li>
 *   <li>sends the result to the output queue ({@link QueueProducer}),</li>
 *   <li>commits, which removes the message from the input queue.</li>
 * </ol>
 * A message that cannot be transformed goes to the error queue, or is rolled back when the route has
 * none. Any other failure (a queue manager or the engine unreachable) rolls the message back, closes the
 * sessions and opens them again after an exponential backoff, until the infrastructure is back.
 * <p>
 * Each consumer runs on its own thread: a Jakarta Messaging session must not be shared between threads,
 * and the receives, the transformation and the sends are blocking calls that must never run on an event
 * loop. The delays are scheduled on that same thread.
 */
@Startup
@ApplicationScoped
public class QueueProxyService {

    private static final Logger LOG = LoggerFactory.getLogger(QueueProxyService.class);

    /** What happened to a received message. */
    enum Outcome {
        TRANSFORMED, ERROR_QUEUE, ACKNOWLEDGED_FAILURE, ROLLED_BACK
    }

    private record RunningConsumer(ScheduledExecutorService executor, Cancellable subscription) {
    }

    /** A permanent failure of the transformation, as opposed to a failure to send or commit. */
    private static final class NotTransformableException extends RuntimeException {
        NotTransformableException(Throwable cause) {
            super(cause);
        }
    }

    @ConfigProperty(name = "proxy.queue.enabled", defaultValue = "false")
    boolean enabled;

    @ConfigProperty(name = "proxy.queue.config-file", defaultValue = "./config/mq_transform_config.json")
    String configFile;

    @ConfigProperty(name = "proxy.queue.receive-timeout", defaultValue = "1s")
    Duration receiveTimeout;

    @ConfigProperty(name = "proxy.queue.reconnect.initial-delay", defaultValue = "1s")
    Duration initialDelay;

    @ConfigProperty(name = "proxy.queue.reconnect.max-delay", defaultValue = "60s")
    Duration maxDelay;

    @Inject
    Config config;

    @Inject
    QueueConnections connections;

    @Inject
    QueueListener listener;

    @Inject
    QueueMessageTransformer transformer;

    @Inject
    QueueProducer producer;

    @Inject
    MeterRegistry registry;

    private QueueConfiguration configuration;
    private final List<QueueRoute> routes = new ArrayList<>();
    private final List<RunningConsumer> consumers = new ArrayList<>();

    @PostConstruct
    void init() {
        if (!enabled) {
            LOG.info("The queue proxy is disabled (proxy.queue.enabled=false).");
            return;
        }
        LOG.info("Loading the queue proxy routes from {}", configFile);
        start(QueueConfigLoader.load(configFile, name -> config.getOptionalValue(name, String.class)));
    }

    /** Starts the consumers of every route. */
    synchronized void start(QueueConfiguration configuration) {
        this.configuration = configuration;
        List<QueueRouteConfig> enabledRoutes = configuration.routes().stream()
                .filter(QueueRouteConfig::isConsumerEnabled)
                .toList();
        if (enabledRoutes.isEmpty()) {
            LOG.info("The queue proxy is enabled but has no enabled routes.");
        }
        for (QueueRouteConfig routeConfig : enabledRoutes) {
            QueueRoute route = new QueueRoute(routeConfig, initialDelay, maxDelay, registry);
            routes.add(route);
            LOG.info("Queue route '{}': {} -> {} ({}, {} consumer(s), error queue {})", route.name(),
                    routeConfig.getInput().describe(), routeConfig.getOutput().describe(),
                    routeConfig.unprotects() ? "Unprotect" : "Protect", routeConfig.getConcurrency(),
                    routeConfig.getError() == null ? "none: rollback" : routeConfig.getError().describe());
            if (routeConfig.getEntityTransformConfigs().isEmpty()) {
                LOG.warn("Queue route '{}' has no entity-transform-configs: its messages are forwarded unchanged.",
                        route.name());
            }
            for (int consumer = 0; consumer < routeConfig.getConcurrency(); consumer++) {
                ScheduledExecutorService executor = consumerThread(route.name(), consumer);
                int index = consumer;
                Cancellable subscription = pipeline(route, consumer, executor).subscribe().with(
                        outcome -> LOG.debug("Queue route '{}' consumer {}: {}", route.name(), index, outcome),
                        failure -> LOG.error("Queue route '{}' consumer {} stopped", route.name(), index, failure));
                consumers.add(new RunningConsumer(executor, subscription));
            }
        }
    }

    /**
     * The pipeline of one consumer: never completes, retries every failure after a backoff.
     */
    Multi<Outcome> pipeline(QueueRoute route, int consumer, ScheduledExecutorService executor) {
        return Multi.createFrom().resource(
                        () -> open(route, consumer),
                        session -> listener.messages(session, receiveTimeout, () -> route.idle(consumer))
                                .onItem().transformToUniAndConcatenate(
                                        message -> process(route, consumer, session, message, executor)))
                .withFinalizer((RouteSession session) -> closeOn(executor, session))
                // subscribing, and so receiving, happens on the consumer thread
                .runSubscriptionOn(executor)
                .onFailure().retry().when(failures -> failures.onItem().transformToUniAndConcatenate(failure -> {
                    Duration delay = route.failed(consumer, failure);
                    LOG.warn("Queue route '{}' consumer {} failed, reconnecting in {}s: {}",
                            route.name(), consumer, delay.toMillis() / 1000.0, describe(failure));
                    LOG.debug("Queue route '{}' consumer {} failure", route.name(), consumer, failure);
                    return Uni.createFrom().item(delay).onItem().delayIt().onExecutor(executor).by(delay);
                }));
    }

    private RouteSession open(QueueRoute route, int consumer) {
        try {
            RouteSession session = connections.open(route.config(), configuration);
            route.connected(consumer);
            LOG.info("Queue route '{}' consumer {} listening on {}", route.name(), consumer,
                    route.config().getInput().describe());
            return session;
        } catch (JMSException e) {
            throw new UncheckedJmsException(e);
        }
    }

    private Uni<Outcome> process(QueueRoute route, int consumer, RouteSession session, Message message,
                                 ScheduledExecutorService executor) {
        long start = System.nanoTime();
        String sourceMessageId = messageId(message);
        LOG.info("MQ_RECEIVED route={} consumer={} sourceMessageId={} input={} delivery={}",
            route.name(), consumer, sourceMessageId, route.config().getInput().describe(), deliveryCount(message));
        AtomicReference<QueueMessageTransformer.PreparedMessage> prepared = new AtomicReference<>();
        return Uni.createFrom().<QueueTransformedPayload>emitter(emitter -> {
                    try {
                        QueueMessageTransformer.PreparedMessage messageToTransform =
                                transformer.prepare(route.config(), message);
                        prepared.set(messageToTransform);
                        emitter.complete(transformer.transform(route.config(), messageToTransform));
                    } catch (Exception e) {
                        emitter.fail(e);
                    }
                })
                .onFailure(FailureClassifier::isPermanent).transform(NotTransformableException::new)
                .onItem().transformToUni(payload -> Uni.createFrom().<Outcome>emitter(emitter -> {
                    try {
                        Duration transformation = Duration.ofNanos(System.nanoTime() - start);
                        var acknowledgement = prepared.get().acknowledgement();
                        if (acknowledgement != null) {
                            producer.sendAcknowledgement(session, message, acknowledgement.success(),
                                    payload.charset().name());
                        }
                        producer.send(session, message, payload);
                        session.commit();
                        if (acknowledgement != null) {
                            LOG.info("MQ_ACK_COMMITTED route={} consumer={} sourceMessageId={} output={} outcome=SUCCESS",
                                route.name(), consumer, sourceMessageId, route.config().getOutput().describe());
                        }
                        LOG.info("MQ_OUTPUT_COMMITTED route={} consumer={} sourceMessageId={} input={} output={} "
                                + "format={} charset={} elapsedMs={}",
                            route.name(), consumer, sourceMessageId, route.config().getInput().describe(),
                            route.config().getOutput().describe(), prepared.get().payload().format(),
                            payload.charset().name(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
                        route.transformed(consumer, transformation);
                        emitter.complete(Outcome.TRANSFORMED);
                    } catch (Exception e) {
                        emitter.fail(e);
                    }
                }))
                .onFailure(NotTransformableException.class).recoverWithUni(
                    failure -> notTransformed(route, consumer, session, message, failure.getCause(),
                    prepared.get(), executor))
                .onFailure().invoke(failure -> LOG.warn(
                    "MQ_PROCESSING_FAILED route={} consumer={} sourceMessageId={} input={} output={} "
                        + "failureType={} recovery=reconnect_and_retry duplicateOutputPossible=true",
                    route.name(), consumer, sourceMessageId, route.config().getInput().describe(),
                    route.config().getOutput().describe(), FailureClassifier.rootCause(failure).getClass().getSimpleName()));
    }

    /**
     * The message itself cannot be transformed: to the error queue, or back on the input queue when
     * the route has no error queue (IBM MQ moves it to the backout queue after BOTHRESH attempts).
     */
    private Uni<Outcome> notTransformed(QueueRoute route, int consumer, RouteSession session, Message message,
                                        Throwable failure, QueueMessageTransformer.PreparedMessage prepared,
                                        ScheduledExecutorService executor) {
        if (session.hasErrorQueue() && producer.canCopyToErrorQueue(message)) {
            return Uni.createFrom().emitter(emitter -> {
                try {
                    if (prepared != null && prepared.acknowledgement() != null) {
                        producer.sendAcknowledgement(session, message, prepared.acknowledgement().failure(),
                                prepared.payload().charset().name());
                    }
                    producer.sendToErrorQueue(session, message, route.name(), failure);
                    session.commit();
                        if (prepared != null && prepared.acknowledgement() != null) {
                        LOG.info("MQ_ACK_COMMITTED route={} consumer={} sourceMessageId={} output={} outcome=ERROR",
                            route.name(), consumer, messageId(message), route.config().getOutput().describe());
                        }
                    route.sentToErrorQueue(consumer, failure);
                        LOG.warn("MQ_ERROR_COMMITTED route={} consumer={} sourceMessageId={} input={} error={} failureType={}",
                            route.name(), consumer, messageId(message), route.config().getInput().describe(),
                            route.config().getError().describe(), FailureClassifier.rootCause(failure).getClass().getSimpleName());
                    emitter.complete(Outcome.ERROR_QUEUE);
                } catch (Exception e) {
                    emitter.fail(e);
                }
            });
        }
        boolean terminal = false;
        if (prepared != null && prepared.acknowledgement() != null) {
            try {
                terminal = terminalDelivery(message, route.config().getMaxRedeliveries());
            } catch (JMSException e) {
                return Uni.createFrom().failure(e);
            }
        }
        if (terminal) {
            return Uni.createFrom().emitter(emitter -> {
                try {
                    producer.sendAcknowledgement(session, message, prepared.acknowledgement().failure(),
                            prepared.payload().charset().name());
                    session.commit();
                    route.acknowledgedFailure(consumer, failure);
                        LOG.info("MQ_ACK_COMMITTED route={} consumer={} sourceMessageId={} input={} output={} "
                                + "outcome=ERROR delivery={} failureType={}",
                            route.name(), consumer, messageId(message), route.config().getInput().describe(),
                            route.config().getOutput().describe(), deliveryCount(message),
                            FailureClassifier.rootCause(failure).getClass().getSimpleName());
                    emitter.complete(Outcome.ACKNOWLEDGED_FAILURE);
                } catch (Exception e) {
                    emitter.fail(e);
                }
            });
        }
        session.rollback();
        Duration delay = route.rolledBack(consumer, failure);
        LOG.error("MQ_ROLLBACK_REQUESTED route={} consumer={} sourceMessageId={} input={} delivery={} "
                + "retryDelayMs={} failureType={}",
            route.name(), consumer, messageId(message), route.config().getInput().describe(), deliveryCount(message),
            delay.toMillis(), FailureClassifier.rootCause(failure).getClass().getSimpleName());
        return Uni.createFrom().item(Outcome.ROLLED_BACK).onItem().delayIt().onExecutor(executor).by(delay);
    }

    @PreDestroy
    synchronized void shutdown() {
        if (consumers.isEmpty()) {
            return;
        }
        LOG.info("Stopping the queue proxy");
        consumers.forEach(running -> running.subscription().cancel());
        consumers.forEach(running -> running.executor().shutdown());
        long timeout = receiveTimeout.toMillis() + TimeUnit.SECONDS.toMillis(30);
        for (RunningConsumer running : consumers) {
            try {
                if (!running.executor().awaitTermination(timeout, TimeUnit.MILLISECONDS)) {
                    running.executor().shutdownNow();
                }
            } catch (InterruptedException e) {
                running.executor().shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        connections.closeAll();
        routes.forEach(QueueRoute::stopped);
        consumers.clear();
    }

    public boolean enabled() {
        return enabled;
    }

    public synchronized List<QueueRoute> routes() {
        return List.copyOf(routes);
    }

    public synchronized Optional<QueueRoute> route(String name) {
        return routes.stream().filter(route -> route.name().equals(name)).findFirst();
    }

    /** The sessions are closed on the consumer thread, once the message in progress is done with. */
    private static void closeOn(ScheduledExecutorService executor, RouteSession session) {
        try {
            executor.execute(session::close);
        } catch (RejectedExecutionException e) {
            session.close();
        }
    }

    private static ScheduledExecutorService consumerThread(String route, int consumer) {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "rgd-queue-" + route + "-" + consumer);
            thread.setDaemon(true);
            return thread;
        });
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    private static String describe(Throwable failure) {
        Throwable root = FailureClassifier.rootCause(failure);
        return root.getClass().getSimpleName() + (root.getMessage() == null ? "" : ": " + root.getMessage());
    }

    private static String messageId(Message message) {
        try {
            return message.getJMSMessageID();
        } catch (JMSException e) {
            return "?";
        }
    }

    private static String deliveryCount(Message message) {
        try {
            return message.propertyExists("JMSXDeliveryCount")
                    ? String.valueOf(message.getIntProperty("JMSXDeliveryCount")) : "?";
        } catch (JMSException e) {
            return "?";
        }
    }

    private static boolean terminalDelivery(Message message, int maxRedeliveries) throws JMSException {
        int deliveryCount = message.propertyExists("JMSXDeliveryCount")
                ? message.getIntProperty("JMSXDeliveryCount")
                : message.getJMSRedelivered() ? maxRedeliveries : 1;
        return deliveryCount >= maxRedeliveries;
    }
}
