package com.bankplatform.payments.transfer;

public record TransferResponse(String reference, String status) {

    public static TransferResponse from(Transaction transaction) {
        return new TransferResponse(transaction.getReference(), transaction.getStatus());
    }
}
