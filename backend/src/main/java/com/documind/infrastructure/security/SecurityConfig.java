package com.documind.infrastructure.security;

import com.documind.service.document.DevCallerFallbackEnabledCondition;
import jakarta.servlet.DispatcherType;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.HeadersConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.header.writers.StaticHeadersWriter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * Stateless Spring Security 6 configuration with Bearer JWT authentication,
 * {@link DispatcherType#ASYNC} support for SSE streaming, and RFC 7807 error handlers.
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    private static final int BCRYPT_STRENGTH = 10;
    private static final long HSTS_MAX_AGE_SECONDS = 31_536_000L;
    private static final String PERMISSIONS_POLICY =
        "camera=(), microphone=(), geolocation=(), payment=()";
    private static final String CSP_STRICT_API =
        "default-src 'none'; frame-ancestors 'none'; base-uri 'none'";
    private static final String CSP_INLINE_DOCUMENT =
        "default-src 'none'; object-src 'self'; img-src 'self' data:; style-src 'unsafe-inline'; frame-ancestors 'none'";
    private static final String CSP_SWAGGER_UI =
        "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; "
            + "img-src 'self' data:; font-src 'self' data:; frame-ancestors 'none'; base-uri 'self'";

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(BCRYPT_STRENGTH);
    }

    @Bean
    public FilterRegistrationBean<JwtAuthenticationFilter> jwtAuthenticationFilterRegistration(
        JwtAuthenticationFilter jwtAuthenticationFilter
    ) {
        FilterRegistrationBean<JwtAuthenticationFilter> registration =
            new FilterRegistrationBean<>(jwtAuthenticationFilter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    @Conditional(DevCallerFallbackEnabledCondition.class)
    public FilterRegistrationBean<DevHeaderAuthenticationFilter> devHeaderAuthenticationFilterRegistration(
        DevHeaderAuthenticationFilter devHeaderAuthenticationFilter
    ) {
        FilterRegistrationBean<DevHeaderAuthenticationFilter> registration =
            new FilterRegistrationBean<>(devHeaderAuthenticationFilter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource(CorsProperties corsProperties) {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(corsProperties.allowedOrigins());
        config.setAllowedMethods(corsProperties.allowedMethods());
        config.setAllowedHeaders(corsProperties.allowedHeaders());
        config.setExposedHeaders(corsProperties.exposedHeaders());
        // Bearer JWTs are sent via Authorization header rather than cookies, preventing cross-site CSRF.
        config.setAllowCredentials(false);
        config.setMaxAge(corsProperties.maxAge().toSeconds());

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", config);
        return source;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(
        HttpSecurity http,
        Environment environment,
        JwtAuthenticationFilter jwtAuthenticationFilter,
        ObjectProvider<DevHeaderAuthenticationFilter> devHeaderAuthenticationFilterProvider,
        ProblemDetailAuthenticationEntryPoint authenticationEntryPoint,
        ProblemDetailAccessDeniedHandler accessDeniedHandler
    ) throws Exception {
        boolean prodProfile = environment.acceptsProfiles(Profiles.of("prod"));
        http
            .cors(Customizer.withDefaults())
            .csrf(AbstractHttpConfigurer::disable)
            .httpBasic(AbstractHttpConfigurer::disable)
            .formLogin(AbstractHttpConfigurer::disable)
            .logout(AbstractHttpConfigurer::disable)
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .securityContext(context -> context.securityContextRepository(new RequestAttributeSecurityContextRepository()))
            .headers(headers -> headers
                .contentTypeOptions(Customizer.withDefaults())
                .frameOptions(HeadersConfigurer.FrameOptionsConfig::deny)
                // Suppress Referer so short-lived ?token= document preview URLs cannot leak in cross-origin headers.
                .referrerPolicy(referrer -> referrer.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER))
                .httpStrictTransportSecurity(hsts -> hsts
                    .maxAgeInSeconds(HSTS_MAX_AGE_SECONDS)
                    .includeSubDomains(true)
                )
                .addHeaderWriter(new StaticHeadersWriter("Permissions-Policy", PERMISSIONS_POLICY))
                .addHeaderWriter((request, response) -> response.setHeader(
                    "Content-Security-Policy",
                    resolveContentSecurityPolicy(request.getRequestURI(), prodProfile)
                ))
            )
            .exceptionHandling(exceptions -> exceptions
                .authenticationEntryPoint(authenticationEntryPoint)
                .accessDeniedHandler(accessDeniedHandler)
            )
            .authorizeHttpRequests(auth -> {
                auth
                    .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/v1/auth/login", "/api/v1/auth/refresh").permitAll()
                    .requestMatchers(HttpMethod.GET, "/api/v1/documents/*/content").permitAll()
                    .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info").permitAll();
                if (!prodProfile) {
                    auth.requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll();
                }
                auth
                    .requestMatchers("/api/v1/admin/**").hasRole("SYSTEM_ADMIN")
                    .dispatcherTypeMatchers(DispatcherType.ASYNC).authenticated()
                    .anyRequest().authenticated();
            })
            .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);

        DevHeaderAuthenticationFilter devHeaderFilter = devHeaderAuthenticationFilterProvider.getIfAvailable();
        if (devHeaderFilter != null) {
            http.addFilterAfter(devHeaderFilter, JwtAuthenticationFilter.class);
        }

        return http.build();
    }

    static String resolveContentSecurityPolicy(String requestUri, boolean prodProfile) {
        String path = requestUri != null ? requestUri : "";
        if (!prodProfile && (path.startsWith("/swagger-ui") || path.startsWith("/v3/api-docs"))) {
            return CSP_SWAGGER_UI;
        }
        if (path.startsWith("/api/v1/documents/") && path.endsWith("/content")) {
            return CSP_INLINE_DOCUMENT;
        }
        return CSP_STRICT_API;
    }
}
