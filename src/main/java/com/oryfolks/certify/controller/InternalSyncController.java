package com.oryfolks.certify.controller;

import com.oryfolks.certify.dto.request.SyncUserRequest;
import com.oryfolks.certify.entity.User;
import com.oryfolks.certify.enums.UserRole;
import com.oryfolks.certify.repository.UserRepository;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Optional;
import java.util.UUID;

@CrossOrigin(originPatterns = "*", allowedHeaders = "*", allowCredentials = "true")
@RestController
@RequestMapping("/api/internal/sync")
public class InternalSyncController {

    @Value("${app.internal.sync-api-key:SuperSecretInternalSyncKey2026!}")
    private String syncApiKey;

    @Autowired
    private UserRepository userRepository;

    @PostMapping("/employee")
    public ResponseEntity<?> syncEmployee(
            @RequestHeader(value = "X-Internal-Sync-Key", required = false) String apiKey,
            @RequestBody @Valid SyncUserRequest request) {
            
        if (apiKey == null || !apiKey.equals(syncApiKey)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Invalid or missing internal sync key.");
        }

        try {
            Optional<User> existingUser = userRepository.findByUsername(request.getUsername());
            User user;

            if (existingUser.isPresent()) {
                user = existingUser.get();
                // Update fields
                if (request.getFullName() != null) user.setFullName(request.getFullName());
                if (request.getTitle() != null) user.setTitle(request.getTitle());
                if (request.getMicrosoftOid() != null) user.setMicrosoftOid(request.getMicrosoftOid());
                if (request.getMicrosoftEmail() != null) user.setMicrosoftEmail(request.getMicrosoftEmail());
                if (request.getRole() != null) {
                    try {
                        user.setRole(UserRole.valueOf("ROLE_" + request.getRole().toUpperCase()));
                    } catch (Exception e) {
                        // ignore if invalid enum, or map properly
                        user.setRole(UserRole.ROLE_CANDIDATE); 
                    }
                }
            } else {
                user = new User();
                user.setUsername(request.getUsername());
                // Dummy password, since they log in via SSO or their actual password is in LMS
                user.setPassword(UUID.randomUUID().toString()); 
                user.setFullName(request.getFullName() != null ? request.getFullName() : "Unknown");
                user.setTitle(request.getTitle());
                user.setMicrosoftOid(request.getMicrosoftOid());
                user.setMicrosoftEmail(request.getMicrosoftEmail());
                try {
                    user.setRole(UserRole.valueOf("ROLE_" + request.getRole().toUpperCase()));
                } catch (Exception e) {
                    user.setRole(UserRole.ROLE_CANDIDATE);
                }
            }

            userRepository.save(user);
            return ResponseEntity.ok("User synchronized successfully.");

        } catch (Exception e) {
            e.printStackTrace();
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body("Sync failed: " + e.getMessage());
        }
    }
}
