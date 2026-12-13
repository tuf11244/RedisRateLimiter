## Architecture

The application uses a Java HTTP server to process incoming API requests. Requests are validated, checked for idempotency, and passed through a Resilience4j circuit breaker before executing an atomic Lua script in Redis.

### Redis Cluster

The Redis Cluster currently consists of:

- Three primary nodes.
- One replica node.
- 16,384 hash slots distributed across the three primaries.
- Automatic request routing based on Redis Cluster hash slots.
- Hash tags (`customer:{customerId}`) to ensure related rate-limit and idempotency keys are stored in the same hash slot.

The project also includes a separate Redis Sentinel setup used to explore primary monitoring and automatic failover.

### Monitoring

Micrometer collects application metrics, Prometheus scrapes the `/metrics` endpoint, and Grafana visualizes the collected metrics.

### Technology Stack

- Java 20
- Redis and Redis Cluster
- Jedis
- Lua scripting
- Resilience4j
- Micrometer
- Prometheus
- Grafana
- Docker
- k6