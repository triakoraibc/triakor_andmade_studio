package com.humancraft.platform;

import java.util.Arrays;
import java.util.List;
import java.nio.charset.StandardCharsets;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.core.convert.converter.Converter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

@Configuration
public class SecurityConfiguration {
    @Value("${APP_CORS_ALLOWED_ORIGINS:http://127.0.0.1:5173}")
    private String allowedOrigins;
    @Value("${security.jwt.hmac-secret}")
    private String jwtSecret;
    @Value("${security.jwt.issuer}")
    private String jwtIssuer;
    @Value("${security.jwt.audience}")
    private String jwtAudience;

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
            .cors(Customizer.withDefaults())
            .csrf(csrf -> csrf.disable())
            .oauth2ResourceServer(resourceServer -> resourceServer
                .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter())))
            .authorizeHttpRequests(authorize -> authorize
                .requestMatchers("/api/v1/health", "/actuator/health").permitAll()
                .requestMatchers("/internal/worker/v1/**").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/v1/assets/**").hasRole("ASSET_WRITE")
                .requestMatchers(HttpMethod.GET, "/api/v1/assets/**").hasRole("ASSET_READ")
                .requestMatchers(HttpMethod.POST, "/api/v1/jobs/**").hasRole("JOB_WRITE")
                .requestMatchers(HttpMethod.GET, "/api/v1/jobs/**").hasRole("JOB_READ")
                .requestMatchers(HttpMethod.DELETE, "/api/v1/jobs/**").hasRole("JOB_WRITE")
                .anyRequest().denyAll());
        return http.build();
    }

    @Bean
    JwtDecoder jwtDecoder() {
        if (jwtSecret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("JWT_HMAC_SECRET must contain at least 32 UTF-8 bytes");
        }
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(
            new SecretKeySpec(jwtSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"))
            .macAlgorithm(MacAlgorithm.HS256)
            .build();
        JwtClaimValidator<Object> audienceValidator = new JwtClaimValidator<>(
            "aud",
            audience -> audience instanceof String
                ? jwtAudience.equals(audience)
                : audience instanceof java.util.Collection<?>
                    && ((java.util.Collection<?>) audience).contains(jwtAudience));
        OAuth2TokenValidator<Jwt> validator = new DelegatingOAuth2TokenValidator<>(
            JwtValidators.createDefaultWithIssuer(jwtIssuer),
            audienceValidator);
        decoder.setJwtValidator(validator);
        return decoder;
    }

    @Bean
    Converter<Jwt, ? extends AbstractAuthenticationToken> jwtAuthenticationConverter() {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(jwt -> {
            Object roles = jwt.getClaims().get("roles");
            if (!(roles instanceof List<?> roleList)) return List.of();
            return roleList.stream()
                .filter(String.class::isInstance)
                .map(String.class::cast)
                .filter(role -> role.matches("[A-Z_]{1,64}"))
                .<GrantedAuthority>map(role -> new SimpleGrantedAuthority("ROLE_" + role))
                .toList();
        });
        return converter;
    }

    @Bean
    CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(Arrays.asList(allowedOrigins.split(",")));
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        configuration.setAllowedHeaders(List.of(
            "Authorization", "Content-Type", "Idempotency-Key", "X-Tenant-ID",
            "X-Correlation-ID", "X-Download-Grant"));
        configuration.setAllowCredentials(false);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", configuration);
        return source;
    }
}
