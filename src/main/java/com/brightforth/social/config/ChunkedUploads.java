package com.brightforth.social.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.util.unit.DataSize;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.support.StandardMultipartHttpServletRequest;

/**
 * Large files arrive in pieces, because proxies such as Cloudflare refuse a request over 100 MB. The app sends each piece to
 * PUT /api/v1/chunks/{id}/{index}, then makes its usual upload request without the files and names the pieces in the
 * X-Chunked-Files header. The files are put together here, so the endpoints receive them as normal uploads.
 *
 * It runs after the security filters, so only signed-in people reach it and each person sees only their own pieces.
 */
@Component
public class ChunkedUploads extends OncePerRequestFilter {

    private static final Pattern PIECE = Pattern.compile("/api/v1/chunks/([0-9a-f]{32})/(\\d{1,3})");
    private static final Pattern ID = Pattern.compile("[0-9a-f]{32}");
    private static final long LARGEST_PIECE = 16L * 1024 * 1024;
    private static final int MOST_PIECES = 128;
    private static final int MOST_FILES = 60;
    private static final long WAITING_PER_PERSON = 1024L * 1024 * 1024;
    private static final Duration KEPT = Duration.ofHours(2);

    private final Path root = Path.of(System.getProperty("java.io.tmpdir"), "brightforth-social-chunks");
    private final long largestFile;
    private final long largestRequest;

    public ChunkedUploads(@Value("${spring.servlet.multipart.max-file-size:1MB}") DataSize largestFile,
                          @Value("${spring.servlet.multipart.max-request-size:10MB}") DataSize largestRequest) {
        this.largestFile = largestFile.toBytes();
        this.largestRequest = largestRequest.toBytes();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Matcher piece = PIECE.matcher(request.getRequestURI().substring(request.getContextPath().length()));
        boolean isPiece = "PUT".equals(request.getMethod()) && piece.matches();
        String header = request.getHeader("X-Chunked-Files");
        if (!isPiece && header == null) {
            chain.doFilter(request, response);
            return;
        }
        if (request.getUserPrincipal() == null) {
            refuse(response, 401, "Sign in first");
            return;
        }
        Path mine = root.resolve(UUID.nameUUIDFromBytes(
                request.getUserPrincipal().getName().getBytes(StandardCharsets.UTF_8)).toString());
        if (isPiece) {
            keep(request, response, mine, piece.group(1), Integer.parseInt(piece.group(2)));
            return;
        }
        List<Path> used = new ArrayList<>();
        try {
            MultiValueMap<String, MultipartFile> files = new LinkedMultiValueMap<>();
            long total = 0;
            String[] entries = header.split(",");
            if (entries.length > MOST_FILES) {
                refuse(response, 413, "Too many files at once");
                return;
            }
            // Each entry is field:id:pieces:name:type, with the text parts URL encoded.
            for (String entry : entries) {
                String[] part = entry.split(":", -1);
                if (part.length != 5 || !ID.matcher(part[1]).matches() || !part[2].matches("\\d{1,3}")) {
                    refuse(response, 400, "That upload was not understood");
                    return;
                }
                Path dir = mine.resolve(part[1]);
                used.add(dir);
                int count = Integer.parseInt(part[2]);
                Path whole = dir.resolve("whole");
                Files.createDirectories(dir);
                long size = 0;
                try (OutputStream out = Files.newOutputStream(whole)) {
                    for (int i = 0; i < count; i++) {
                        Path bit = dir.resolve(Integer.toString(i));
                        if (!Files.isRegularFile(bit)) {
                            refuse(response, 400, "Part of the file did not arrive. Try again");
                            return;
                        }
                        size += Files.copy(bit, out);
                        Files.delete(bit);
                        if (size > largestFile) break;
                    }
                }
                total += size;
                if (size > largestFile || total > largestRequest) {
                    refuse(response, 413, "That file is too large");
                    return;
                }
                String field = decode(part[0]);
                files.add(field, new Joined(field, decode(part[3]), part[4].isEmpty() ? null : decode(part[4]), whole));
            }
            chain.doFilter(new WithFiles(request, files), response);
        } finally {
            used.forEach(ChunkedUploads::remove);
        }
    }

    private void keep(HttpServletRequest request, HttpServletResponse response, Path mine, String id, int index)
            throws IOException {
        sweep();
        if (index >= MOST_PIECES || waiting(mine) > WAITING_PER_PERSON) {
            refuse(response, 413, "Too much is waiting to upload");
            return;
        }
        Path dir = mine.resolve(id);
        Files.createDirectories(dir);
        Path bit = dir.resolve(Integer.toString(index));
        long size = 0;
        byte[] buffer = new byte[64 * 1024];
        try (InputStream in = request.getInputStream(); OutputStream out = Files.newOutputStream(bit)) {
            for (int n; (n = in.read(buffer)) > 0 && size <= LARGEST_PIECE; ) {
                out.write(buffer, 0, n);
                size += n;
            }
        }
        if (size > LARGEST_PIECE) {
            Files.deleteIfExists(bit);
            refuse(response, 413, "That piece is too large");
            return;
        }
        response.setStatus(204);
    }

    private static String decode(String text) {
        return URLDecoder.decode(text, StandardCharsets.UTF_8);
    }

    private static void refuse(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getWriter().write("{\"message\":\"" + message + "\"}");
    }

    private static long waiting(Path mine) throws IOException {
        if (!Files.isDirectory(mine)) return 0;
        try (Stream<Path> all = Files.walk(mine)) {
            return all.map(Path::toFile).filter(File::isFile).mapToLong(File::length).sum();
        }
    }

    /** Removes pieces of uploads that were never finished. */
    private void sweep() throws IOException {
        if (!Files.isDirectory(root)) return;
        Instant old = Instant.now().minus(KEPT);
        try (Stream<Path> people = Files.list(root)) {
            for (Path person : people.toList()) {
                try (Stream<Path> uploads = Files.list(person)) {
                    uploads.filter(u -> Instant.ofEpochMilli(u.toFile().lastModified()).isBefore(old))
                            .toList().forEach(ChunkedUploads::remove);
                }
            }
        }
    }

    private static void remove(Path dir) {
        if (!Files.exists(dir)) return;
        try (Stream<Path> all = Files.walk(dir)) {
            all.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
        } catch (IOException e) {
            // Left for the next sweep.
        }
    }

    /** The request as it was, with the put together files added to it. */
    private static final class WithFiles extends StandardMultipartHttpServletRequest {
        WithFiles(HttpServletRequest request, MultiValueMap<String, MultipartFile> added) {
            super(request);
            MultiValueMap<String, MultipartFile> all = new LinkedMultiValueMap<>(getMultiFileMap());
            added.forEach(all::addAll);
            setMultipartFiles(all);
        }
    }

    private record Joined(String field, String fileName, String type, Path path) implements MultipartFile {
        @Override
        public String getName() {
            return field;
        }

        @Override
        public String getOriginalFilename() {
            return fileName;
        }

        @Override
        public String getContentType() {
            return type;
        }

        @Override
        public boolean isEmpty() {
            return getSize() == 0;
        }

        @Override
        public long getSize() {
            return path.toFile().length();
        }

        @Override
        public byte[] getBytes() throws IOException {
            return Files.readAllBytes(path);
        }

        @Override
        public InputStream getInputStream() throws IOException {
            return Files.newInputStream(path);
        }

        @Override
        public void transferTo(File destination) throws IOException {
            Files.copy(path, destination.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
