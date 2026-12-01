package dev.leagueanalysis.config;

import dev.leagueanalysis.privacy.PrivacyRuntimeGuard;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.util.Comparator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ServiceAuthenticationFilterTest {
    private static final String TOKEN = "0123456789abcdef0123456789abcdef";

    @Test
    void requiredAuthenticationRejectsMissingAndWeakConfiguration() {
        assertThatThrownBy(() -> new ServiceAuthenticationFilter(true, ""))
                .hasMessageContaining("BACKEND_SERVICE_TOKEN");
        assertThatThrownBy(() -> new ServiceAuthenticationFilter(true, "too-short"))
                .hasMessageContaining("BACKEND_SERVICE_TOKEN");
        assertThatThrownBy(() -> new ServiceAuthenticationFilter(false, "0123456789abcdef0123456789abcde\n"))
                .hasMessageContaining("BACKEND_SERVICE_TOKEN");
    }

    @Test
    void unauthenticatedLocalConfigurationPassesRequests() throws Exception {
        var chain = invoke(new ServiceAuthenticationFilter(false, ""), "GET", "/api/v1/demo", null);
        assertThat(chain.chain().getRequest()).isNotNull();
        assertThat(chain.response().getStatus()).isEqualTo(200);
    }

    @Test
    void missingOrWrongCredentialsAreRejectedBeforeEveryBackendRouteFamily() throws Exception {
        var filter = new ServiceAuthenticationFilter(true, TOKEN);
        for (String path : new String[]{"/api/v1/demo", "/api/matches/example/analysis", "/api/local/riot/ingestions"}) {
            var missing = invoke(filter, "GET", path, null);
            assertUnauthorized(missing);
            var wrong = invoke(filter, "POST", path, "Bearer 0123456789abcdef0123456789abcdeg");
            assertUnauthorized(wrong);
        }
    }

    @Test
    void validBearerCredentialPassesThroughExactlyOnce() throws Exception {
        var result = invoke(new ServiceAuthenticationFilter(true, TOKEN), "POST", "/api/v1/player-matches", "Bearer " + TOKEN);
        assertThat(result.chain().getRequest()).isNotNull();
        assertThat(result.response().getContentAsString()).isEmpty();
    }

    @Test
    void onlyStatusGetAndHeadHealthRequestsBypassAuthentication() throws Exception {
        var filter = new ServiceAuthenticationFilter(true, TOKEN);
        assertThat(invoke(filter, "GET", "/actuator/health", null).chain().getRequest()).isNotNull();
        assertThat(invoke(filter, "HEAD", "/actuator/health", null).chain().getRequest()).isNotNull();
        for (var request : new String[][]{{"POST", "/actuator/health"}, {"GET", "/actuator/health/"},
                {"GET", "/actuator/health/readiness"}, {"GET", "//actuator/health"}, {"GET", "/actuator%2Fhealth"}}) {
            assertUnauthorized(invoke(filter, request[0], request[1], null));
        }
    }

    @Test
    void orderedChainAuthenticatesBeforePrivacyAvailabilityAndPreservesHealthChecks() throws Exception {
        var authentication = new ServiceAuthenticationFilter(true, TOKEN);
        var guard = mock(PrivacyRuntimeGuard.class);
        when(guard.privacyAvailabilityFilter()).thenCallRealMethod();
        List<FilterRegistrationBean<? extends Filter>> registrations = List.of(
                authentication.serviceAuthenticationFilterRegistration(),
                guard.privacyAvailabilityFilter());
        assertThat(registrations.get(0).getOrder()).isLessThan(registrations.get(1).getOrder());
        clearInvocations(guard);

        assertUnauthorized(invoke(registrations, "GET", "/api/v1/demo", null));
        assertUnauthorized(invoke(registrations, "POST", "/api/v1/demo", "Bearer wrong"));
        verifyNoInteractions(guard);

        var authenticated = invoke(registrations, "GET", "/api/v1/demo", "Bearer " + TOKEN);
        assertThat(authenticated.chain().getRequest()).isNotNull();
        verify(guard).requireHealthy();
        clearInvocations(guard);

        var health = invoke(registrations, "GET", "/actuator/health", null);
        assertThat(health.chain().getRequest()).isNotNull();
        verify(guard).requireHealthy();
        clearInvocations(guard);

        doThrow(new IllegalStateException("unavailable")).when(guard).requireHealthy();
        var unavailableHealth = invoke(registrations, "HEAD", "/actuator/health", null);
        assertThat(unavailableHealth.chain().getRequest()).isNull();
        assertThat(unavailableHealth.response().getStatus()).isEqualTo(503);
        verify(guard).requireHealthy();
    }

    @Test
    void applicationContextRegistersTheFilter() {
        new ApplicationContextRunner()
                .withUserConfiguration(ServiceAuthenticationFilter.class)
                .withPropertyValues("league-analysis.service-auth.required=true",
                        "league-analysis.service-auth.token=" + TOKEN)
                .run(context -> assertThat(context).hasSingleBean(ServiceAuthenticationFilter.class));
        new ApplicationContextRunner()
                .withUserConfiguration(ServiceAuthenticationFilter.class)
                .withPropertyValues("league-analysis.service-auth.required=true")
                .run(context -> assertThat(context).hasFailed());
    }

    private static Result invoke(ServiceAuthenticationFilter filter, String method, String path, String authorization)
            throws IOException, ServletException {
        var request = new MockHttpServletRequest(method, path);
        if (authorization != null) request.addHeader("Authorization", authorization);
        var response = new MockHttpServletResponse();
        var chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        return new Result(response, chain);
    }

    private static Result invoke(List<FilterRegistrationBean<? extends Filter>> registrations,
            String method, String path, String authorization) throws IOException, ServletException {
        var request = new MockHttpServletRequest(method, path);
        if (authorization != null) request.addHeader("Authorization", authorization);
        var response = new MockHttpServletResponse();
        var terminal = new MockFilterChain();
        FilterChain chain = terminal;
        var filters = registrations.stream()
                .sorted(Comparator.comparingInt(registration -> registration.getOrder()))
                .map(FilterRegistrationBean::getFilter)
                .toList();
        for (int index = filters.size() - 1; index >= 0; index--) {
            var filter = filters.get(index);
            var next = chain;
            chain = (currentRequest, currentResponse) -> filter.doFilter(currentRequest, currentResponse, next);
        }
        chain.doFilter(request, response);
        return new Result(response, terminal);
    }

    private static void assertUnauthorized(Result result) throws Exception {
        assertThat(result.chain().getRequest()).isNull();
        assertThat(result.response().getStatus()).isEqualTo(401);
        assertThat(result.response().getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(result.response().getContentType()).startsWith("application/json");
        assertThat(result.response().getContentAsString()).isEqualTo("{\"error\":\"UNAUTHORIZED\"}");
    }

    private record Result(MockHttpServletResponse response, MockFilterChain chain) {}
}
