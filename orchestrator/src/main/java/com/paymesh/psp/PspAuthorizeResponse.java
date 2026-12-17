package com.paymesh.psp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** Wire format of PSP authorize and status-inquiry responses. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PspAuthorizeResponse(String pspId, String pspAttemptKey, String pspTransactionId, String status,
                                   String declineType, String declineCode) {
}
