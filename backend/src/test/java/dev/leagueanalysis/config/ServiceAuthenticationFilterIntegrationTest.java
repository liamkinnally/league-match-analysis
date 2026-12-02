package dev.leagueanalysis.config;

import dev.leagueanalysis.privacy.PrivacyRuntimeGuard;
import dev.leagueanalysis.support.PostgresTestConfiguration;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.convention.TestBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "league-analysis.service-auth.required=true",
                "league-analysis.service-auth.token=" + ServiceAuthenticationFilterIntegrationTest.TOKEN
        })
@Import(PostgresTestConfiguration.class)
class ServiceAuthenticationFilterIntegrationTest {
    static final String TOKEN = "0123456789abcdef0123456789abcdef";

    @Value("${local.server.port}") int port;

    @TestBean(methodName = "guardWithProductionFilter", enforceOverride = true)
    PrivacyRuntimeGuard guard;

    static PrivacyRuntimeGuard guardWithProductionFilter() {
        var guard = mock(PrivacyRuntimeGuard.class);
        doCallRealMethod().when(guard).privacyAvailabilityFilter();
        return guard;
    }

    @BeforeEach
    void makeGuardUnhealthy() {
        doThrow(new IllegalStateException("unavailable")).when(guard).requireHealthy();
        clearInvocations(guard);
    }

    @Test
    void embeddedServletChainAuthenticatesBeforePrivacyAvailability() throws Exception {
        assertThat(send("GET", "/api/v1/leaderboard/na", null).statusCode()).isEqualTo(401);
        assertThat(send("GET", "/api/v1/leaderboard/na", "Bearer 0123456789abcdef0123456789abcdeg").statusCode())
                .isEqualTo(401);
        verify(guard, never()).requireHealthy();

        assertThat(send("GET", "/api/v1/leaderboard/na", "Bearer " + TOKEN).statusCode()).isEqualTo(503);
        verify(guard).requireHealthy();
        clearInvocations(guard);

        assertThat(send("GET", "/actuator/health", null).statusCode()).isEqualTo(503);
        verify(guard).requireHealthy();
        clearInvocations(guard);

        assertThat(send("HEAD", "/actuator/health", null).statusCode()).isEqualTo(503);
        verify(guard).requireHealthy();
    }

    private HttpResponse<Void> send(String method, String path, String authorization) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (authorization != null) request.header("Authorization", authorization);
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.discarding());
        }
    }
}
