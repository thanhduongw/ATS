package iuh.fit.se.gateway.filter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.support.ipresolver.XForwardedRemoteAddressResolver;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AuthRateLimitFilterTest {

    // Giây thứ 20 của phút: còn 40 giây tới cửa sổ mới.
    private static final Instant NOW = Instant.parse("2026-12-02T08:00:20Z");

    private ReactiveStringRedisTemplate redis;
    private ReactiveValueOperations<String, String> ops;
    private AuthRateLimitFilter filter;
    private AtomicBoolean passed;
    private GatewayFilterChain chain;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(ReactiveStringRedisTemplate.class);
        ops = mock(ReactiveValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(redis.expire(anyString(), any())).thenReturn(Mono.just(true));
        filter = new AuthRateLimitFilter(redis, XForwardedRemoteAddressResolver.maxTrustedIndex(2),
                Clock.fixed(NOW, ZoneOffset.UTC));
        passed = new AtomicBoolean(false);
        chain = exchange -> {
            passed.set(true);
            return Mono.empty();
        };
    }

    private MockServerWebExchange post(String path, String forwardedFor) {
        MockServerHttpRequest.BaseBuilder<?> request = MockServerHttpRequest.post(path)
                .remoteAddress(new InetSocketAddress("172.18.0.9", 40000));
        if (forwardedFor != null) request.header("X-Forwarded-For", forwardedFor);
        return MockServerWebExchange.from(request);
    }

    @Test
    void allowsRequestsWithinLimitAndSetsExpiryOnFirstHit() {
        when(ops.increment(anyString())).thenReturn(Mono.just(1L));

        filter.filter(post("/api/auth/login", null), chain).block();

        assertThat(passed).isTrue();
        verify(redis).expire(anyString(), any());
    }

    @Test
    void rejectsWithVietnameseMessageWhenLimitExceeded() {
        when(ops.increment(anyString())).thenReturn(Mono.just(11L));
        MockServerWebExchange exchange = post("/api/auth/login", null);

        filter.filter(exchange, chain).block();

        assertThat(passed).isFalse();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(exchange.getResponse().getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("40");
        assertThat(exchange.getResponse().getBodyAsString().block()).contains(AuthRateLimitFilter.MESSAGE);
    }

    @Test
    void otpResendHasStricterLimit() {
        when(ops.increment(anyString())).thenReturn(Mono.just(4L));

        filter.filter(post("/api/auth/resend-otp", null), chain).block();

        assertThat(passed).isFalse();
    }

    @Test
    void letsRequestThroughWhenRedisFails() {
        when(ops.increment(anyString())).thenReturn(Mono.error(new IllegalStateException("redis down")));

        filter.filter(post("/api/auth/login", null), chain).block();

        assertThat(passed).isTrue();
    }

    @Test
    void ignoresOtherPathsAndMethods() {
        filter.filter(post("/api/recruitment/public/jobs", null), chain).block();
        filter.filter(MockServerWebExchange.from(MockServerHttpRequest.get("/api/auth/login")), chain).block();

        assertThat(passed).isTrue();
        verify(ops, never()).increment(anyString());
    }

    @Test
    void countsByRealClientIpBehindCaddyAndNginx() {
        when(ops.increment(anyString())).thenReturn(Mono.just(1L));

        // Caddy ghi IP người dùng, nginx thêm IP của Caddy; IP người dùng tự chèn phía trước bị bỏ qua.
        filter.filter(post("/api/auth/login", "1.2.3.4, 203.0.113.7, 172.18.0.5"), chain).block();

        verify(ops).increment("rate-limit:/api/auth/login:203.0.113.7:" + NOW.getEpochSecond() / 60);
    }

    @Test
    void fallsBackToConnectionAddressWithoutForwardedHeader() {
        when(ops.increment(anyString())).thenReturn(Mono.just(1L));

        filter.filter(post("/api/auth/login", null), chain).block();

        verify(ops).increment("rate-limit:/api/auth/login:172.18.0.9:" + NOW.getEpochSecond() / 60);
    }
}
