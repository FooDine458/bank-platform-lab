package com.bankplatform.payments.transfer;

// why: a transfer reference is the primary key of the audit table — it is what
// makes a transfer traceable. Reusing one is a client mistake (usually a retry
// or a copied request), so it is rejected as a conflict rather than silently
// recorded twice.
public class DuplicateReferenceException extends RuntimeException {

    public DuplicateReferenceException(String reference) {
        super("Transfer reference already used: " + reference);
    }
}
