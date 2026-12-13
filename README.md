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

## Prerequisites

Make sure the following tools are installed before running the application:

| Tool | Version |
|---|---|
| Java | 20 or later |
| Maven | 3.9 or later |
| Docker Desktop | Latest |
| Git | Latest |

### Infrastructure Requirements

The following infrastructure must be running:

- A Redis Cluster connected to the Docker network `redis-cluster`.
- Three active Redis primary nodes and at least one replica.
- Docker network access between the application container and Redis Cluster.

### Monitoring (Optional)

The following tools are required only if you want to use the monitoring stack:

- Prometheus
- Grafana
- Micrometer (included as a Maven dependency in the application)

## API Usage

### Create an Order

**Endpoint:**

```http
POST /api/orders?customerId={customerId}
```

**Request Headers:**

| Header | Description |
|---|---|
| `Idempotency-Key` | Unique identifier used to prevent duplicate requests |

**Example Request:**

```bash
curl -X POST "http://localhost:8081/api/orders?customerId=102" \
  -H "Idempotency-Key: request-001"
```

**Response Codes:**

| Status Code | Description |
|---|---|
| `200 OK` | Request accepted or duplicate request detected |
| `400 Bad Request` | Missing or invalid customer ID or idempotency key |
| `405 Method Not Allowed` | HTTP method other than POST |
| `429 Too Many Requests` | Customer has exceeded the rate limit |
| `503 Service Unavailable` | Redis unavailable or circuit breaker is open |

### Rate Limit Configuration

The application uses a sliding-window counter algorithm with the following configuration:

- Request limit: 10 requests
- Time window: 60 seconds
- Rate-limit state stored in Redis
- Atomic execution through Lua scripting

## Rate-Limiting Algorithm

The application implements a sliding-window counter algorithm using Redis Lua scripting.

### Why Sliding-Window Counter?

A fixed-window algorithm can allow traffic spikes around window boundaries. A sliding-window log provides more accurate tracking but requires storing individual request timestamps.

The sliding-window counter offers a balance between accuracy and memory efficiency by combining the current and previous time windows using a weighted request count.

### How It Works

The algorithm:

1. Retrieves the request count from the current time window.
2. Retrieves the request count from the previous time window.
3. Calculates the weighted previous-window count based on how much of the current window has elapsed.
4. Adds the current-window count.
5. Allows or rejects the request based on the configured rate limit.

Redis Lua scripting ensures the rate-limit check and counter update execute atomically.

### Redis Cluster Compatibility

The application uses Redis hash tags:

```text
customer:{102}:current
customer:{102}:previous
customer:{102}:request:req-123
```

The `{102}` hash tag ensures all keys for the same customer are assigned to the same Redis Cluster hash slot. This avoids cross-slot errors when executing Lua scripts.

## Idempotency

The application supports idempotency through the `Idempotency-Key` request header.

Each request is associated with a unique key stored in Redis. When a duplicate request arrives with the same customer ID and idempotency key, the application identifies it and returns a duplicate-request response without incrementing the rate-limit counter again.

Idempotency keys are stored with a configurable expiration time.

## Fault Tolerance – Circuit Breaker

The application uses Resilience4j Circuit Breaker to handle Redis failures.

The circuit breaker has three states:

- **CLOSED:** Requests are allowed to execute against Redis.
- **OPEN:** Redis calls are blocked, and the application returns HTTP 503.
- **HALF_OPEN:** A limited number of test requests are allowed to determine whether Redis has recovered.

### Configuration

| Setting | Value |
|---|---:|
| Failure rate threshold | 50% |
| Sliding window size | 10 calls |
| Minimum number of calls | 5 |
| Open state wait duration | 10 seconds |
| Half-open permitted calls | 3 |

After Redis recovers, successful test requests allow the circuit breaker to transition back to CLOSED.

## Monitoring and Observability

The application uses Micrometer to collect metrics and exposes them through the `/metrics` endpoint in Prometheus format.

### Monitoring Stack

- **Micrometer:** Collects application metrics, including HTTP request counts and Redis command latency.
- **Prometheus:** Scrapes and stores application metrics.
- **Grafana:** Provides dashboards for visualizing application performance.

### Available Metrics

- HTTP request counts by response status.
- HTTP request processing duration.
- Redis command execution duration.
- Latency histograms for percentile analysis.

### Monitoring Endpoints

| Endpoint | Description |
|---|---|
| `GET /metrics` | Exposes Prometheus metrics |
| `GET /circuit-breaker` | Returns the current circuit-breaker state |

## Load Testing

The application was load-tested using k6 to evaluate request throughput, response latency, and behavior under concurrent traffic.

Load tests were performed with different virtual-user configurations to observe application performance and identify limitations under heavier workloads.

## Project Structure

```text
RedisRateLimiter/
├── monitoring/
│   ├── prometheus.yml
│   └── sentinel/
│       ├── sentinel-1/
│       ├── sentinel-2/
│       └── sentinel-3/
├── src/
│   └── main/
│       └── java/
│           └── redisratelimiter/
│               ├── MetricsConfig.java
│               ├── RateLimiterServer.java
│               ├── RedisCircuitBreaker.java
│               └── RedisConnection.java
├── Dockerfile
├── pom.xml
├── redis-rate-limit.js
├── README.md
└── .gitignore
```

## Future Improvements

- Add automated unit and integration tests.
- Improve structured logging and error handling.
- Add configuration management for rate limits and Redis connection settings.
- Explore distributed rate-limiting behavior under larger workloads.