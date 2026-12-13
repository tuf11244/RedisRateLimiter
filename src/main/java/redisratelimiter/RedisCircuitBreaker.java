
package redisratelimiter;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;

import java.time.Duration;

public class RedisCircuitBreaker {

    private static final CircuitBreakerConfig CONFIG =
            CircuitBreakerConfig.custom()
                    .failureRateThreshold(50)
                    .slidingWindowSize(10)
                    .minimumNumberOfCalls(5)
                    .waitDurationInOpenState(Duration.ofSeconds(10))
                    .permittedNumberOfCallsInHalfOpenState(3)
                    .build();

    private static final CircuitBreaker CIRCUIT_BREAKER =
            CircuitBreaker.of("redis", CONFIG);

    public static CircuitBreaker getCircuitBreaker() {
        return CIRCUIT_BREAKER;
    }
}

