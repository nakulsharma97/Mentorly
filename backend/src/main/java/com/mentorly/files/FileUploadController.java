package com.mentorly.files;

import com.mentorly.common.ApiResponse;
import com.mentorly.common.exception.UnauthorizedException;
import com.mentorly.user.User;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.UUID;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;

/**
 * REST controller exposing file upload endpoints.
 */
@RestController
@RequestMapping("/api/v1/files")
@RequiredArgsConstructor
@Slf4j
public class FileUploadController {

    private static final long MAX_FILE_SIZE = 10 * 1024 * 1024; // 10 MB
    private static final Set<String> INLINE_TYPES = Set.of(
            "image/jpeg", "image/png", "image/gif", "image/webp", "image/bmp",
            "audio/mpeg", "audio/wav", "audio/ogg", "audio/mp4", "audio/webm", "audio/flac",
            "video/mp4", "video/webm", "video/quicktime");
    private static final Set<String> ALLOWED_TYPES = java.util.stream.Stream.concat(
                    INLINE_TYPES.stream(),
                    Set.of("application/pdf", "text/plain", "text/csv", "application/json",
                            "application/msword",
                            "application/vnd.openxmlformats-officedocument.wordprocessingml.document")
                            .stream())
            .collect(java.util.stream.Collectors.toUnmodifiableSet());

    private final StoredFileService storedFileService;

