package com.bankplatform.payments.transaction;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;

@Entity
public class Transaction {

    @Id
    @Column(name = "reference")
    private String reference;

    @Column(name = "from_account")
    private String fromAccount;

    @Column(name = "to_account")
    private String toAccount;

    @Column(name = "amount")
    private java.math.BigDecimal amount;

    @Column(name = "currency")
    private String currency;

    @Column(name = "status")
    private String status;

    // why: the column is filled by the database (DEFAULT CURRENT_TIMESTAMP in
    // V1__create_tables.sql), so JPA must never include it in the INSERT — hence
    // insertable = false. It is read back only to render the history endpoint.
    @Column(name = "created_at", insertable = false, updatable = false)
    private java.time.LocalDateTime createdAt;

    public Transaction() {
    }

    public Transaction(String reference, String fromAccount, String toAccount,
                       java.math.BigDecimal amount, String currency, String status) {
        this.reference = reference;
        this.fromAccount = fromAccount;
        this.toAccount = toAccount;
        this.amount = amount;
        this.currency = currency;
        this.status = status;
    }

    public String getReference() {
        return reference;
    }

    public String getFromAccount() {
        return fromAccount;
    }

    public String getToAccount() {
        return toAccount;
    }

    public java.math.BigDecimal getAmount() {
        return amount;
    }

    public String getCurrency() {
        return currency;
    }

    public String getStatus() {
        return status;
    }

    public java.time.LocalDateTime getCreatedAt() {
        return createdAt;
    }
}
