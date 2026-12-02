package dev.leagueanalysis.config;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HexFormat;
import java.util.regex.Pattern;

@Component
public final class ServiceAuthenticationFilter implements Filter {
    private static final String UNAUTHORIZED_BODY = "{\"error\":\"UNAUTHORIZED\"}";
    private static final int FILTER_ORDER = Ordered.HIGHEST_PRECEDENCE + 10;
    private static final String PROVIDER_ADMISSION_HEADER = "X-League-Provider-Admission";
    private static final String PROVIDER_CALLER_ATTRIBUTE = ServiceAuthenticationFilter.class.getName() + ".providerCaller";
    private static final Pattern PROVIDER_ADMISSION = Pattern.compile("v1\\.([0-9a-f]{64})\\.([0-9a-f]{64})");

    private final boolean required;
    private final byte[] expectedAuthorization;
    private final byte[] signingKey;

    public ServiceAuthenticationFilter(
            @Value("${league-analysis.service-auth.required:false}") boolean required,
            @Value("${league-analysis.service-auth.token:}") String token) {
        this.required = required;
        if (!token.isEmpty() && !validToken(token)) {
            throw new IllegalStateException("BACKEND_SERVICE_TOKEN must contain at least 32 printable non-whitespace ASCII characters");
        }
        if (required && token.isEmpty()) {
            throw new IllegalStateException("BACKEND_SERVICE_TOKEN is required when BACKEND_AUTH_REQUIRED is true");
        }
        this.expectedAuthorization = token.isEmpty()
                ? new byte[0]
                : ("Bearer " + token).getBytes(StandardCharsets.US_ASCII);
        this.signingKey = token.getBytes(StandardCharsets.US_ASCII);
    }

    @Bean
    public FilterRegistrationBean<ServiceAuthenticationFilter> serviceAuthenticationFilterRegistration() {
        var registration = new FilterRegistrationBean<>(this);
        registration.setOrder(FILTER_ORDER);
        return registration;
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        var httpRequest = (HttpServletRequest) request;
        var httpResponse = (HttpServletResponse) response;
        if (required && !healthRequest(httpRequest) && !authenticated(httpRequest)) {
            unauthorized(httpResponse);
            return;
        }
        var providerCaller = verifiedProviderCaller(httpRequest);
        if (providerCaller != null) httpRequest.setAttribute(PROVIDER_CALLER_ATTRIBUTE, providerCaller);
        else if (signingKey.length == 0) httpRequest.setAttribute(PROVIDER_CALLER_ATTRIBUTE, "peer:" + httpRequest.getRemoteAddr());
        if (signingKey.length > 0 && providerWorkRequest(httpRequest) && providerCaller == null) {
            unauthorized(httpResponse);
            return;
        }
        chain.doFilter(request, response);
    }

    private static void unauthorized(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setHeader("Cache-Control", "no-store");
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(UNAUTHORIZED_BODY);
    }

    /** Controllers use only this authenticated pseudonym for provider-work admission. */
    public static String providerCaller(HttpServletRequest request) {
        var caller = request.getAttribute(PROVIDER_CALLER_ATTRIBUTE);
        if (caller instanceof String value) return value;
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }

    private String verifiedProviderCaller(HttpServletRequest request) {
        if (signingKey.length == 0) return null;
        var values = Collections.list(request.getHeaders(PROVIDER_ADMISSION_HEADER));
        if (values.size() != 1) return null;
        var matcher = PROVIDER_ADMISSION.matcher(values.getFirst());
        if (!matcher.matches()) return null;
        var expected = sign("league-analysis-provider-admission:v1:" + matcher.group(1));
        var supplied = HexFormat.of().parseHex(matcher.group(2));
        return MessageDigest.isEqual(expected, supplied) ? "caller:" + matcher.group(1) : null;
    }

    private byte[] sign(String value) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(signingKey, "HmacSHA256"));
            return mac.doFinal(value.getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException("HMAC_SHA256_UNAVAILABLE", unavailable);
        }
    }

    private static boolean providerWorkRequest(HttpServletRequest request) {
        var method = request.getMethod();
        // Spring may remove matrix parameters while matching controller paths; classify the same form here.
        var uri = request.getRequestURI().replaceAll(";[^/]*", "");
        if (method.equals("POST") && (uri.equals("/api/v1/player-matches")
                || uri.startsWith("/api/v1/player-matches/"))) return true;
        if (!uri.startsWith("/api/v1/matches/")) return false;
        return method.equals("POST") && uri.endsWith("/timeline")
                || (method.equals("GET") || method.equals("HEAD")) && uri.endsWith("/ranks");
    }

    private boolean authenticated(HttpServletRequest request) {
        var supplied = request.getHeader("Authorization");
        var suppliedBytes = supplied == null ? new byte[0] : supplied.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expectedAuthorization, suppliedBytes);
    }

    private static boolean healthRequest(HttpServletRequest request) {
        return (request.getMethod().equals("GET") || request.getMethod().equals("HEAD"))
                && request.getRequestURI().equals("/actuator/health")
                && request.getQueryString() == null;
    }

    private static boolean validToken(String token) {
        if (token.length() < 32) return false;
        for (int index = 0; index < token.length(); index++) {
            char character = token.charAt(index);
            if (character < 0x21 || character > 0x7e) return false;
        }
        return true;
    }
}
