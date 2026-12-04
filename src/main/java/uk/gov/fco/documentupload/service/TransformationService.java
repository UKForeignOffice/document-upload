package uk.gov.fco.documentupload.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import uk.gov.fco.documentupload.service.storage.FileUpload;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

@Service
@Slf4j
public class TransformationService {

    private final boolean enabled;
    private final String url;
    private final Duration timeout;
    private final HttpClient httpClient;

    public TransformationService(
            @Value("${transformation.enabled:false}") boolean enabled,
            @Value("${transformation.url:http://cdr-tool:8080/reconstruct}") String url,
            @Value("${transformation.timeout:60000}") long timeoutMs) {
        this.enabled = enabled;
        this.url = url;
        this.timeout = Duration.ofMillis(timeoutMs);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public FileUpload reconstruct(FileUpload upload) throws IOException {
        if (!enabled) {
            return upload;
        }

        byte[] inputBytes = upload.getInputStream().readAllBytes();
        String targetUrl = upload.getName() != null
                ? url + "?filename=" + URLEncoder.encode(upload.getName(), StandardCharsets.UTF_8)
                : url;

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(targetUrl))
                .timeout(timeout)
                .header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofByteArray(inputBytes))
                .build();

        HttpResponse<byte[]> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for transformation engine", e);
        }

        int status = response.statusCode();
        if (status == 200) {
            String contentType = response.headers().firstValue("Content-Type").orElse(upload.getContentType());
            String extension = extensionFor(contentType, upload.getName());
            Path tempFile = Files.createTempFile(upload.getId() + "-clean", extension);
            Files.write(tempFile, response.body());
            log.info("Transformed file {} ({} -> {} bytes, type={})",
                    upload.getName(), inputBytes.length, response.body().length, contentType);
            return new FileUpload(contentType, tempFile.toFile());
        }

        if (status == 413 || status == 415 || status == 422) {
            String detail = new String(response.body(), StandardCharsets.UTF_8);
            log.info("Transformation engine rejected file {} (status={}): {}", upload.getName(), status, detail);
            throw new TransformationRejectedException(status, detail);
        }

        throw new IOException("Transformation engine failed with HTTP " + status);
    }

    private String extensionFor(String contentType, String originalName) {
        if (contentType != null) {
            if (contentType.contains("pdf")) return ".pdf";
            if (contentType.contains("jpeg") || contentType.contains("jpg")) return ".jpg";
            if (contentType.contains("png")) return ".png";
            if (contentType.contains("gif")) return ".gif";
        }
        if (originalName != null && originalName.lastIndexOf('.') > 0) {
            return originalName.substring(originalName.lastIndexOf('.'));
        }
        return ".bin";
    }

    public static class TransformationRejectedException extends RuntimeException {
        private final int status;

        public TransformationRejectedException(int status, String message) {
            super(message);
            this.status = status;
        }

        public int getStatus() {
            return status;
        }
    }
}
