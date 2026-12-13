# RedisRateLimiter
## End-to-End Project Architecture and Technical Guide

**Technology stack:** Java 20, Redis, Jedis, Redis Lua, Resilience4j, Micrometer, Prometheus, Grafana, Docker, and k6.

**GitHub:** https://github.com/tuf11244/RedisRateLimiter

---

# 1. Project Overview

## 1.1 What does the project do?

RedisRateLimiter is a distributed rate-limiting application built using Java and Redis.

Its purpose is to control how frequently a customer can make requests to an API within a specified time window.

The current implementation allows:

- 10 requests per customer.
- Within a 60-second sliding time window.
- Requests exceeding the limit receive HTTP 429 (Too Many Requests).

The application also supports idempotency, Redis Cluster, circuit-breaker protection, and application monitoring.

## 1.2 Why do we need rate limiting?

Imagine an API that processes customer orders.

Without rate limiting, a single customer could send thousands of requests in a short period of time.

This could:
- Overload the application.
- Increase Redis and database traffic.
- Consume unnecessary infrastructure resources.
- Degrade service for other customers.
- Make the system more vulnerable to abusive traffic.

Rate limiting protects backend resources by controlling how frequently clients can access an API.

## 1.3 Why use Redis?

A rate limiter needs to track request counts and timestamps.

One option is to store counters in application memory. However, that introduces problems when an application has multiple instances.

For example:

Imagine two Java application instances:

- Instance A receives 5 requests.
- Instance B receives another 5 requests.

If each instance maintains its own counter, neither instance knows that the customer has already made 10 requests across the system.

Redis solves this by providing shared, centralized state.

Both Java instances can access the same Redis data, allowing them to make rate-limit decisions using shared counters.

Redis also provides:
- Very fast in-memory operations.
- Atomic commands.
- Data expiration using TTL.
- Lua scripting for executing multiple operations atomically.
- Clustering and replication for availability and scalability.

---

# 2. High-Level Architecture

The project consists of several components working together.

## 2.1 Architecture diagram

Client  
↓  
Java HTTP Server  
↓  
Request Validation  
↓  
Idempotency Check  
↓  
Resilience4j Circuit Breaker  
↓  
Redis Cluster  
↓  
Lua Script Executes Rate-Limit Logic  
↓  
Java Processes the Result  
↓  
HTTP Response

Supporting components:

- Micrometer collects application metrics.
- Prometheus scrapes and stores metrics.
- Grafana visualizes metrics.
- Docker packages and runs the application and supporting infrastructure.
- k6 generates load for performance testing.

## 2.2 Responsibilities of each component

### Java HTTP Server

The application uses Java's built-in `HttpServer`.

It exposes:
- `/api/orders` — the rate-limited API.
- `/metrics` — Prometheus metrics.
- `/circuit-breaker` — circuit-breaker state.

The HTTP server receives requests, validates inputs, communicates with Redis, and returns appropriate HTTP responses.

### Redis

Redis stores the rate-limit counters and idempotency keys.

It acts as shared state for rate limiting.

### Jedis

Jedis is the Java Redis client used to communicate with Redis.

The project uses `JedisCluster` to communicate with the Redis Cluster.

### Redis Lua Scripts

Lua scripts execute the rate-limiting logic directly inside Redis.

This ensures that related Redis operations execute atomically.

### Resilience4j

Resilience4j provides circuit-breaker functionality.

It protects the application from repeatedly calling Redis when Redis is experiencing failures.

### Micrometer, Prometheus, and Grafana

These components provide application observability.

Micrometer collects metrics, Prometheus scrapes them, and Grafana displays them.

---

# 3. Request Lifecycle

This is one of the most important parts of the project.

Consider a client sending:

`POST /api/orders?customerId=102`

With the header:

`Idempotency-Key: req-123`

Let's walk through what happens.

## Step 1: Receive the HTTP request

The Java HTTP server receives the request at `/api/orders`.

The application first checks the HTTP method.

The endpoint only accepts POST requests.

If a client sends GET, PUT, or another unsupported method, the application returns:

`405 Method Not Allowed`

It also sets the `Allow: POST` response header.

## Step 2: Validate the customer ID

The application extracts the customer ID from the query parameters.

It validates that:
- The customer ID exists.
- It is a valid integer.
- It is positive.

