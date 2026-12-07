# RoseGarden Queue Proxy

`rgd-proxy-queue` is the IBM MQ integration of the RoseGarden hub. An enabled route consumes messages from an input queue, transforms configured fields using the hub's selected transformer, and publishes the result to an output queue. Each route can optionally send messages that cannot be transformed to an error queue.

The module accepts JMS `TextMessage` and `BytesMessage` bodies. It detects XML or a JSON object or array from the payload; no format switch is required. XML is parsed with DTDs and external entities disabled. The IBM MQ provider forces native MQ destinations (`targetClient=1`) for output and error queues. Do not rely on arbitrary JMS properties being available to a native MQ consumer.

The input character set is retained when it can be identified from IBM MQ metadata or the payload (for example, an XML encoding declaration or a BOM). UTF-8 is the fallback. Binary output is encoded in the selected charset; text output tells the MQ provider which charset to use. This preserves encoding, not the original bytes or XML formatting. With the RPS transformer, the separate HTTP request to RegData uses UTF-8 JSON.

## Application settings

Configure the hub using the [sample application properties](../rgd-proxy-hub/config/sample.application.properties). The route file is read at startup; restart the hub to apply changes.

| Property | Default | Purpose |
| --- | --- | --- |
| `proxy.queue.enabled` | `false` | Enables the queue module. When disabled, it does not load routes or connect to MQ. |
| `proxy.queue.config-file` | `./config/mq_transform_config.json` | JSON array of routes. Relative paths are resolved from the service working directory. |
| `proxy.queue.receive-timeout` | `1s` | Time to wait for a message on each poll. |
| `proxy.queue.reconnect.initial-delay` | `1s` | Initial retry delay after a failure. |
| `proxy.queue.reconnect.max-delay` | `60s` | Upper bound on the exponential retry delay. |
| `proxy.queue.application-name` | `rgd-proxy-queue` | Application name reported to IBM MQ. |
| `proxy.queue.client-log` | `./logs/mqjms.log` | IBM MQ client log path, unless overridden by the IBM JVM system property. |

Set `proxy.transform.impl=RPS` if the routes must use RegData. The hub's transformer selection applies to all routes, not just MQ. RPS authorization and processing contexts must match the target environment.

## Route configuration

| Field | Purpose |
| --- | --- |
| `name` | Required unique route name, also used in logs, status and metrics. |
| `consumer-enabled` | Defaults to `true`. Set to `false` to skip this route without opening any of its queues. |
| `concurrency` | Consumers per route, default `1`. Each consumer uses its own transactional sessions. |
| `input`, `output`, `error` | Input and output are required for an enabled route. Error is optional and is a publication destination, never a consumer. |
| `bus-acknowledgement` | Defaults to `false`. For UBP BUS XML, publishes a success ACK before the transformed message; a permanent failure sent to `error` gets a negative ACK. |
| `max-redeliveries` | Defaults to `1`. For an ACK-enabled route without `error`, the terminal delivery gets a negative ACK and is committed; earlier failures are rolled back. |
| `right-context` | Authorization context passed to the transformer. |
| `processing-context` | Processing context. `Action` must be `Protect` or `Unprotect`. |
| `entity-transform-configs` | Field mappings for JSON, XML, or both. An empty list means no fields are transformed. |
| `xml-namespaces` | Optional map from XPath prefixes to namespace URIs. |
| `max-transform-values` | Maximum number of XML nodes selected per message. Defaults to `10000`; must be at least `1`. |

Each endpoint declares `host`, `queue-manager`, `channel` and `queue`. `port` defaults to `1414`. Use a plain queue name or an IBM MQ queue URI if additional destination options are required. The module sets the native format option on outgoing destinations regardless of the URI's `targetClient` setting.

`credentials` is an optional alias, not a username. When set, the alias requires `proxy.queue.credentials.<alias>.user`; if `.password` is absent, the client uses an empty password. For example, provide `PROXY_QUEUE_CREDENTIALS_MQAPP_USER` and `PROXY_QUEUE_CREDENTIALS_MQAPP_PASSWORD` in the environment of the running service for alias `mqapp`. Do not put passwords in the route JSON or in Git. Omitting the alias means the module does not supply explicit credentials; access still depends on the broker's channel and authorization rules.

Set `cipher-suite` on an endpoint when its IBM MQ channel requires TLS. It must match the channel configuration, and the JVM must have the appropriate trust material and, if required, a client certificate. Omit it or leave it blank only for a channel that permits non-TLS connections.

### Example: XML and JSON on the same route

This example uses fictitious endpoints and is disabled by default. Supply real endpoint details and credentials before enabling it.

```json
[
  {
    "name": "Protect customer names",
    "consumer-enabled": false,
    "concurrency": 1,
    "input": {
      "host": "mq.example.invalid",
      "queue-manager": "QM.EXAMPLE",
      "channel": "APP.SVRCONN",
      "queue": "CUSTOMERS.IN",
      "credentials": "mqapp"
    },
    "output": {
      "host": "mq.example.invalid",
      "queue-manager": "QM.EXAMPLE",
      "channel": "APP.SVRCONN",
      "queue": "CUSTOMERS.OUT",
      "credentials": "mqapp"
    },
    "right-context": { "Target": "WDX1", "Module": "WDX1Proxy", "Right": "Transform" },
    "processing-context": { "Target": "WDX1", "Module": "WDX1Proxy", "Action": "Protect" },
    "xml-namespaces": { "customer": "urn:example:customer" },
    "entity-transform-configs": [
      { "json-path": "$.name", "rps-class-name": "Person", "rps-property-name": "AccountName" },
      { "path": "/customer:person/customer:name", "rps-class-name": "Person", "rps-property-name": "AccountName", "required": true }
    ]
  }
]
```

