package com.paymesh.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record CreatePaymentRequest(
        @NotNull @Positive Long amountMinor,
        @NotBlank @Pattern(regexp = "[A-Z]{3}", message = "must be an ISO-4217 code") String currency,
        @NotBlank @Pattern(regexp = "\\d{6}", message = "must be 6 digits") String cardBin,
        @NotBlank @Size(max = 128) String cardToken) {
}