    @Value("${app.files.upload-dir:uploads}")
    private String uploadDir;

    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<FileUploadResponse> uploadFile(
            @AuthenticationPrincipal User user,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "contextType", required = false) String contextType,
            @RequestParam(value = "contextId", required = false) Long contextId) {
        if (user == null) {
            throw new UnauthorizedException("Authentication required");
        }
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("File is required and must not be empty");
        }

        if (file.getSize() > MAX_FILE_SIZE) {
            throw new IllegalArgumentException("File size must not exceed 10 MB");
        }

        // Ownership validation at upload time: when the caller claims a chat
        // context (booking / direct conversation), they must actually be a
        // participant of it. Prevents planting files into conversations the
        // caller does not belong to (see StoredFileService.validateUploadContext).
        storedFileService.validateUploadContext(contextType, contextId, user);

        String originalFilename = file.getOriginalFilename() == null ? "file"
                : file.getOriginalFilename().toLowerCase(Locale.ROOT);
        String contentType;
        try {
            // Compare/store only type/subtype: the declared value may carry
            // parameters such as "; charset=utf-8", which must neither defeat the
            // allowlist nor be persisted into the response headers.
            MediaType declared = MediaType.parseMediaType(
                    file.getContentType() == null ? "application/octet-stream" : file.getContentType());
            contentType = declared.getType().toLowerCase(Locale.ROOT)
                    + "/" + declared.getSubtype().toLowerCase(Locale.ROOT);
        } catch (Exception ex) {
            throw new IllegalArgumentException("Invalid declared content type");
        }
        if (!ALLOWED_TYPES.contains(contentType)) {
            throw new IllegalArgumentException("File type not allowed");
        }
        validateMagicBytes(file, contentType);

        log.info("Uploading file: name={}, size={}, contentType={}, contextType={}, contextId={}",
                originalFilename, file.getSize(), contentType, contextType, contextId);

        String storedName = storeFile(file, originalFilename, contentType);
        // UUID filenames are preserved on disk; the metadata row links the
        // file to its owner + chat context so downloads can be authorized.
        StoredFile storedFile = storedFileService.register(
                storedName, originalFilename, contentType, file.getSize(),
                user.getId(), contextType, contextId);

        String protectedUrl = "/api/v1/files/" + storedFile.getId() + "/content";
        return new ApiResponse<>("File uploaded successfully",
                new FileUploadResponse(protectedUrl, originalFilename, file.getSize()));
    }

    /**
     * Serves an uploaded file's bytes to the authenticated caller after
     * authorization + expiry validation (see {@link StoredFileService}).
     * Images/audio/video are served inline so the browser renders them;
     * other types are offered as an attachment download.
     */
    @GetMapping("/{id}/content")
    public ResponseEntity<Resource> getFileContent(
            @AuthenticationPrincipal User user,
            @PathVariable Long id) {
        StoredFile storedFile = storedFileService.loadAuthorized(id, user);
        Path path = storedFileService.resolvePath(storedFile);
        if (!Files.exists(path)) {
            throw new com.mentorly.common.exception.ResourceNotFoundException("File not found");
        }

        MediaType mediaType = resolveMediaType(storedFile.getContentType());
        boolean inline = mediaType != null
                && INLINE_TYPES.contains(mediaType.toString());
        String disposition = inline ? "inline" : "attachment";
        // RFC 5987 encoded filename keeps non-ASCII names usable.
        String encodedName = java.net.URLEncoder.encode(storedFile.getOriginalName(),
                java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20");

        return ResponseEntity.ok()
                .contentType(mediaType != null ? mediaType : MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        disposition + "; filename*=UTF-8''" + encodedName)
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "sandbox; default-src 'none'")
                .body(new FileSystemResource(path.toFile()));
    }

    /**
     * Store the uploaded file to disk and return the UUID-based filename.
     * Allowed types: images (JPEG, PNG, GIF, WebP), documents (PDF, DOC, DOCX, TXT),
     * audio (WebM, MP3, WAV, OGG, M4A), and common web formats (JSON, CSV).
     * SVG is deliberately excluded — it can carry embedded scripts (stored XSS).
     */
    private String storeFile(MultipartFile file, String originalFilename, String contentType) {
        boolean isAllowed = isAllowedFileType(originalFilename, contentType);
        if (!isAllowed) {
            throw new IllegalArgumentException(
                    "File type not allowed. Supported types: images, documents, audio, and common web formats.");
        }

        try {
            Path uploadDirectory = Paths.get(uploadDir, "chat");
            Files.createDirectories(uploadDirectory);

            String extension = "";
            int dotIndex = originalFilename.lastIndexOf('.');
            if (dotIndex > 0 && dotIndex < originalFilename.length() - 1) {
                extension = originalFilename.substring(dotIndex);
            }
            if (extension.isEmpty()) {
                // Infer extension from content type
                extension = inferExtension(contentType);
            }

            // Defense in depth: keep only alphanumeric + a leading dot so a
            // crafted filename can never inject path separators into the path.
            String sanitized = extension.replaceAll("[^a-zA-Z0-9.]", "");
            String storedName = UUID.randomUUID() + sanitized;
            Path target = uploadDirectory.resolve(storedName);

            try (InputStream inputStream = file.getInputStream()) {
                Files.copy(inputStream, target, StandardCopyOption.REPLACE_EXISTING);
            }

            log.info("File stored at: {}", target.toAbsolutePath());
            return storedName;
        } catch (IOException ex) {
            log.error("Failed to store file: {}", originalFilename, ex);
            throw new IllegalArgumentException("Could not upload file. Storage error occurred.", ex);
        }
    }

    private boolean isAllowedFileType(String filename, String contentType) {
        String ext = filename.contains(".") ? filename.substring(filename.lastIndexOf('.')) : "";

        // Step 1: Block known dangerous extensions regardless of content-type
        if (isBlockedExtension(ext)) {
            return false;
        }

        // Step 2: Check if extension is allowed
        boolean extAllowed = isAllowedExtension(ext);

        // Step 3: Check if content-type is allowed
        boolean ctAllowed = isAllowedContentType(contentType);

        // Step 4: Both must be consistent
        // - If both are present, both must be allowed
        // - If extension is missing (no dot), rely on content-type
        // - If content-type is unknown/octet-stream, rely on extension
        if (extAllowed && ctAllowed) {
            return true;
        }
        if (extAllowed && (contentType.isEmpty() || contentType.equals("application/octet-stream"))) {
            return true;
        }
        if (ctAllowed && ext.isEmpty()) {
            return true;
        }

        log.warn("File type not allowed: ext={}, contentType={}", ext, contentType);
        return false;
    }

    private boolean isBlockedExtension(String ext) {
        return switch (ext) {
            case ".exe", ".bat", ".sh", ".msi", ".dll", ".com", ".cmd", ".vbs", ".ps1", ".scr" -> true;
            case ".zip", ".rar", ".gz", ".7z", ".tar" -> true; // archives blocked for security
            case ".jar", ".war", ".class" -> true; // executables
            default -> false;
        };
    }

    private boolean isAllowedExtension(String ext) {
        return switch (ext) {
            case ".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp" -> true;
            case ".pdf", ".doc", ".docx", ".txt", ".csv", ".json", ".xml" -> true;
            case ".mp3", ".wav", ".ogg", ".m4a", ".webm", ".flac" -> true;
            case ".mp4", ".mov", ".avi", ".mkv" -> true;
            default -> false;
        };
    }

    private boolean isAllowedContentType(String contentType) {
        return ALLOWED_TYPES.contains(contentType);
    }

    private void validateMagicBytes(MultipartFile file, String contentType) throws IllegalArgumentException {
        try (InputStream in = file.getInputStream()) {
            byte[] header = in.readNBytes(16);
            boolean image = contentType.startsWith("image/");
            if (image) {
                boolean jpg = header.length >= 3 && (header[0] & 0xff) == 0xff
                        && (header[1] & 0xff) == 0xd8 && (header[2] & 0xff) == 0xff;
                boolean png = header.length >= 8 && header[0] == (byte) 0x89 && header[1] == 'P'
                        && header[2] == 'N' && header[3] == 'G';
                boolean gif = header.length >= 6
                        && ((header[0] == 'G' && header[1] == 'I' && header[2] == 'F'));
                boolean webp = header.length >= 12 && header[0] == 'R' && header[1] == 'I'
                        && header[2] == 'F' && header[3] == 'F'
                        && header[8] == 'W' && header[9] == 'E' && header[10] == 'B' && header[11] == 'P';
                boolean bmp = header.length >= 2 && header[0] == 'B' && header[1] == 'M';
                boolean matches = switch (contentType) {
                    case "image/jpeg" -> jpg;
                    case "image/png" -> png;
                    case "image/gif" -> gif;
                    case "image/webp" -> webp;
                    case "image/bmp" -> bmp;
                    default -> false;
                };
                if (!matches) {
                    throw new IllegalArgumentException("Image content does not match declared type");
                }
            } else if ("application/pdf".equals(contentType)
                    && !(header.length >= 5 && header[0] == '%' && header[1] == 'P'
                    && header[2] == 'D' && header[3] == 'F' && header[4] == '-')) {
                throw new IllegalArgumentException("PDF content does not match declared type");
            }
        } catch (IOException ex) {
            throw new IllegalArgumentException("Could not read uploaded file", ex);
        }
    }

    private String inferExtension(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return ".bin";
        }
        return switch (contentType.toLowerCase(Locale.ROOT)) {
            case "image/jpeg" -> ".jpg";
            case "image/png" -> ".png";
            case "image/gif" -> ".gif";
            case "image/webp" -> ".webp";
            case "application/pdf" -> ".pdf";
            case "text/plain" -> ".txt";
            case "text/csv" -> ".csv";
            case "application/json" -> ".json";
            case "audio/webm" -> ".webm";
            case "audio/mpeg" -> ".mp3";
            case "audio/wav" -> ".wav";
            case "audio/ogg" -> ".ogg";
            case "audio/mp4" -> ".m4a";
            case "video/mp4" -> ".mp4";
            default -> ".bin";
        };
    }

    private MediaType resolveMediaType(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
        try {
            return MediaType.parseMediaType(contentType);
        } catch (Exception ex) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
    }

/**
 * Immutable data carrier for file upload response.
 */
    public record FileUploadResponse(String url, String originalName, long size) {
    }
}