Invalid input returns:

`400 Bad Request`

This prevents invalid requests from reaching Redis.

## Step 3: Validate the idempotency key

The application reads the `Idempotency-Key` request header.

It checks that the value:
- Exists.
- Is not blank.
- Matches the accepted character and length restrictions.

Invalid or missing keys return:

`400 Bad Request`

## Step 4: Construct Redis keys

The application constructs keys using the customer ID.

For example:

`customer:{102}:current`

`customer:{102}:previous`

`customer:{102}:request:req-123`

The curly braces are important.

Redis Cluster uses the value inside `{}` as a hash tag.

This ensures that all keys belonging to customer 102 are assigned to the same Redis hash slot.

That matters because Redis Cluster does not allow a Lua script to access keys spread across different hash slots.

## Step 5: Invoke the circuit breaker

Before executing the Redis operation, the application uses the Resilience4j circuit breaker.

If the circuit is closed, the Redis operation is allowed to proceed.

If the circuit is open, the request is rejected without attempting the Redis operation.

## Step 6: Execute the Lua script

The Java application sends the Lua script to Redis through Jedis.

The script:
1. Checks whether the idempotency key already exists.
2. Reads the current and previous window counters.
3. Calculates the weighted request count.
4. Determines whether the customer is within the rate limit.
5. Updates the counter if the request is allowed.
6. Stores the idempotency key with an expiration time.

All these operations happen atomically inside Redis.

## Step 7: Process the result

The application interprets the result returned by Redis.

The relevant outcomes are:

- `-1`: Duplicate request.
- `0`: Rate limit exceeded.
- `1`: Request accepted.

The Java application translates these results into HTTP responses.

## Step 8: Return the HTTP response

| Scenario | HTTP response |
|---|---|
| Request accepted | 200 OK |
| Duplicate request | 200 OK |
| Invalid input | 400 Bad Request |
| Unsupported method | 405 Method Not Allowed |
| Rate limit exceeded | 429 Too Many Requests |
| Redis unavailable / circuit open | 503 Service Unavailable |

---

# 4. Rate-Limiting Algorithms

The project explores three rate-limiting algorithms.

Understanding their differences is important because each has different performance and accuracy characteristics.

## 4.1 Fixed Window Counter

The fixed-window algorithm divides time into fixed intervals.

For example:

- Window duration: 60 seconds.
- Maximum requests: 10.

Redis uses the `INCR` command to increment a counter.

The first request creates the counter, and the key receives an expiration time using `EXPIRE`.

Conceptually:

`INCR rate-limit:customer:102`

`EXPIRE rate-limit:customer:102 60`

If the counter exceeds 10, the application rejects the request.

### Advantages

- Simple implementation.
- Low memory usage.
- Fast Redis operations.

### Disadvantages

The main issue is the boundary problem.

Imagine a customer sends:
- 10 requests just before the end of one window.
- Another 10 requests immediately after the next window begins.

The customer can effectively send 20 requests within a very short period.

This is why the project also explores sliding-window algorithms.

## 4.2 Sliding Window Log

The sliding-window log stores individual request timestamps.

A Redis sorted set (ZSET) is useful for this algorithm.

Each request is recorded with a timestamp.

When a new request arrives:

1. Remove timestamps older than the sliding window.
2. Count the remaining requests.
3. Reject the request if the count has reached the limit.
4. Otherwise, add the new request timestamp.

### Advantages

- Accurate sliding-window enforcement.
- Avoids the fixed-window boundary problem.

### Disadvantages

- Stores individual request records.
- Memory usage increases with request volume.
- Requires additional Redis operations.

## 4.3 Sliding Window Counter

The final implementation uses the sliding-window counter algorithm.

This algorithm combines two fixed-window counters:

- Current window.
- Previous window.

Instead of tracking every individual request, it estimates the number of requests in the current sliding window.

It uses a weighted calculation.

**Formula:**

`Estimated Count = Previous Count × (1 - Elapsed Fraction) + Current Count`

Where:

- Previous Count is the number of requests in the previous window.
- Current Count is the number of requests in the current window.
- Elapsed Fraction represents how much of the current window has elapsed.

### Example

Assume:

- Rate limit = 10 requests.
- Window duration = 60 seconds.
- Previous window count = 8.
- Current window count = 4.
- 25% of the current window has elapsed.

