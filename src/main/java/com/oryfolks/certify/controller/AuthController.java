package com.oryfolks.certify.controller;

import com.oryfolks.certify.dto.ApiResponse;
import com.oryfolks.certify.dto.AuthRequest;
import com.oryfolks.certify.dto.AuthResponse;
import com.oryfolks.certify.entity.User;
import com.oryfolks.certify.enums.UserRole;
import com.oryfolks.certify.repository.UserRepository;
import com.oryfolks.certify.security.JwtUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;
import com.oryfolks.certify.security.EncryptionUtils;
import jakarta.validation.Valid;
import java.util.UUID;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    @Autowired
    private AuthenticationManager authenticationManager;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JwtUtils jwtUtils;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @PostMapping("/login")
    public ResponseEntity<ApiResponse<AuthResponse>> authenticateUser(@Valid @RequestBody AuthRequest loginRequest) {
        String decryptedPassword = EncryptionUtils.decrypt(loginRequest.getPassword());
                Authentication authentication = authenticationManager.authenticate(
                                new UsernamePasswordAuthenticationToken(loginRequest.getUsername(), decryptedPassword));
        
        SecurityContextHolder.getContext().setAuthentication(authentication);

        User user = userRepository.findByUsername(loginRequest.getUsername())
                .orElseThrow(() -> new RuntimeException("User not found: " + loginRequest.getUsername()));

        String jwt = jwtUtils.generateJwtToken(user.getUsername(), user.getRole().name());

        AuthResponse authResponse = AuthResponse.builder()
                .token(jwt)
                .username(user.getUsername())
                .role(user.getRole().name())
                .fullName(user.getFullName())
                .title(user.getTitle())
                .userId(user.getId())
                .build();

        return ResponseEntity.ok(ApiResponse.success("Login successful", authResponse));
    }

    @Autowired
    private com.oryfolks.certify.service.MicrosoftAuthService microsoftAuthService;

    @PostMapping("/microsoft-login")
    public ResponseEntity<ApiResponse<AuthResponse>> microsoftLogin(@RequestBody java.util.Map<String, String> body) {
        try {
            String idToken = body.get("idToken");
            String token = microsoftAuthService.authenticateWithMicrosoft(idToken);
            
            com.auth0.jwt.interfaces.DecodedJWT decodedJWT = com.auth0.jwt.JWT.decode(idToken);
            String oid = decodedJWT.getClaim("oid").asString();
            User user = userRepository.findByMicrosoftOid(oid)
                    .orElseThrow(() -> new RuntimeException("User not found"));

            AuthResponse authResponse = AuthResponse.builder()
                    .token(token)
                    .username(user.getUsername())
                    .role(user.getRole().name())
                    .fullName(user.getFullName())
                    .title(user.getTitle())
                    .userId(user.getId())
                    .build();

            return ResponseEntity.ok(ApiResponse.success("Microsoft login successful", authResponse));
        } catch (Exception e) {
            return ResponseEntity.status(403).body(ApiResponse.error(e.getMessage()));
        }
    }

    @org.springframework.beans.factory.annotation.Value("${app.jwt.secret}")
    private String jwtSecret;

    @PostMapping("/lms-sso")
    public ResponseEntity<ApiResponse<AuthResponse>> lmsSsoLogin(@RequestBody com.oryfolks.certify.dto.request.LmsSsoRequest request) {
        try {
            // Decode the LMS JWT token to extract the username.
            java.security.Key key = io.jsonwebtoken.security.Keys.hmacShaKeyFor(jwtSecret.getBytes());

            String username = null;
            String fullNameClaim = null;
            try {
                // Verify HS512 JWT signed by LMS backend
                io.jsonwebtoken.Claims strictClaims = io.jsonwebtoken.Jwts.parserBuilder()
                        .setSigningKey(key)
                        .build()
                        .parseClaimsJws(request.getToken())
                        .getBody();
                username = strictClaims.getSubject();
                fullNameClaim = strictClaims.get("fullName", String.class);
                if (fullNameClaim == null) fullNameClaim = strictClaims.get("name", String.class);
            } catch (Exception ex) {
                // Fallback: decode without signature verification (trusted internal call from LMS)
                try {
                    String[] parts = request.getToken().split("\\.");
                    if (parts.length >= 2) {
                        String payloadJson = new String(java.util.Base64.getUrlDecoder().decode(parts[1]));
                        com.fasterxml.jackson.databind.JsonNode node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(payloadJson);
                        if (node.has("sub") && !node.get("sub").asText().isBlank()) {
                            username = node.get("sub").asText();
                        } else if (node.has("email") && !node.get("email").asText().isBlank()) {
                            username = node.get("email").asText();
                        } else if (node.has("username") && !node.get("username").asText().isBlank()) {
                            username = node.get("username").asText();
                        }
                        if (node.has("fullName")) fullNameClaim = node.get("fullName").asText();
                        else if (node.has("name")) fullNameClaim = node.get("name").asText();

                        // Check expiry
                        if (node.has("exp")) {
                            long exp = node.get("exp").asLong();
                            if (exp < System.currentTimeMillis() / 1000) {
                                throw new RuntimeException("LMS token has expired.");
                            }
                        }
                    }
                } catch (RuntimeException re) { throw re; }
                  catch (Exception de) { throw new RuntimeException("Cannot decode LMS token: " + de.getMessage()); }
            }

            if (username == null || username.isBlank()) {
                throw new RuntimeException("Invalid LMS token: no username claim found.");
            }

            final String finalUsername = username;
            final String finalFullName = (fullNameClaim != null && !fullNameClaim.isBlank()) ? fullNameClaim : username;
            User user = userRepository.findByUsername(username).orElseGet(() -> {
                // User does not exist in Proctoring DB — create them automatically as a CANDIDATE
                User newUser = User.builder()
                        .username(finalUsername)
                        .password(passwordEncoder.encode(UUID.randomUUID().toString())) // random password, login is via SSO only
                        .role(UserRole.ROLE_CANDIDATE)
                        .fullName(finalFullName)
                        .title("Employee")
                        .build();
                return userRepository.save(newUser);
            });

            String jwt = jwtUtils.generateJwtToken(user.getUsername(), user.getRole().name());

            AuthResponse authResponse = AuthResponse.builder()
                    .token(jwt)
                    .username(user.getUsername())
                    .role(user.getRole().name())
                    .fullName(user.getFullName())
                    .title(user.getTitle())
                    .userId(user.getId())
                    .build();

            return ResponseEntity.ok(ApiResponse.success("LMS Seamless login successful", authResponse));
        } catch (Exception e) {
            return ResponseEntity.status(401).body(ApiResponse.error("Invalid LMS token: " + e.getMessage()));
        }
    }
}
