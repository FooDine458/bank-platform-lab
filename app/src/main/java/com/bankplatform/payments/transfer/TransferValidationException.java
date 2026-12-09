package com.bankplatform.payments.transfer;

public class TransferValidationException extends RuntimeException {

    public TransferValidationException(String message) {
        super(message);
    }
}
