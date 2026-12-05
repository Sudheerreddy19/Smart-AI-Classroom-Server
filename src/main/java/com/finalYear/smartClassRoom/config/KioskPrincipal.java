package com.finalYear.smartClassRoom.config;

import lombok.Getter;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Restricted non-DB principal representing an authorized JARVIS classroom kiosk session.
 * Grants ONLY ROLE_KIOSK and binds permitted operations to explicit classroom/target allowlists.
 */
@Getter
public class KioskPrincipal implements UserDetails {

    public static final Set<String> SUPPORTED_KIOSK_TARGETS = Set.of("LIGHT", "FAN", "ALL");

    private final Long classroomId;
    private final String clientId;
    private final Set<String> allowedTargets;
    private final List<GrantedAuthority> authorities = List.of(new SimpleGrantedAuthority("ROLE_KIOSK"));

    public KioskPrincipal(Long classroomId, String clientId, Collection<String> allowedTargets) {
        this.classroomId = classroomId != null ? classroomId : 1L;
        this.clientId = (clientId != null && !clientId.isBlank()) ? clientId : "classroom-kiosk";
        if (allowedTargets == null || allowedTargets.isEmpty()) {
            this.allowedTargets = SUPPORTED_KIOSK_TARGETS;
        } else {
            this.allowedTargets = Collections.unmodifiableSet(
                    allowedTargets.stream()
                            .filter(t -> t != null && SUPPORTED_KIOSK_TARGETS.contains(t.trim().toUpperCase()))
                            .map(t -> t.trim().toUpperCase())
                            .collect(java.util.stream.Collectors.toSet())
            );
        }
    }

    public boolean isTargetAllowed(String target) {
        if (target == null) return false;
        String norm = target.trim().toUpperCase();
        if ("LIGHTS".equals(norm)) norm = "LIGHT";
        if ("FANS".equals(norm)) norm = "FAN";
        return allowedTargets.contains(norm);
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return authorities;
    }

    @Override
    public String getPassword() {
        return "";
    }

    @Override
    public String getUsername() {
        return "kiosk:" + classroomId + ":" + clientId;
    }

    @Override
    public boolean isAccountNonExpired() {
        return true;
    }

    @Override
    public boolean isAccountNonLocked() {
        return true;
    }

    @Override
    public boolean isCredentialsNonExpired() {
        return true;
    }

    @Override
    public boolean isEnabled() {
        return true;
    }
}
