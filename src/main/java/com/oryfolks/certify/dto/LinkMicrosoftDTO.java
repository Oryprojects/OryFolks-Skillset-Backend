package com.oryfolks.certify.dto;

import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class LinkMicrosoftDTO {
    private String userId; // Using String since V2 uses UUID
    private String microsoftOid;
    private String microsoftEmail;
}