- **JSON only:** define `json-path` entries. **XML only:** define XPath entries using `path` (or `xpath`). In a mixed route, the detected format selects the corresponding mappings.
- **Optional XML fields:** `required` defaults to `true` for XPath mappings. With `false`, the XPath may match nothing. If all applicable XPath mappings are optional and none match, the XML is forwarded unchanged. Only use this for files or messages that are valid without those fields.
- **Unprotect:** use `processing-context.Action=Unprotect` and configure contexts and mappings for the tokens you expect to receive. With RPS, unprotection resolves the secrets manager for each token; protection uses the default secrets manager.
- **Shared output:** define one route per input queue, with distinct route names and a common `output`. For example, GE, LU and ZH can each consume from their own SECLI queue and publish to the same BUS remote queue. There is no global ordering across routes or concurrent consumers. Give the service GET permission on the input and PUT permission on the output and any configured error destination.

The [hub route configuration](../rgd-proxy-hub/config/mq_transform_config.json) shows the deployment layout. The modular route schema is different from the legacy `consumer`/`producer` schema. Talend `.imp` file processing is not part of this module.

Set `bus-acknowledgement: true` only for XML messages using the UBP BUS header (`hdr/id_msg_bus`). The route normalizes the emitter fields and application date/time before transformation. The success ACK and transformed message are sent to the configured output in that order and committed together. With an `error` queue, a permanent failure gets a negative ACK and the original is copied there. Without an `error` queue, failures are rolled back until `max-redeliveries`; the terminal delivery gets a negative ACK and is committed. JSON routes cannot use this BUS acknowledgement format.

## Failure handling and monitoring

### Temporary input XML capture

For a bounded local diagnostic, set these runtime properties and restart the service:

```properties
proxy.queue.input-capture.enabled=true
proxy.queue.input-capture.directory=D:/rgd-http-proxy/debug/mq-input
proxy.queue.input-capture.max-files=100
proxy.queue.input-capture.max-bytes=1048576
```

Capture is disabled by default. It records incoming XML for all enabled routes after charset/format detection but before XML parsing, BUS header normalization or transformation. It can therefore capture malformed XML as long as decoding and format detection succeed. Binary message bytes are preserved; text messages retain their original text encoded with the detected charset. JSON is not captured. A filename contains a timestamp, sanitized route and input MQ message ID, plus a UUID to prevent overwrites. Redeliveries may create additional captures. `MQ_INPUT_CAPTURED` identifies the message and local file without logging its contents.

The directory is relative to the service working directory unless an absolute path is used. Provision it with access limited to the service account and authorized administrators: **captures may contain personal data in cleartext**. Limits apply per service instance, across routes; captures are skipped once the directory holds `max-files` capture entries or the message exceeds `max-bytes`. No truncation or automatic deletion is performed. Disk/permission errors produce `MQ_INPUT_CAPTURE_FAILED` and do not reject or roll back the MQ message. This is diagnostic capture, not a transactional audit archive. Disable capture, restart, and securely remove the files after diagnosis. Do not commit or back up this directory as application code.

- Per-message logs include the route, consumer and input `sourceMessageId`: `MQ_RECEIVED` identifies the input; `MQ_OUTPUT_COMMITTED` identifies the output, format, charset and elapsed time. The latter covers both transformed and unchanged messages, not a count of protected fields. `MQ_ACK_COMMITTED` reports BUS success/error acknowledgements; `MQ_ERROR_COMMITTED` identifies the error destination. These commit events are emitted only after all route sessions commit successfully. Across queue managers, a partial commit can leave output published without a success log; `MQ_PROCESSING_FAILED` warns that a retry may duplicate output. `MQ_ROLLBACK_REQUESTED` records a rollback request, not a guarantee that every broker accepted it. Error events expose exception types rather than payload values. No message bodies or tokens are added to these logs, and empty polls are not logged.
- A permanent payload or transformation failure sends a copy of the original text or bytes message to `error`, if configured. Otherwise the input is rolled back; ACK-enabled routes send a negative ACK and commit only at `max-redeliveries`. The original message on an error queue can contain cleartext; restrict access to that queue.
- Transport failures trigger session recovery and retries. When destinations share the same configured MQ connection, they can use the same transaction. Across separate connections, output is committed before input, so redelivery can produce duplicates if the input commit fails. A successful put to a remote queue does not prove delivery or processing by the remote application.
- `GET /api/queue/routes` and `GET /api/queue/routes/{name}` show active route status and counters. Check the `rgd-queue-routes` readiness check (under `/health/ready` with the hub sample). A route marked `RUNNING` has connected consumers; it does not prove that RegData has processed a message successfully.
- Micrometer exposes `ubp_proxy_queue_messages` (outcomes `transformed`, `error_queue`, `rolled_back` and `acknowledged_failure`), `ubp_proxy_queue_transform` (transformation timer) and `ubp_proxy_queue_route_up` (route availability), tagged by route.