package com.mauriciotaguchi.smartbudget.infrastructure.ai;

public record AssistantVoiceResult(VoicePreview preview, byte[] audio, String mode) {
    @Override public String toString() { return "AssistantVoiceResult[redacted]"; }
}
