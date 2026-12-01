package iuh.fit.se.gateway.filter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.support.ipresolver.RemoteAddressResolver;
import org.springframework.cloud.gateway.support.ipresolver.XForwardedRemoteAddressResolver;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;

/**
 * Giới hạn số lần gọi các API xác thực công khai theo địa chỉ IP thật của người dùng,
 * chống dò mật khẩu / mã OTP và spam email. Đếm trong Redis theo cửa sổ 1 phút.
 * Redis lỗi hoặc chậm thì cho request đi qua: không để Redis làm hỏng việc đăng nhập.
 */
@Component
public class AuthRateLimitFilter implements GlobalFilter, Ordered {

    static final String MESSAGE = "Bạn thao tác quá nhiều lần, vui lòng thử lại sau ít phút.";

    /** Số lần tối đa mỗi phút cho một địa chỉ IP (chỉ tính POST). */
    static final Map<String, Integer> LIMITS_PER_MINUTE = Map.of(
            "/api/auth/login", 10,
            "/api/auth/register", 5,
            "/api/auth/resend-otp", 3,
            "/api/auth/forgot-password", 3,
            "/api/auth/verify-email", 10,
            "/api/auth/reset-password", 10
    );

    private static final Logger log = LoggerFactory.getLogger(AuthRateLimitFilter.class);
    private static final long WINDOW_SECONDS = 60;
    private static final Duration REDIS_TIMEOUT = Duration.ofMillis(500);

    private final ReactiveStringRedisTemplate redis;
    private final RemoteAddressResolver clientIpResolver;
    private final Clock clock;

    /**
     * @param trustedProxies số proxy đứng trước gateway, mỗi proxy thêm một địa chỉ vào X-Forwarded-For.
     *                       Docker: Caddy (ghi IP người dùng) → nginx của frontend (thêm IP Caddy) = 2.
     *                       Không có X-Forwarded-For (chạy dev) thì dùng địa chỉ kết nối trực tiếp.
     */
    @Autowired
    public AuthRateLimitFilter(ReactiveStringRedisTemplate redis,
                               @Value("${app.rate-limit.trusted-proxies:2}") int trustedProxies) {
        this(redis, XForwardedRemoteAddressResolver.maxTrustedIndex(trustedProxies), Clock.systemUTC());
    }

    AuthRateLimitFilter(ReactiveStringRedisTemplate redis, RemoteAddressResolver clientIpResolver, Clock clock) {
        this.redis = redis;
        this.clientIpResolver = clientIpResolver;
        this.clock = clock;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String path = exchange.getRequest().getURI().getPath();
        Integer limit = LIMITS_PER_MINUTE.get(path);
        if (limit == null || !HttpMethod.POST.equals(exchange.getRequest().getMethod())) {
            return chain.filter(exchange);
        }
        String clientIp = clientIp(exchange);
        if (clientIp == null) {
            return chain.filter(exchange);
        }

        long nowSeconds = clock.instant().getEpochSecond();
        long window = nowSeconds / WINDOW_SECONDS;
        // Khóa gắn số thứ tự cửa sổ: lỡ không đặt được hạn thì phút sau vẫn dùng khóa mới, không chặn mãi.
        String key = "rate-limit:" + path + ":" + clientIp + ":" + window;

        return redis.opsForValue().increment(key)
                .flatMap(count -> count == 1
                        ? redis.expire(key, Duration.ofSeconds(WINDOW_SECONDS + 5)).thenReturn(count)
                        : Mono.just(count))
                .timeout(REDIS_TIMEOUT)
                .map(count -> count <= limit)
                .onErrorResume(ex -> {
                    log.warn("Không kiểm tra được giới hạn tần suất (Redis): {}", ex.toString());
                    return Mono.just(true);
                })
                .flatMap(allowed -> allowed
                        ? chain.filter(exchange)
                        : tooManyRequests(exchange, WINDOW_SECONDS - nowSeconds % WINDOW_SECONDS));
    }

    private String clientIp(ServerWebExchange exchange) {
        InetSocketAddress address = clientIpResolver.resolve(exchange);
        if (address == null) return null;
        String host = address.getHostString();
        return host == null || host.isBlank() ? null : host;
    }

    private Mono<Void> tooManyRequests(ServerWebExchange exchange, long retryAfterSeconds) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        response.getHeaders().set(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds));
        String body = "{\"message\":\"" + MESSAGE + "\",\"error\":\"Too Many Requests\"}";
        DataBuffer buffer = response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }

    /** Chạy trước JwtAuthGlobalFilter (-1). */
    @Override
    public int getOrder() {
        return -2;
    }
}
