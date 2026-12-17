package com.paymesh.api;

import java.util.UUID;

import com.paymesh.core.PaymentCommand;
import com.paymesh.core.PaymentOrchestrationService;
import com.paymesh.core.PaymentView;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/payments")
@Validated
public class PaymentController {

    private final PaymentOrchestrationService orchestration;

    public PaymentController(PaymentOrchestrationService orchestration) {
        this.orchestration = orchestration;
    }

    /**
     * 200 SUCCEEDED, 402 DECLINED, 202 PROCESSING / PENDING_RECONCILIATION, 502 FAILED (all PSPs failed
     * without charging), 409 Idempotency-Key reused with a different payload. Replays of a known key
     * return the same status code and body as the original.
     */
    @PostMapping
    public ResponseEntity<PaymentResponse> create(
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 128) String idempotencyKey,
            @RequestHeader("X-Merchant-Id") @NotBlank @Size(max = 64) String merchantId,
            @Valid @RequestBody CreatePaymentRequest body) {
        PaymentView view = orchestration.createPayment(new PaymentCommand(merchantId, idempotencyKey,
                body.amountMinor(), body.currency(), body.cardBin(), body.cardToken()));
        return ResponseEntity.status(httpStatus(view)).body(PaymentResponse.of(view));
    }

    @GetMapping("/{id}")
    public PaymentResponse get(@PathVariable UUID id) {
        return PaymentResponse.of(orchestration.getPayment(id));
    }

    static HttpStatus httpStatus(PaymentView view) {
        return switch (view.status()) {
            case SUCCEEDED -> HttpStatus.OK;
            case DECLINED -> HttpStatus.PAYMENT_REQUIRED;
            case FAILED -> HttpStatus.BAD_GATEWAY;
            case PROCESSING, PENDING_RECONCILIATION -> HttpStatus.ACCEPTED;
        };
    }
}
