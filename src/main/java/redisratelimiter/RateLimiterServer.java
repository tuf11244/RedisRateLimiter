package redisratelimiter;


import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.Timer;
import redis.clients.jedis.JedisCluster;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Supplier;

public class RateLimiterServer {

    private static final String RATE_LIMIT_SCRIPT = """
            local count = redis.call('INCR', KEYS[1])
            
            if count == 1 then
                redis.call('EXPIRE', KEYS[1], 60)
            end
            
            return count
            """;

    private static final String SLIDING_WINDOW_SCRIPT = """
            local key = KEYS[1]
            local now = tonumber(ARGV[1])
            local window = tonumber(ARGV[2])
            local limit = tonumber(ARGV[3])
            local requestId = ARGV[4]
            
            redis.call('ZREMRANGEBYSCORE', key, '-inf', now - window)
            
            local count = redis.call('ZCARD', key)
            
            if count >= limit then
                return 0
            end
            
            redis.call('ZADD', key, now, requestId)
            redis.call('PEXPIRE', key, window)
            
            return 1
            """;

    private static final String SLIDING_WINDOW_COUNTER_SCRIPT = """
            local currentKey = KEYS[1]
            local previousKey = KEYS[2]
            local idempotencyRedisKey = KEYS[3]
            
            local duplicateCheck = redis.call('EXISTS', idempotencyRedisKey)
            
            if duplicateCheck == 1 then
               return -1;
            end
            
            local now = tonumber(ARGV[1])
            local window = tonumber(ARGV[2])
            local limit = tonumber(ARGV[3])
            
            -- Retrieve counters
            local currentCount = tonumber(redis.call('GET', currentKey) or '0')
            local previousCount = tonumber(redis.call('GET', previousKey) or '0')
            
            -- Calculate weighted request count
            local elapsedTime = now % window
            local elapsedFraction = elapsedTime / window
            
            local estimatedCount =
                previousCount * (1 - elapsedFraction) + currentCount
            
            -- Enforce rate limit
            if estimatedCount >= limit then
                return 0
            end
            
            -- Increment current window counter
            redis.call('INCR', currentKey)
            redis.call('PEXPIRE', currentKey, window * 2)
            redis.call('SET', idempotencyRedisKey, '1', 'EX', 10)
            
            return 1
            """;


    private static final CircuitBreaker circuitBreaker =
            RedisCircuitBreaker.getCircuitBreaker();

    public static void main(String[] args) throws IOException {

        int port = args.length > 0 ? Integer.valueOf(args[0]) : 8081;

        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);

        String path = "/api/orders";

