package com.ticketrush.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, 
                                                   JwtAuthenticationConverter jwtConverter,
                                                   RestSecurityErrorHandler errors,
                                                   @Value("${server.port:8080}") int serverPort,
                                                   @Value("${management.server.port:0}") int managementPort) throws Exception {
        http
            .csrf(csrf -> csrf.disable())
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .exceptionHandling(e -> e.authenticationEntryPoint(errors).accessDeniedHandler(errors))
            .authorizeHttpRequests(auth -> auth
                // public
                .requestMatchers(
                        "/api/v1/auth/**",
                        "/health",
                        "/livez",
                        "/readyz",
                        "/actuator/health",
                        "/actuator/health/liveness",
                        "/actuator/health/readiness",
                        "/gate.html"
                ).permitAll()
                .requestMatchers("/ws/**").permitAll()
                // waiting room (must come BEFORE generic /api/v1/shows/** GET permitAll)
                .requestMatchers(HttpMethod.POST, "/api/v1/shows/*/waiting-room/admit").hasAnyRole("ORGANIZER", "ADMIN")
                .requestMatchers("/api/v1/shows/*/waiting-room/**").hasAnyRole("CUSTOMER", "ORGANIZER", "ADMIN")
                .requestMatchers(HttpMethod.GET, "/api/v1/events/**", "/api/v1/venues/**", "/api/v1/shows/**").permitAll()
                // Internal Prometheus scrape endpoint: ONLY permitted unauthenticated when bound to dedicated management port (restricted in k8s via NetworkPolicy + no Ingress route)
                .requestMatchers(req -> "GET".equals(req.getMethod())
                        && managementPort > 0
                        && managementPort != serverPort
                        && req.getLocalPort() == managementPort
                        && "/actuator/prometheus".equals(req.getRequestURI())).permitAll()
                // admin-only
                .requestMatchers("/actuator/**").hasRole("ADMIN")
                .requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
                // buying: must come BEFORE generic catalogue POST rules
                .requestMatchers(HttpMethod.POST, "/api/v1/shows/*/holds").hasAnyRole("CUSTOMER", "ORGANIZER", "ADMIN")
                .requestMatchers(HttpMethod.POST, "/api/v1/shows/*/checkin").hasAnyRole("ORGANIZER", "ADMIN")
                .requestMatchers("/api/v1/organizer/**").hasAnyRole("ORGANIZER", "ADMIN")
                .requestMatchers("/api/v1/bookings/**").hasAnyRole("CUSTOMER", "ORGANIZER", "ADMIN")
                .requestMatchers("/api/v1/tickets/**").hasAnyRole("CUSTOMER", "ORGANIZER", "ADMIN")
                // catalogue writes
                .requestMatchers(HttpMethod.POST, "/api/v1/events", "/api/v1/venues", "/api/v1/shows").hasAnyRole("ORGANIZER", "ADMIN")
                .requestMatchers(HttpMethod.PUT, "/api/v1/events/*", "/api/v1/venues/*", "/api/v1/shows/*").hasAnyRole("ORGANIZER", "ADMIN")
                .requestMatchers(HttpMethod.PATCH, "/api/v1/events/*", "/api/v1/venues/*", "/api/v1/shows/*").hasAnyRole("ORGANIZER", "ADMIN")
                .requestMatchers(HttpMethod.DELETE, "/api/v1/events/*", "/api/v1/venues/*", "/api/v1/shows/*").hasAnyRole("ORGANIZER", "ADMIN")
                // safety net
                .anyRequest().authenticated()
            )
            .oauth2ResourceServer(oauth2 -> oauth2
                .jwt(j -> j.jwtAuthenticationConverter(jwtConverter))
                .authenticationEntryPoint(errors)
                .accessDeniedHandler(errors));

        return http.build();
    }
}
