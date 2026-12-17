package com.paymesh.persistence;

import java.util.Optional;
import java.util.UUID;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentRepository extends JpaRepository<Payment, UUID> {

    Optional<Payment> findByMerchantIdAndMerchantIdempotencyKey(String merchantId, String merchantIdempotencyKey);

    /**
     * Row lock on the parent payment. Every transaction that changes a payment or any of its attempts
     * takes this lock first (lock order: payment, then attempt), which serializes the request thread,
     * webhooks, reconciler ticks and refund completion for one payment without deadlocks.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM Payment p WHERE p.id = :id")
    Optional<Payment> lockById(@Param("id") UUID id);

    /**
     * Race-free idempotent create. If a concurrent request holds an uncommitted row for the same
     * (merchant_id, merchant_idempotency_key), PostgreSQL blocks this statement until that transaction
     * finishes, then does nothing. Returns 1 if this call created the row, 0 if it already existed.
     */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            INSERT INTO payments (id, merchant_id, merchant_idempotency_key, amount_minor, currency, card_bin,
                                  card_token, status, routing_strategy)
            VALUES (:id, :merchantId, :idempotencyKey, :amountMinor, :currency, :cardBin, :cardToken,
                    :status, :routingStrategy)
            ON CONFLICT (merchant_id, merchant_idempotency_key) DO NOTHING
            """, nativeQuery = true)
    int insertIfAbsent(@Param("id") UUID id,
                       @Param("merchantId") String merchantId,
                       @Param("idempotencyKey") String idempotencyKey,
                       @Param("amountMinor") long amountMinor,
                       @Param("currency") String currency,
                       @Param("cardBin") String cardBin,
                       @Param("cardToken") String cardToken,
                       @Param("status") String status,
                       @Param("routingStrategy") String routingStrategy);
}
