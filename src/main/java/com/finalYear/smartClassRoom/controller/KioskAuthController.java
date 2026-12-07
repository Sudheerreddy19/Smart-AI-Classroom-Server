package com.finalYear.smartClassRoom.controller;

import com.finalYear.smartClassRoom.ai.provider.RateLimiterService;
import com.finalYear.smartClassRoom.config.JwtService;
import com.finalYear.smartClassRoom.config.KioskPrincipal;
import com.finalYear.smartClassRoom.entity.Classroom;
import com.finalYear.smartClassRoom.repository.ClassroomRepository;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * Issues short-lived, scope-restricted Kiosk JWTs (ROLE_KIOSK) so the classroom
 * JARVIS display can execute approved device commands (LIGHT, FAN, ALL) without
 * requiring an individual teacher login on every boot, while rejecting unverified
 * external callers.
 */
@RestController
@RequestMapping("/api/kiosk")
@RequiredArgsConstructor
@CrossOrigin(origins = "*")
@Slf4j
public class KioskAuthController {

    private static final Set<String> VALID_CLIENT_IDS = Set.of("classroom-ai-kiosk", "jarvis-kiosk");

    private final JwtService jwtService;
    private final ClassroomRepository classroomRepository;
    private final RateLimiterService rateLimiterService;

    @Value("${app.kiosk.enabled:true}")
    private boolean kioskEnabled = true;

    @Value("${app.kiosk.pairing-key:}")
    private String configuredPairingKey = "";

    @Value("${app.kiosk.ttl-seconds:1800}")
    private long kioskTtlSeconds = 1800;

    @Value("${app.kiosk.require-origin:false}")
    private boolean requireOrigin = false;

    @Value("${app.kiosk.allowed-origins:http://localhost:5173,http://localhost:5174,http://localhost:3000,http://127.0.0.1:5173,http://127.0.0.1:5174,http://localhost:*,http://127.0.0.1:*,https://*.onrender.com,https://*.netlify.app,https://*.vercel.app,https://*.railway.app,https://*.up.railway.app}")
    private String allowedOriginsCsv = "";

    @PostMapping("/session")
    public ResponseEntity<Map<String, Object>> issueKioskSession(
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "X-Jarvis-Kiosk-Client", required = false) String clientHeader,
            @RequestHeader(value = "X-Kiosk-Pairing-Key", required = false) String pairingHeader,
            @RequestHeader(value = "Origin", required = false) String origin,
            @RequestHeader(value = "Referer", required = false) String referer,
            HttpServletRequest request) {

        if (!kioskEnabled) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "status", "DISABLED",
                    "message", "JARVIS Kiosk control mode is disabled on the server."
            ));
        }

        String clientId = (clientHeader != null && !clientHeader.isBlank())
                ? clientHeader.trim().toLowerCase(Locale.ROOT)
                : "";
        if (!VALID_CLIENT_IDS.contains(clientId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "status", "FORBIDDEN",
                    "message", "Missing or unrecognized JARVIS kiosk client header."
            ));
        }

        // Validate Origin/Referer against allowlist when present (or mandatory if requireOrigin=true)
        String sourceOrigin = (origin != null && !origin.isBlank()) ? origin : extractOriginFromReferer(referer);
        if (requireOrigin && (sourceOrigin == null || sourceOrigin.isBlank())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "status", "FORBIDDEN",
                    "message", "Kiosk session requires a verified classroom frontend origin."
            ));
        }
        if (sourceOrigin != null && !sourceOrigin.isBlank() && !isAllowedOrigin(sourceOrigin)) {
            log.warn("Rejected kiosk session request from disallowed origin: {}", sourceOrigin);
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "status", "FORBIDDEN",
                    "message", "Origin not permitted for classroom kiosk session."
            ));
        }

        // Optional env pairing secret check (JARVIS_KIOSK_PAIRING_KEY)
        if (configuredPairingKey != null && !configuredPairingKey.isBlank()) {
            String suppliedKey = pairingHeader;
            if ((suppliedKey == null || suppliedKey.isBlank()) && body != null && body.get("pairingKey") != null) {
                suppliedKey = String.valueOf(body.get("pairingKey"));
            }
            if (suppliedKey == null || !constantTimeEquals(configuredPairingKey.trim(), suppliedKey.trim())) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                        "status", "PAIRING_REQUIRED",
                        "message", "Valid kiosk pairing key is required to obtain a classroom kiosk session."
                ));
            }
        }

        String remoteKey = "kiosk_session_" + (request.getRemoteAddr() != null ? request.getRemoteAddr() : "unknown");
        if (!rateLimiterService.tryAcquire(remoteKey)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(Map.of(
                    "status", "RATE_LIMITED",
                    "message", "Too many kiosk session requests. Please try again shortly."
            ));
        }

        Long requestedCid = parseLong(body != null ? body.get("classroomId") : null);
        Classroom classroom = resolveClassroom(requestedCid);
        Long classroomId = classroom != null ? classroom.getId() : (requestedCid != null ? requestedCid : 1L);

        List<String> allowedTargets = List.copyOf(KioskPrincipal.SUPPORTED_KIOSK_TARGETS);
        String token = jwtService.generateKioskToken(classroomId, clientId, allowedTargets);

        log.info("Issued restricted JARVIS Kiosk token for classroomId={} clientId={} origin={}",
                classroomId, clientId, sourceOrigin != null ? sourceOrigin : "direct");

        return ResponseEntity.ok(Map.of(
                "status", "ACTIVE",
                "kioskToken", token,
                "role", "KIOSK",
                "classroomId", classroomId,
                "expiresInSeconds", kioskTtlSeconds,
                "allowedTargets", allowedTargets
        ));
    }

    private Classroom resolveClassroom(Long classroomId) {
        if (classroomId != null) {
            return classroomRepository.findById(classroomId).orElse(null);
        }
        List<Classroom> active = classroomRepository.findByActiveTrue();
        if (!active.isEmpty()) return active.get(0);
        List<Classroom> all = classroomRepository.findAll();
        return all.isEmpty() ? null : all.get(0);
    }

    private boolean isAllowedOrigin(String origin) {
        if (allowedOriginsCsv == null || allowedOriginsCsv.isBlank()) {
            return true;
        }
        String normOrigin = origin.trim().toLowerCase(Locale.ROOT);
        if (normOrigin.startsWith("http://localhost:") || normOrigin.equals("http://localhost")
                || normOrigin.startsWith("http://127.0.0.1:") || normOrigin.equals("http://127.0.0.1")) {
            return true;
        }
        for (String pattern : allowedOriginsCsv.split(",")) {
            String p = pattern.trim().toLowerCase(Locale.ROOT);
            if (p.isEmpty()) continue;
            if (p.equals("*")) return true;
            String regex = "^" + p.replace(".", "\\.").replace("*", "[^/]+") + "$";
            if (normOrigin.matches(regex)) {
                return true;
            }
        }
        return false;
    }

    private String extractOriginFromReferer(String referer) {
        if (referer == null || referer.isBlank()) return null;
        try {
            java.net.URI uri = java.net.URI.create(referer.trim());
            if (uri.getScheme() == null || uri.getHost() == null) return null;
            return uri.getPort() > 0
                    ? uri.getScheme() + "://" + uri.getHost() + ":" + uri.getPort()
                    : uri.getScheme() + "://" + uri.getHost();
        } catch (Exception e) {
            return null;
        }
    }

    private boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8)
        );
    }

    private Long parseLong(Object obj) {
        if (obj == null) return null;
        if (obj instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(String.valueOf(obj).trim());
        } catch (Exception e) {
            return null;
        }
    }
}