Calculation:

`Estimated Count = 8 × (1 - 0.25) + 4`

`Estimated Count = 6 + 4`

`Estimated Count = 10`

The estimated count has reached the limit, so the request is rejected.

### Why choose sliding-window counter?

It provides a useful balance between accuracy and resource consumption.

Compared with the sliding-window log:
- It stores fewer records.
- It uses counters instead of individual timestamps.
- It requires less memory.
- It is efficient for high-volume requests.

Its limitation is that it is an approximation, not an exact sliding-window count.

The project uses a 60-second window and a limit of 10 requests per customer.

---

# 5. Redis Lua Scripting and Atomicity

This is one of the most important architectural decisions in the project.

## 5.1 What problem does atomicity solve?

Imagine two requests arrive at almost exactly the same time.

The current request count is 9, and the limit is 10.

Without atomic execution:

1. Request A reads the counter: 9.
2. Request B reads the counter: 9.
3. Request A decides it is allowed.
4. Request B decides it is allowed.
5. Both increment the counter.

The final count becomes 11.

Both requests were accepted even though only one remaining slot existed.

This is a race condition.

## 5.2 How Lua solves it

Redis executes Lua scripts atomically.

When a script is running, Redis does not interleave another command into that script's execution.

The rate-limit operations can therefore be grouped together:

- Check idempotency.
- Read counters.
- Calculate the estimated count.
- Decide whether the request is allowed.
- Update counters.
- Set expiration.

This prevents concurrent requests from independently reading stale counter values and making conflicting decisions.

## 5.3 Why execute the logic inside Redis?

One alternative would be:

1. Read Redis counters from Java.
2. Calculate the rate limit in Java.
3. Send another Redis command to update the counters.

That introduces additional network round trips and creates opportunities for race conditions.

Lua moves the complete decision-making operation into Redis.

Java only sends the script and processes its result.

---

# 6. Idempotency

## 6.1 What is idempotency?

Idempotency means that repeating the same request does not cause the operation to be processed multiple times.

Imagine a client submits an order.

The client sends the request, but the network connection times out before receiving the response.

The client does not know whether the order was processed.

It retries the request.

Without idempotency, the system could process the same order twice.

## 6.2 How this project implements it

The client sends an `Idempotency-Key` header.

For example:

`Idempotency-Key: req-123`

The application creates a Redis key:

`customer:{102}:request:req-123`

When the Lua script executes, it checks whether that key already exists.

If the key exists:
- The request is recognized as a duplicate.
- The script returns `-1`.
- The rate-limit counter is not incremented.
- The Java application returns HTTP 200 with a duplicate-request message.

If the key does not exist:
- The rate-limit check proceeds.
- An accepted request receives an idempotency key with an expiration time.

## 6.3 Why use an expiration time?

Idempotency records should not remain in Redis forever.

The project uses expiration to clean up old keys automatically.

This prevents unlimited growth of idempotency records.

## 6.4 An important design distinction

This project demonstrates request deduplication for the rate limiter.

A production order-processing API would normally store the original operation result and return that same result when a duplicate request arrives.

This project does not implement a complete order database or replay the original order response.

Also, requests rejected with HTTP 429 do not consume an idempotency key in the current implementation. A retry with that key can be accepted later if the customer is within the limit.

---

# 7. Redis Cluster

## 7.1 Why Redis Cluster?

A single Redis instance has resource and availability limitations.

As request volume increases, one Redis instance can become a bottleneck.

Redis Cluster provides:
- Horizontal data partitioning.
- Distributed storage across multiple nodes.
- Automatic redirection to the node responsible for a key.
- Replication and failover.

## 7.2 Hash slots

Redis Cluster divides its keyspace into 16,384 hash slots.

Each key is assigned to a slot using a hash calculation.

The cluster distributes these slots across its master nodes.

For example:

`customer:{102}:current`

`customer:{102}:previous`

`customer:{102}:request:req-123`

All three keys use the same hash tag: `{102}`.

Therefore, they are assigned to the same slot.

This is important because the Lua script accesses multiple keys, and Redis Cluster requires all keys used by a single script to be in the same hash slot.

## 7.3 What happens when a request reaches the wrong node?

Redis Cluster can return a `MOVED` response.

This tells the client that the key belongs to another node.

