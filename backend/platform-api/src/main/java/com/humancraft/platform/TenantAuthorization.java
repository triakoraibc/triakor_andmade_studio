package com.humancraft.platform;

import java.util.List;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

@Component
public class TenantAuthorization {
    public void requireMembership(String tenantId) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication instanceof JwtAuthenticationToken jwtAuthentication)) {
            throw new SecurityException("Authenticated tenant membership is required");
        }
        Object tenantIds = jwtAuthentication.getToken().getClaims().get("tenant_ids");
        if (!(tenantIds instanceof List<?> memberships)
                || !memberships.stream().anyMatch(tenantId::equals)) {
            throw new SecurityException("Principal is not a member of the requested tenant");
        }
    }
}
