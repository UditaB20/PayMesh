package com.paymesh.psp;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Outbound PSP facade. Preserves PayMesh's exact public contract while routing each {@link PspId}
 * to its configured {@link PspAdapter} (simulator, paypal, braintree, or square).
 * Nothing in this class may run inside a database transaction: callers invoke it strictly between TX-1 and TX-2.
 */
@Component
public class PspClient {

    private static final Logger log = LoggerFactory.getLogger(PspClient.class);

    public record AuthorizePayload(long amountMinor, String currency, String cardBin, String cardToken) {
    }

    /** Outcome of an idempotent compensating refund call. */
    public record RefundResult(boolean completed, int httpStatus, String refundId, String error) {
    }

    private final Map<PspId, PspAdapter> routes = new EnumMap<>(PspId.class);

    @Autowired
    public PspClient(
            List<PspAdapter> adapters,
            PspProperties props,
            PayPalProperties paypalProps,
            BraintreeProperties braintreeProps,
            SquareProperties squareProps) {

        Map<String, PspAdapter> byType = adapters.stream()
                .collect(Collectors.toMap(PspAdapter::providerType, Function.identity()));

        for (PspId psp : PspId.values()) {
            String desired = props.providerFor(psp);
            validateProviderConfig(psp, desired, paypalProps, braintreeProps, squareProps);
            PspAdapter adapter = byType.get(desired);
            if (adapter == null) {
                throw new IllegalStateException("Unknown PSP provider '" + desired + "' for " + psp
                        + ". Available: " + byType.keySet());
            }
            routes.put(psp, adapter);
            log.info("PSP routing adapter: {} -> {}", psp, adapter.providerType());
        }
    }

    private static void validateProviderConfig(
            PspId psp,
            String desired,
            PayPalProperties paypal,
            BraintreeProperties braintree,
            SquareProperties square) {
        switch (desired) {
            case "paypal" -> {
                if (!paypal.enabled() || !paypal.hasCredentials()) {
                    throw new IllegalStateException(
                            "PSP " + psp + " is set to 'paypal', but PAYPAL_CLIENT_ID and PAYPAL_CLIENT_SECRET are missing.");
                }
            }
            case "braintree" -> {
                if (!braintree.enabled() || !braintree.hasCredentials()) {
                    throw new IllegalStateException(
                            "PSP " + psp + " is set to 'braintree', but BRAINTREE_PUBLIC_KEY and BRAINTREE_PRIVATE_KEY are missing.");
                }
            }
            case "square" -> {
                if (!square.enabled() || !square.hasCredentials()) {
                    throw new IllegalStateException(
                            "PSP " + psp + " is set to 'square', but SQUARE_ACCESS_TOKEN and SQUARE_LOCATION_ID are missing.");
                }
            }
            default -> {
                // simulator needs no extra secrets
            }
        }
    }

    /** Backwards-compatible constructor for unit tests that instantiate {@code PspClient} directly. */
    public PspClient(RestClient.Builder builder, PspProperties props) {
        SimulatorPspAdapter simulator = new SimulatorPspAdapter(builder, props);
        for (PspId psp : PspId.values()) {
            routes.put(psp, simulator);
        }
    }

    public PspCallResult authorize(PspId psp, String pspAttemptKey, AuthorizePayload payload) {
        return adapterFor(psp).authorize(psp, pspAttemptKey, payload);
    }

    public RefundResult refund(PspId psp, String idempotencyKey, String pspAttemptKey, long amountMinor) {
        return adapterFor(psp).refund(psp, idempotencyKey, pspAttemptKey, amountMinor);
    }

    public StatusInquiryResult inquire(PspId psp, String pspAttemptKey) {
        return adapterFor(psp).inquire(psp, pspAttemptKey);
    }

    private PspAdapter adapterFor(PspId psp) {
        PspAdapter adapter = routes.get(psp);
        if (adapter == null) {
            throw new IllegalArgumentException("No PspAdapter registered for " + psp);
        }
        return adapter;
    }
}
