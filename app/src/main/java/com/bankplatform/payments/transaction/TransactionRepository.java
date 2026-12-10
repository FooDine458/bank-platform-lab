package com.bankplatform.payments.transaction;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface TransactionRepository extends JpaRepository<Transaction, String> {

    // why: the history endpoint must show both directions of an account — money
    // leaving (from_account) and money arriving (to_account) — newest first, so
    // one query with an OR instead of two lists that would have to be merged and
    // re-sorted in Java.
    @Query("""
            SELECT t FROM Transaction t
            WHERE t.fromAccount = :accountNumber OR t.toAccount = :accountNumber
            ORDER BY t.createdAt DESC, t.reference DESC""")
    List<Transaction> findHistory(@Param("accountNumber") String accountNumber);
}
