package redisratelimiter;

import io.micrometer.core.instrument.Counter;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.micrometer.core.instrument.Timer;

public class MetricsConfig {

    private static final PrometheusMeterRegistry REGISTRY =
            new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);

    public static PrometheusMeterRegistry getRegistry() {
        return REGISTRY;
    }

    public static Timer getRedisTimer() {
        return Timer.builder("redis.command")
                .description("Time spent executing Redis rate limit script")
                .publishPercentileHistogram()
                .register(REGISTRY);
    }

    public static Counter getHttpRequestCounter(int statusCode) {
        return Counter.builder("http.requests")
                .description("Total HTTP requests")
                .tag("status", String.valueOf(statusCode))
                .register(REGISTRY);
    }

    public static Timer getHttpTimer() {
        return Timer.builder("http.server.requests")
                .description("HTTP request processing time")
                .publishPercentileHistogram()
                .register(REGISTRY);
    }

}
