package com.mauriciotaguchi.smartbudget.infrastructure.web;

import com.mauriciotaguchi.smartbudget.infrastructure.ai.AssistantTextResult;
import com.mauriciotaguchi.smartbudget.infrastructure.ai.AssistantVoiceResult;
import com.mauriciotaguchi.smartbudget.infrastructure.ai.FinancialAssistant;
import com.mauriciotaguchi.smartbudget.infrastructure.ai.VoicePreview;
import com.mauriciotaguchi.smartbudget.infrastructure.idempotency.FinancialIdempotency;
import com.mauriciotaguchi.smartbudget.infrastructure.idempotency.FinancialIdempotency.Operation;
import com.mauriciotaguchi.smartbudget.infrastructure.security.AuthenticatedPrincipal;
import com.mauriciotaguchi.smartbudget.infrastructure.web.dto.TextCommandRequest;
import jakarta.validation.Valid;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

@RestController
@RequestMapping("/api/assistant")
public class AssistantController {

    private final FinancialAssistant assistant;
    private final FinancialIdempotency idempotency;

    public AssistantController(FinancialAssistant assistant, FinancialIdempotency idempotency) {
        this.assistant = assistant;
        this.idempotency = idempotency;
    }

    @PostMapping("/text")
    public AssistantTextResult text(
            @AuthenticationPrincipal AuthenticatedPrincipal principal,
            @RequestHeader(value = FinancialIdempotency.HEADER, required = false) String key,
            @Valid @RequestBody TextCommandRequest request
    ) {
        var write = idempotency.bind(principal.id(), Operation.ASSISTANT_TEXT, key, request.message());
        return assistant.processText(principal.id(), request.message(), write);
    }

    @PostMapping(
            value = "/voice",
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE,
            produces = "audio/mpeg"
    )
    public ResponseEntity<byte[]> voice(
            @AuthenticationPrincipal AuthenticatedPrincipal principal,
            @RequestHeader(value = FinancialIdempotency.HEADER, required = false) String key,
            @RequestPart("audio") MultipartFile audio
    ) throws IOException {
        AssistantVoiceResult result = processAudio(principal, key, audio, true);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("audio/mpeg"));
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename("resposta.mp3", StandardCharsets.UTF_8)
                .build());
        headers.add("X-Assistant-Mode", result.mode());
        headers.add("X-Assistant-Read-Only", "true");
        headers.setCacheControl("no-store");

        return ResponseEntity.ok()
                .headers(headers)
                .body(result.audio());
    }

    @PostMapping(value = "/voice/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<VoicePreview> voicePreview(
            @AuthenticationPrincipal AuthenticatedPrincipal principal,
            @RequestHeader(value = FinancialIdempotency.HEADER, required = false) String key,
            @RequestPart("audio") MultipartFile audio
    ) throws IOException {
        AssistantVoiceResult result = processAudio(principal, key, audio, false);
        return ResponseEntity.ok()
                .header("X-Assistant-Read-Only", "true")
                .header("X-Assistant-Mode", result.mode())
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(result.preview());
    }

    private AssistantVoiceResult processAudio(AuthenticatedPrincipal principal, String key,
                                              MultipartFile audio, boolean synthesize) throws IOException {
        if (audio.isEmpty()) {
            throw new IllegalArgumentException("O arquivo de áudio está vazio.");
        }

        String filename = neutralFilename(audio.getOriginalFilename());
        byte[] content = audio.getBytes();

        Resource resource = new ByteArrayResource(content) {
            @Override
            public String getFilename() {
                return filename;
            }
        };

        var receipt = idempotency.voice(principal.id(), key, content);
        return assistant.processVoice(principal.id(), resource, receipt, synthesize);
    }

    private static String neutralFilename(String original) {
        if (original == null || original.isBlank()) return "audio.mp3";
        String extension = original.substring(original.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        if (!Set.of("mp3", "mp4", "mpeg", "mpga", "wav", "m4a", "webm", "ogg", "flac").contains(extension)) {
            throw new IllegalArgumentException("Formato de áudio não suportado.");
        }
        return "audio." + extension;
    }
}
