package com.bankplatform.payments.transfer;

public class InsufficientFundsException extends RuntimeException {

    public InsufficientFundsException(String accountNumber) {
        super("Insufficient funds on account: " + accountNumber);
    }
}