        server.createContext(path, exchange -> {

            Timer.Sample httpSample = Timer.start(MetricsConfig.getRegistry());

            String requestType = exchange.getRequestMethod();

            String query = exchange.getRequestURI().getQuery();

            String response = "";
            int statusCode = 0;

            if (!"POST".equals(requestType)) {
                response = requestType + " method not allowed";
                statusCode = 405;

                exchange.getResponseHeaders().set("Allow", "POST");
                sendResponse(exchange, statusCode, response, httpSample);
                exchange.close();
                return;
            }

            if (query == null) {

                response = "Illegal Argument ";
                statusCode = 400;

                sendResponse(exchange, statusCode, response, httpSample);

                exchange.close();
                return;

            }

            //Process the Request
            String[] params = query.split("&");

            String customerId = getCustomerId(params);

            String idempotencyKey = exchange.getRequestHeaders().getFirst("Idempotency-Key");


            if (customerId == null || customerId.isBlank() || !isValidIdempotencyKey(idempotencyKey)) {
                response = "Invalid argument ";
                statusCode = 400;

                sendResponse(exchange, statusCode, response, httpSample);
                exchange.close();
                return;
            }


            try {

                JedisCluster jedis = RedisConnection.getPool();

                String baseKey = "customer:{" + customerId + "}";

                String idempotencyRedisKey = baseKey + ":request:" + idempotencyKey;

                long now = System.currentTimeMillis();
                long window = 60_000;
                int limit = 10;

                long currentWindow = now / window;
                long previousWindow = currentWindow - 1;

                String currentKey = baseKey + ":" + currentWindow;
                String previousKey = baseKey + ":" + previousWindow;

                Timer redisTimer = MetricsConfig.getRedisTimer();

                Timer.Sample sample = Timer.start(MetricsConfig.getRegistry());

                Supplier<Long> redisOperation = CircuitBreaker.decorateSupplier(
                        circuitBreaker,
                        () -> (Long) jedis.eval(
                                SLIDING_WINDOW_COUNTER_SCRIPT,
                                List.of(currentKey, previousKey, idempotencyRedisKey),
                                List.of(
                                        String.valueOf(now),
                                        String.valueOf(window),
                                        String.valueOf(limit)
                                )
                        )
                );
                long result = redisOperation.get();

                if (result == -1 || result == 1) {
                    statusCode = 200;
                    response = result == -1 ? "Duplicate Request Detected for " + customerId : " Order API is working for customer ID " + customerId;


                } else {
                    statusCode = 429;
                    response = "Rate Limit Exceeded ";

                }

                sample.stop(redisTimer);
                sendResponse(exchange, statusCode, response, httpSample);

            } catch (CallNotPermittedException e) {
                statusCode = 503;
                response = "Service temporarily unavailable";

                sendResponse(exchange, statusCode, response, httpSample);

            } catch (Exception e) {

                statusCode = 503;
                response = " Unavailable Service ";
                e.printStackTrace();


                sendResponse(exchange, statusCode, response, httpSample);
            }


            exchange.close();
        });

        server.createContext("/metrics", exchange -> {
            String metrics = MetricsConfig.getRegistry().scrape();

            byte[] responseBytes = metrics.getBytes(StandardCharsets.UTF_8);

            exchange.getResponseHeaders().set(
                    "Content-Type",
                    "text/plain; version=0.0.4; charset=utf-8"
            );

            exchange.sendResponseHeaders(200, responseBytes.length);
            exchange.getResponseBody().write(responseBytes);
            exchange.close();
        });

        server.createContext("/circuit-breaker", exchange -> {
            String state = circuitBreaker.getState().name();

            byte[] response = state.getBytes(StandardCharsets.UTF_8);

            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });


        // 3. Register shutdown hook
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("Application shutting down...");
            server.stop(1);
            RedisConnection.getPool().close();
        }));

        server.start();

        System.out.println(" Server started on port  " + port);
    }

    private static String getCustomerId(String[] params) {

        if (params == null || params.length == 0) {
            return null;
        }

        for (String param : params) {

            String[] arr = param.split("=", 2);

            if (arr.length == 2 && arr[0].equals("customerId")) {

                try {
                    String customerIdValue = URLDecoder.decode(arr[1], StandardCharsets.UTF_8);
                    int customerId = Integer.valueOf(customerIdValue);

                    return customerId > 0 ? customerIdValue : null;

                } catch (IllegalArgumentException e) {
                    return null;
                }

            }
        }
        return null;
    }

    private static boolean isValidIdempotencyKey(String idempotencyKey) {

        return idempotencyKey != null && !idempotencyKey.isBlank() && idempotencyKey.matches("[A-Za-z0-9_-]{1,64}");

    }


    private static void sendResponse(HttpExchange exchange, int statusCode, String response, Timer.Sample httpSample) throws IOException {

        MetricsConfig.getHttpRequestCounter(statusCode).increment();

        httpSample.stop(MetricsConfig.getHttpTimer());

        byte[] responseBytes = response.getBytes(StandardCharsets.UTF_8);

        exchange.sendResponseHeaders(statusCode, responseBytes.length);
        exchange.getResponseBody().write(responseBytes);

    }


}
