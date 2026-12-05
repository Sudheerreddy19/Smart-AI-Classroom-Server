package com.finalYear.smartClassRoom.config;

import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Component
@RequiredArgsConstructor
@Slf4j
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private final JwtService jwtService;
    private final UserDetailsService userDetailsService;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getServletPath();
        return path.startsWith("/api/auth")
                || path.startsWith("/swagger-ui")
                || path.startsWith("/v3/api-docs")
                || path.startsWith("/api/v3/api-docs")
                || path.startsWith("/actuator")
                || path.equals("/")
                || path.equals("/error")
                || path.startsWith("/ws");
    }

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain
    ) throws ServletException, IOException {

        final String authHeader = request.getHeader("Authorization");
        final String kioskHeader = request.getHeader("X-Jarvis-Kiosk-Token");

        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            authenticateKioskIfPresent(request, kioskHeader);
            filterChain.doFilter(request, response);
            return;
        }

        String jwt = authHeader.substring(7);

        try {

            String username = jwtService.extractUsername(jwt);

            if (username != null &&
                    SecurityContextHolder.getContext().getAuthentication() == null) {

                UserDetails userDetails =
                        userDetailsService.loadUserByUsername(username);

                if (jwtService.isTokenValid(jwt, userDetails)) {

                    UsernamePasswordAuthenticationToken authentication =
                            new UsernamePasswordAuthenticationToken(
                                    userDetails,
                                    null,
                                    userDetails.getAuthorities());

                    authentication.setDetails(
                            new WebAuthenticationDetailsSource()
                                    .buildDetails(request));

                    SecurityContextHolder.getContext()
                            .setAuthentication(authentication);
                }
            }

        } catch (JwtException ex) {

            log.warn("Invalid JWT Token: {}", ex.getMessage());

        } catch (UsernameNotFoundException ex) {

            log.warn("User not found during authentication: {}", ex.getMessage());

        } catch (IllegalArgumentException ex) {

            log.error("Authentication error: {}", ex.getMessage());
            log.debug("Authentication exception detail", ex);

        }

        filterChain.doFilter(request, response);
    }

    private void authenticateKioskIfPresent(HttpServletRequest request, String kioskToken) {
        if (kioskToken == null || kioskToken.isBlank()
                || SecurityContextHolder.getContext().getAuthentication() != null) {
            return;
        }
        try {
            io.jsonwebtoken.Claims claims = jwtService.extractKioskClaimsIfValid(kioskToken.trim());
            if (claims == null) {
                return;
            }
            Object rawCid = claims.get("classroomId");
            Long classroomId = (rawCid instanceof Number n) ? n.longValue() : 1L;
            String clientId = claims.get("clientId", String.class);
            @SuppressWarnings("unchecked")
            java.util.List<String> targets = claims.get("allowedTargets", java.util.List.class);

            KioskPrincipal principal = new KioskPrincipal(classroomId, clientId, targets);
            UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                    principal, null, principal.getAuthorities());
            auth.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
            SecurityContextHolder.getContext().setAuthentication(auth);
        } catch (Exception ex) {
            log.warn("Failed to authenticate JARVIS kiosk token: {}", ex.getMessage());
        }
    }






















}