The Redis client, JedisCluster in this project, handles cluster routing and redirection.

The application does not need to manually determine which node owns each customer key.

## 7.4 Replication and failover

Redis Cluster supports primary and replica nodes.

A primary handles writes for its assigned slots.

Replicas maintain copies of the primary's data and can be promoted if the primary fails.

In this project, we tested a node failure and recovery.

The application encountered Redis failures, returned HTTP 503 responses, and recovered when the cluster became healthy again.

**Current lab topology:** The final tested cluster configuration had three active primaries and one active replica. The original cluster exercise began with three primaries and three replicas.

---

# 8. Redis Sentinel

Redis Sentinel was a separate high-availability exercise in this project.

It is important to understand the difference between Sentinel and Redis Cluster.

## 8.1 What does Sentinel do?

Redis Sentinel monitors Redis instances and helps detect failures.

When the primary becomes unavailable, Sentinel can coordinate a failover and promote a replica.

Sentinel provides:
- Monitoring.
- Failure detection.
- Replica promotion.
- Discovery of the current primary.

## 8.2 Quorum

The project used three Sentinel instances with a quorum of two.

A quorum of two means at least two Sentinels must agree that the primary is unavailable before it is considered objectively down.

The Sentinel deployment also requires an eligible Sentinel leader to coordinate failover.

## 8.3 Sentinel versus Cluster

| Redis Sentinel | Redis Cluster |
|---|---|
| Monitors primary/replica setup | Partitions data across nodes |
| Provides failover | Provides sharding and failover |
| Does not shard data | Uses 16,384 hash slots |
| One logical primary at a time | Multiple primaries can serve different slots |

A useful interview explanation:

Sentinel provides high availability for a primary/replica Redis deployment, while Redis Cluster provides both horizontal data partitioning and high availability.

---

# 9. Circuit Breaker with Resilience4j

## 9.1 Why do we need a circuit breaker?

Imagine Redis becomes unavailable.

Without a circuit breaker, the Java application may continue attempting Redis operations for every incoming request.

Those calls can repeatedly time out.

This can:
- Increase response latency.
- Consume application threads.
- Waste network resources.
- Make recovery more difficult.

A circuit breaker helps prevent repeated calls to an unhealthy dependency.

## 9.2 Circuit breaker states

Resilience4j provides three main states.

### CLOSED

The circuit is closed.

Requests are allowed to call Redis.

The circuit breaker monitors the results and records failures.

### OPEN

The circuit is open.

Requests are rejected without attempting Redis calls.

The application returns HTTP 503.

### HALF_OPEN

After the configured waiting period, the circuit breaker allows a limited number of test calls.

If those calls succeed, the circuit closes.

If they fail sufficiently, it opens again.

## 9.3 Project configuration

The project uses:

| Setting | Value |
|---|---:|
| Failure rate threshold | 50% |
| Sliding window size | 10 calls |
| Minimum number of calls | 5 |
| Open-state waiting period | 10 seconds |
| Half-open permitted calls | 3 |

The circuit breaker uses the configured sliding window to calculate the failure rate.

It does not open merely because one request fails. It evaluates failures after the minimum number of calls has been reached.

## 9.4 Failure handling

The application handles two important situations:

- `CallNotPermittedException`: the circuit is open, so the request is rejected.
- Other Redis exceptions: the Redis operation failed, and the application returns HTTP 503.

The circuit breaker wraps the Redis operation rather than the entire HTTP request handler.

This keeps the protection focused on the external dependency.

---

# 10. Monitoring and Observability

The project uses Micrometer, Prometheus, and Grafana.

## 10.1 Micrometer

Micrometer collects application-level metrics.

The project tracks:
- Redis command execution time.
- HTTP request counts.
- HTTP response status codes.
- HTTP request execution time.

Examples include:

`redis_command_seconds`

`http_requests_total`

`http_server_requests_seconds`

## 10.2 Prometheus

Prometheus scrapes the application's `/metrics` endpoint.

It collects and stores the metrics over time.

The application exposes metrics in Prometheus format using Micrometer's Prometheus registry.

## 10.3 Grafana

Grafana connects to Prometheus and visualizes the collected metrics.

This makes it easier to observe:
- Request volume.
- Response status distribution.
- Latency.
- Redis command execution time.

