package com.taskpilot.infrastructure.config.security;

import org.springframework.beans.factory.annotation.Autowired;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.taskpilot.infrastructure.config.security.oauth2.HttpCookieOAuth2AuthorizationRequestRepository;
import com.taskpilot.infrastructure.config.security.oauth2.OAuth2Properties;
import com.taskpilot.infrastructure.config.security.oauth2.OAuth2PublicOriginFilter;
import com.taskpilot.infrastructure.dto.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestRedirectFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import jakarta.servlet.*;
import java.util.List;

@RequiredArgsConstructor
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {
        private final CorsOriginProperties corsOriginProperties;
        private final JwtAuthenticationFilter jwtAuthFilter;

        @Autowired(required = false)
        private HttpCookieOAuth2AuthorizationRequestRepository cookieAuthorizationRequestRepository;

        @Autowired(required = false)
        private OAuth2Properties oAuth2Properties;

        @Autowired(required = false)
        private AuthenticationSuccessHandler oAuth2LoginSuccessHandler;

        @Autowired(required = false)
        private AuthenticationFailureHandler oAuth2LoginFailureHandler;

        private static final ObjectMapper objectMapper = new ObjectMapper()
                        .registerModule(new JavaTimeModule())
                        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        @Bean
        public SecurityFilterChain filterChain(HttpSecurity http)
                        throws Exception {
                http.cors(cors -> cors.configurationSource(corsConfigurationSource()))
                                .csrf(AbstractHttpConfigurer::disable)
                                .formLogin(AbstractHttpConfigurer::disable)
                                .httpBasic(AbstractHttpConfigurer::disable)
                                .authorizeHttpRequests(auth -> auth
                                                .dispatcherTypeMatchers(DispatcherType.ASYNC)
                                                .permitAll()
                                                .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                                                .requestMatchers(HttpMethod.POST, "/api/v1/integrations/livekit/room-events").permitAll()
                                                .requestMatchers("/actuator/health").permitAll()
                                                .requestMatchers("/actuator/**").hasRole("ADMIN")
                                                .requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
                                                .requestMatchers("/api/v1/auth/logout").authenticated()
                                                .requestMatchers(
                                                                "/api/v1/auth/register",
                                                                "/api/v1/auth/verify-email",
                                                                "/api/v1/auth/verify-email/resend",
                                                                "/api/v1/auth/password-setup/complete",
                                                                "/api/v1/auth/restore/confirm",
                                                                "/api/v1/auth/restore/cancel",
                                                                "/api/v1/auth/login",
                                                                "/api/v1/auth/refresh",
                                                                "/api/v1/auth/forgot-password",
                                                                "/api/v1/auth/reset-password",
                                                                "/api/v1/auth/oauth2/**",
                                                                "/oauth2/**",
                                                                "/login/oauth2/**",
                                                                "/ws/**")
                                                .permitAll()
                                                .requestMatchers(HttpMethod.POST, "/api/v1/webhooks/livekit").permitAll()
                                                .requestMatchers(HttpMethod.GET, "/api/v1/projects/*/files/*/stream").permitAll()
                                                .requestMatchers(HttpMethod.HEAD, "/api/v1/projects/*/files/*/stream").permitAll()
                                                .requestMatchers("/v3/api-docs/**", "/swagger-ui/**",
                                                                "/swagger-ui.html")
                                                .permitAll()
                                                .requestMatchers("/api/v1/ai/**").authenticated()
                                                .anyRequest().authenticated());

                if (cookieAuthorizationRequestRepository != null && oAuth2LoginSuccessHandler != null) {
                        if (oAuth2Properties != null) {
                                http.addFilterBefore(
                                                new OAuth2PublicOriginFilter(oAuth2Properties),
                                                OAuth2AuthorizationRequestRedirectFilter.class);
                        }
                        http.oauth2Login(oauth2 -> oauth2
                                        .authorizationEndpoint(authEndpoint -> authEndpoint
                                                        .authorizationRequestRepository(cookieAuthorizationRequestRepository))
                                        .successHandler(oAuth2LoginSuccessHandler)
                                        .failureHandler(oAuth2LoginFailureHandler));
                }

                http.exceptionHandling(ex -> ex
                                                .authenticationEntryPoint((request, response, authException) -> {
                                                        response.setStatus(HttpStatus.UNAUTHORIZED.value());
                                                        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                                                        ApiResponse<Void> apiResponse = ApiResponse.error(
                                                                        HttpStatus.UNAUTHORIZED.value(),
                                                                        "Unauthorized. Please provide a valid token.");
                                                        response.getWriter().write(
                                                                        objectMapper.writeValueAsString(apiResponse));
                                                })
                                                .accessDeniedHandler((request, response, accessDeniedException) -> {
                                                        response.setStatus(HttpStatus.FORBIDDEN.value());
                                                        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                                                        ApiResponse<Void> apiResponse = ApiResponse.error(
                                                                        HttpStatus.FORBIDDEN.value(),
                                                                        "Access denied. Admin role required.");
                                                        response.getWriter().write(
                                                                        objectMapper.writeValueAsString(apiResponse));
                                                }))
                                .sessionManagement(session -> session
                                                .sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                                .addFilterBefore(jwtAuthFilter, UsernamePasswordAuthenticationFilter.class);
                return http.build();

        }

        @Bean
        public CorsConfigurationSource corsConfigurationSource() {
                CorsConfiguration configuration = new CorsConfiguration();
                configuration.setAllowedOrigins(corsOriginProperties.getAllowedOrigins());
                configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
                configuration.setAllowedHeaders(List.of(
                                "Authorization",
                                "Content-Type",
                                "Accept",
                                "Origin",
                                "X-Requested-With",
                                "Cache-Control",
                                "Idempotency-Key"));
                configuration.setExposedHeaders(List.of(
                                "Authorization",
                                // Range streaming headers
                                "Accept-Ranges", "Content-Range", "Content-Length", "Content-Disposition",
                                // SSE required headers
                                "Cache-Control", "Content-Type", "X-Accel-Buffering"));
                configuration.setAllowCredentials(false);
                configuration.setMaxAge(3600L);

                UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
                source.registerCorsConfiguration("/**", configuration);
                return source;
        }
}
