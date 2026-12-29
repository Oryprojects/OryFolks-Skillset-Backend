package com.oryfolks.certify.util;

import com.oryfolks.certify.entity.User;
import com.oryfolks.certify.enums.UserRole;
import com.oryfolks.certify.repository.UserRepository;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.security.Principal;
import java.util.Optional;

@Component
public class AdminUserHelper {

    private final UserRepository userRepository;

    public AdminUserHelper(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    public String resolveAdminName(Principal principal) {
        if (principal != null && principal.getName() != null && !principal.getName().isBlank()) {
            String pName = principal.getName();
            if (!"anonymousUser".equalsIgnoreCase(pName) && !"admin".equalsIgnoreCase(pName) && !"Admin User".equalsIgnoreCase(pName) && !"aarav".equalsIgnoreCase(pName)) {
                Optional<User> u = userRepository.findByUsername(pName);
                if (u.isPresent() && u.get().getFullName() != null && !u.get().getFullName().isBlank() && !"Aarav Mehta".equalsIgnoreCase(u.get().getFullName())) {
                    return u.get().getFullName();
                }
                return pName;
            }
        }
        try {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.getName() != null && !auth.getName().isBlank()) {
                String aName = auth.getName();
                if (!"anonymousUser".equalsIgnoreCase(aName) && !"admin".equalsIgnoreCase(aName) && !"Admin User".equalsIgnoreCase(aName) && !"aarav".equalsIgnoreCase(aName)) {
                    Optional<User> u = userRepository.findByUsername(aName);
                    if (u.isPresent() && u.get().getFullName() != null && !u.get().getFullName().isBlank() && !"Aarav Mehta".equalsIgnoreCase(u.get().getFullName())) {
                        return u.get().getFullName();
                    }
                    return aName;
                }
            }
        } catch (Exception ignored) {}

        // Fallback: search for active admin user in the system
        Optional<User> activeAdmin = userRepository.findAll().stream()
                .filter(u -> u.getRole() == UserRole.ROLE_ADMIN && !"aarav".equalsIgnoreCase(u.getUsername()))
                .findFirst();
        if (activeAdmin.isPresent()) {
            User u = activeAdmin.get();
            return (u.getFullName() != null && !u.getFullName().isBlank() && !"Aarav Mehta".equalsIgnoreCase(u.getFullName())) ? u.getFullName() : u.getUsername();
        }

        if (principal != null && principal.getName() != null && !principal.getName().isBlank()) {
            return principal.getName();
        }

        return "Admin";
    }
}

