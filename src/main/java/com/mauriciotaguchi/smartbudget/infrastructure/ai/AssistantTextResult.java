package com.mauriciotaguchi.smartbudget.infrastructure.ai;

public record AssistantTextResult(
        String transcript,
        String answer,
        String mode
) {
    @Override public String toString() { return "AssistantTextResult[redacted]"; }
}