## 10.4 Why monitoring matters

A backend application should not only work; it should also provide visibility into its behavior.

For example, if the application starts returning many HTTP 503 responses, metrics can help identify a dependency problem.

If Redis command latency increases, the metrics can help identify a performance issue.

Monitoring is particularly important in distributed systems because failures can occur across multiple components.

---

# 11. Docker and Deployment

## 11.1 Why Docker?

Docker packages the Java application and its runtime dependencies into a container.

This provides a consistent runtime environment.

Instead of requiring a developer to manually configure every Java dependency on a deployment machine, the container includes the packaged application and its dependencies.

## 11.2 Multi-stage Docker build

The Dockerfile uses two stages.

**Build stage:**
- Uses a Maven image with Eclipse Temurin 21.
- Copies the Maven project.
- Builds the application.
- Copies runtime dependencies.

**Runtime stage:**
- Uses a smaller Java 21 JRE image.
- Copies compiled classes and dependencies.
- Starts `RateLimiterServer`.

This separates the build environment from the runtime environment.

It also avoids including the full Maven build toolchain in the final application image.

The local development project uses Java 20, while the Docker image runs on Java 21. The application is compatible with the newer runtime.

## 11.3 Container networking

The rate-limiter container connects to the `redis-cluster` Docker network.

This allows it to communicate with Redis using Docker container hostnames rather than requiring the Redis instances to be exposed through localhost.

The application listens on port 8081.

The Docker container maps port 8081 to port 8081 on the host.

---

# 12. Load Testing with k6

## 12.1 Why load test?

A rate limiter should be tested under concurrent traffic.

Manual requests are useful for validating functionality, but they do not adequately demonstrate how the system behaves under load.

k6 generates concurrent HTTP traffic against the application.

## 12.2 Tests performed

The project tested multiple virtual-user configurations.

| Virtual users | Approximate checks | Result |
|---|---:|---|
| 10 | 2,900 | 100% checks passed |
| 100 | 29,000 | 100% checks passed |
| 1,000 | High load | Many failures |

The 1,000-user test produced connection failures and substantially higher latency.

This indicates that the local environment reached a performance limit, although the exact bottleneck was not isolated.

It is important not to claim that the application can sustain 1,000 concurrent users based on these tests.

## 12.3 What did we learn?

Load testing helps reveal behavior that is not visible during ordinary functional testing.

The results demonstrate that:
- The application handled the lower-load tests successfully.
- Higher concurrency increased latency.
- The local environment could not sustain the highest test configuration reliably.

A useful future improvement would be to profile the application and identify whether the bottleneck is the HTTP server, Redis, Docker networking, connection handling, or local hardware.

---

# 13. End-to-End Testing

The following scenarios were successfully tested.

| Test | Expected behavior | Result |
|---|---|---|
| Valid POST request | HTTP 200 | Passed |
| Same idempotency key | Duplicate response, HTTP 200 | Passed |
| First 10 unique requests | HTTP 200 | Passed |
| 11th unique request | HTTP 429 | Passed |
| Redis node failure | HTTP 503 | Passed |
| Circuit breaker after failures | OPEN | Passed |
| Redis recovery | Cluster healthy | Passed |
| First recovery probe | HALF_OPEN | Passed |
| Successful recovery probes | CLOSED | Passed |

The circuit-breaker lifecycle was verified:

CLOSED → OPEN → HALF_OPEN → CLOSED

This was an important test because it demonstrated not just normal functionality but also dependency failure and recovery.

---

# 14. Important Design Decisions and Trade-offs

## Why use Redis instead of an in-memory counter?

Redis provides shared state across multiple application instances.

An in-memory counter would not provide a consistent global rate limit.

## Why use Lua scripts?

Lua scripts execute atomically inside Redis.

This prevents race conditions between checking the request count and incrementing the counter.

## Why use a sliding-window counter?

It provides a balance between accuracy, memory consumption, and performance.

It avoids the fixed-window boundary problem without storing every individual request timestamp.

## Why use hash tags?

Hash tags ensure that all keys accessed by a Lua script belong to the same Redis Cluster hash slot.

## Why use idempotency keys?

They prevent repeated requests with the same key from consuming additional rate-limit capacity.

## Why use a circuit breaker?

It prevents the application from repeatedly attempting Redis operations while Redis is unhealthy.

