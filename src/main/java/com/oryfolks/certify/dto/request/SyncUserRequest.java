package com.oryfolks.certify.dto.request;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

@Data
public class SyncUserRequest {

    @NotBlank(message = "Username is required")
    private String username;

    private String fullName;

    private String title;

    private String role; // EMPLOYEE, ADMIN, etc.

    private String microsoftOid;

    private String microsoftEmail;

}
