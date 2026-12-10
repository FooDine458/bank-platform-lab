package com.bankplatform.payments;

import com.bankplatform.payments.account.AccountNotFoundException;
import com.bankplatform.payments.transfer.DuplicateReferenceException;
import com.bankplatform.payments.transfer.InsufficientFundsException;
import com.bankplatform.payments.transfer.TransferValidationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class ApiExceptionHandler {

    // why: an unknown account is a client mistake, not a server fault. Without
    // this handler Spring has nothing to map the exception to and returns 500
    // Internal Server Error for what the API contract calls a not-found case.
    @ExceptionHandler(AccountNotFoundException.class)
    public ResponseEntity<String> handleAccountNotFound(AccountNotFoundException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ex.getMessage());
    }

    // why: validation failures (missing fields, non-positive amount, same
    // source and destination) are bad input. TransferValidationException extends
    // RuntimeException and had no handler, so every one of them surfaced as a
    // 500 — the server claiming it was broken when the request was.
    @ExceptionHandler(TransferValidationException.class)
    public ResponseEntity<String> handleTransferValidation(TransferValidationException ex) {
        return ResponseEntity.badRequest().body(ex.getMessage());
    }

    // why: 409, not 400 — the request was well formed but conflicts with the
    // account's current state. The same status covers a reused reference, so a
    // caller can tell "you sent nonsense" (400) apart from "we said no because
    // of data you do not control" (409).
    @ExceptionHandler(InsufficientFundsException.class)
    public ResponseEntity<String> handleInsufficientFunds(InsufficientFundsException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ex.getMessage());
    }

    @ExceptionHandler(DuplicateReferenceException.class)
    public ResponseEntity<String> handleDuplicateReference(DuplicateReferenceException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ex.getMessage());
    }

    // why: backstop for the race the explicit duplicate check cannot close —
    // two requests carrying the same reference at the same moment both pass
    // existsById, and the database's PRIMARY KEY rejects the second insert.
    // Mapping it to 409 keeps that from becoming a 500, and the transaction has
    // already rolled back, so no money moved.
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<String> handleIntegrityViolation(DataIntegrityViolationException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body("Transfer could not be recorded: " + ex.getMostSpecificCause().getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<String> handleIllegalArgument(IllegalArgumentException ex) {
        return ResponseEntity.badRequest().body(ex.getMessage());
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<String> handleIllegalState(IllegalStateException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ex.getMessage());
    }
}
