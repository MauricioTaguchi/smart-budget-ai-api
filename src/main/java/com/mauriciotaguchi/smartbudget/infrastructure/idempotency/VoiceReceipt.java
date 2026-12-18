package com.mauriciotaguchi.smartbudget.infrastructure.idempotency;

/** A voice request can only check for a previous operation, never perform one. */
@FunctionalInterface
public interface VoiceReceipt {
    boolean alreadyProcessed();
}
