package dev.saseq.services;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.stream.Stream;

/**
 * Short-lived storage for files an agent uploads to the bot so it can attach them to a message.
 *
 * A person in Discord attaches a file from their computer. An agent's file lives in its own
 * workspace, and pushing the bytes through a tool call would cost tokens for every byte. Instead
 * the agent sends the file to the bot over plain HTTP ({@code PUT /files/<name>}, see
 * {@link dev.saseq.configs.UploadController}) and gets back a short reference,
 * {@code upload:<id>}, to use anywhere {@code attachmentUrls} is accepted. Files are kept for
 * {@code UPLOAD_TTL_MINUTES} (default 120) and then deleted.
 */
@Component
public class UploadStore {

    public static final String PREFIX = "upload:";
    public static final long MAX_BYTES = 8L * 1024 * 1024;
    private static final int MAX_FILES_KEPT = 300;

    /** A stored upload: the name it was given and its bytes. */
    public record Stored(String name, byte[] data) {}

    private final Path dir;
    private final long ttlMillis;
    private final SecureRandom random = new SecureRandom();

    public UploadStore(@Value("${UPLOAD_DIR:}") String uploadDir,
                       @Value("${INBOX_FILE:}") String inboxFilePath,
                       @Value("${UPLOAD_TTL_MINUTES:120}") String ttlMinutes) {
        Path d;
        if (uploadDir != null && !uploadDir.isBlank()) {
            d = Path.of(uploadDir.trim());
        } else if (inboxFilePath != null && !inboxFilePath.isBlank()) {
            d = Path.of(inboxFilePath.trim()).resolveSibling("uploads");
        } else {
            d = Path.of(System.getProperty("java.io.tmpdir"), "discord-mcp-uploads");
        }
        this.dir = d;
        long minutes = 120;
        try {
            minutes = Math.max(1, Long.parseLong(ttlMinutes.trim()));
        } catch (Exception ex) {
            minutes = 120;
        }
        this.ttlMillis = minutes * 60_000;
    }

    public long ttlMinutes() {
        return ttlMillis / 60_000;
    }

    /** Saves the bytes and returns the reference to pass in attachmentUrls. */
    public synchronized String save(String name, byte[] data) {
        if (data == null || data.length == 0) {
            throw new IllegalArgumentException("The upload is empty");
        }
        if (data.length > MAX_BYTES) {
            throw new IllegalArgumentException("The upload is " + (data.length / 1024 / 1024) + " MB; the limit is 8 MB");
        }
        String safe = (name == null ? "" : name).replaceAll("[^A-Za-z0-9._-]", "_");
        if (safe.isBlank() || safe.startsWith(".")) {
            safe = "file" + safe;
        }
        if (safe.length() > 100) {
            safe = safe.substring(safe.length() - 100);
        }
        byte[] idBytes = new byte[8];
        random.nextBytes(idBytes);
        StringBuilder id = new StringBuilder();
        for (byte b : idBytes) {
            id.append(String.format("%02x", b));
        }
        try {
            Files.createDirectories(dir);
            cleanup();
            Files.write(dir.resolve(id + "__" + safe), data);
        } catch (java.io.IOException ex) {
            throw new IllegalStateException("Could not store the upload: " + ex.getMessage());
        }
        return PREFIX + id;
    }

    /** The upload behind a reference such as {@code upload:1a2b3c4d5e6f7081}. */
    public synchronized Stored get(String reference) {
        String id = reference == null ? "" : reference.trim();
        if (id.startsWith(PREFIX)) {
            id = id.substring(PREFIX.length());
        }
        if (!id.matches("[0-9a-f]{16}")) {
            throw new IllegalArgumentException("Not an upload reference: " + reference);
        }
        try {
            cleanup();
            if (Files.isDirectory(dir)) {
                try (Stream<Path> files = Files.list(dir)) {
                    for (Path p : files.toList()) {
                        String fileName = p.getFileName().toString();
                        if (fileName.startsWith(id + "__")) {
                            return new Stored(fileName.substring(id.length() + 2), Files.readAllBytes(p));
                        }
                    }
                }
            }
        } catch (java.io.IOException ex) {
            throw new IllegalStateException("Could not read the upload: " + ex.getMessage());
        }
        throw new IllegalArgumentException("Upload " + reference + " was not found. Uploads are kept for "
                + ttlMinutes() + " minutes; upload the file again.");
    }

    /** Deletes uploads past their time, and the oldest ones if far too many pile up. */
    private void cleanup() throws java.io.IOException {
        if (!Files.isDirectory(dir)) {
            return;
        }
        long cutoff = System.currentTimeMillis() - ttlMillis;
        java.util.List<Path> kept = new java.util.ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path p : files.toList()) {
                if (Files.getLastModifiedTime(p).toMillis() < cutoff) {
                    Files.deleteIfExists(p);
                } else {
                    kept.add(p);
                }
            }
        }
        if (kept.size() > MAX_FILES_KEPT) {
            kept.sort((a, b) -> {
                try {
                    return Files.getLastModifiedTime(a).compareTo(Files.getLastModifiedTime(b));
                } catch (java.io.IOException ex) {
                    return 0;
                }
            });
            for (int i = 0; i < kept.size() - MAX_FILES_KEPT; i++) {
                Files.deleteIfExists(kept.get(i));
            }
        }
    }
}