## Why use Prometheus and Grafana?

They provide visibility into application health, request volume, and latency.

## Why use Docker?

It makes application packaging and deployment more consistent.

---

# 15. Limitations and Potential Future Improvements

The project demonstrates important distributed-system concepts, but it is not intended to be a complete production order-processing platform.

Potential improvements include:

1. Add automated JUnit tests.
2. Add integration tests against Redis.
3. Introduce structured logging instead of relying on stack traces.
4. Improve exception classification and error reporting.
5. Profile and optimize the HTTP server under high concurrency.
6. Add authentication and customer identification beyond a query parameter.
7. Persist original operation results for full production-grade idempotency.
8. Add configuration through environment variables rather than hardcoded settings.
9. Add more detailed monitoring and alerting.
10. Evaluate behavior during Redis Cluster failover and replication lag.

These are potential extensions, not requirements for considering the current project complete.

---

# 16. Interview Preparation: Questions You Should Be Able to Answer

After studying the project, you should be comfortable answering these questions without referring to the code.

### Architecture

1. What problem does your rate limiter solve?
2. Why did you choose Redis?
3. Walk me through the lifecycle of an incoming HTTP request.
4. What responsibilities belong to Java versus Redis?

### Rate limiting

5. Explain fixed-window rate limiting.
6. What is the fixed-window boundary problem?
7. How does a sliding-window log work?
8. How does a sliding-window counter work?
9. Why did you choose the sliding-window counter?
10. What are the trade-offs of an approximate algorithm?

### Redis

11. What is Redis atomicity?
12. What is a race condition?
13. Why did you use Lua scripts?
14. What are Redis hash slots?
15. Why are hash tags important?
16. What happens when a request reaches the wrong Redis Cluster node?

### Idempotency

17. What problem does idempotency solve?
18. How does your implementation identify duplicate requests?
19. Why does the idempotency key have an expiration?
20. How would you implement full idempotency for a real order-processing system?

### High availability and resilience

21. What is the difference between Redis Sentinel and Redis Cluster?
22. What happens when a Redis primary fails?
23. What is a circuit breaker?
24. Explain CLOSED, OPEN, and HALF_OPEN.
25. Why does your application return HTTP 503 when Redis is unavailable?

### Monitoring and performance

26. What does Micrometer do?
27. What does Prometheus do?
28. What does Grafana do?
29. Why did you use k6?
30. What did you learn from the 1,000-virtual-user test?

---

# 17. How to Describe This Project in an Interview

Here is a concise overview you can use as a starting point:

"I built a distributed rate-limiting application using Java and Redis. The application exposes an HTTP API and enforces a limit of 10 requests per customer within a 60-second sliding window.

I implemented fixed-window, sliding-window log, and sliding-window counter algorithms, ultimately choosing the sliding-window counter for its balance of accuracy and memory efficiency.

I used Redis Lua scripts to make the rate-limit checks and counter updates atomic, preventing race conditions under concurrent requests. I also implemented idempotency-key handling to prevent duplicate requests from consuming additional rate-limit capacity.

For availability and resilience, I worked with Redis Sentinel and Redis Cluster, and integrated Resilience4j circuit breakers to handle Redis failures.

Finally, I added Micrometer metrics, Prometheus, and Grafana for monitoring, Docker for containerization, and k6 for load testing."

---

# 18. Final Study Checklist

Before considering yourself ready to discuss the project in an interview, make sure you can:

- [ ] Explain the complete architecture without looking at the diagram.
- [ ] Walk through an incoming HTTP request.
- [ ] Explain all three rate-limiting algorithms.
- [ ] Explain the sliding-window counter formula.
- [ ] Explain why Lua scripts are atomic.
- [ ] Explain Redis Cluster hash slots and hash tags.
- [ ] Explain idempotency and its limitations in this implementation.
- [ ] Explain Sentinel versus Cluster.
- [ ] Explain the circuit-breaker lifecycle.
- [ ] Explain the monitoring architecture.
- [ ] Discuss the k6 results honestly.
- [ ] Explain the important design trade-offs.

**The ultimate goal:** You should be able to explain not only what you implemented, but why you implemented it that way, what alternatives you considered, and what trade-offs you accepted.

That is what turns a completed personal project into a strong backend engineering interview discussion.