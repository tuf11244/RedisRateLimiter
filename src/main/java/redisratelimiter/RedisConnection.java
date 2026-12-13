
package redisratelimiter;

import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisClientConfig;
import redis.clients.jedis.JedisCluster;

import java.util.Set;

public class RedisConnection {

    private static final Set<HostAndPort> NODES = Set.of(
            new HostAndPort("cluster-node-1", 6379),
            new HostAndPort("cluster-replica-2", 6379),
            new HostAndPort("cluster-replica-3", 6379)
    );

    private static final JedisClientConfig CONFIG = DefaultJedisClientConfig.builder()
            .connectionTimeoutMillis(2000)
            .socketTimeoutMillis(500)
            .build();
    private static final JedisCluster JEDIS_CLUSTER =
            new JedisCluster(NODES, CONFIG);

    public static JedisCluster getPool() {
        return JEDIS_CLUSTER;
    }
}
