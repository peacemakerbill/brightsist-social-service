package com.brightforth.social.controllers;

import java.io.IOException;
import java.security.Principal;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Slow video work runs here so that no request has to stay open for minutes, which proxies such as Cloudflare do not
 * allow. A request with the X-Background header is answered at once with 202 and X-Job-Id. The app then asks for the job
 * until it gets the answer the request would have given. Without the header the request waits, as before.
 */
@RestController
public class BackgroundJobs {
    private static final Logger log = LoggerFactory.getLogger(BackgroundJobs.class);
    private static final Duration KEPT = Duration.ofHours(1);
    private static final int MOST_PER_PERSON = 5;

    private record Job(String owner, CompletableFuture<ResponseEntity<?>> result, Instant made) {
    }

    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final ExecutorService workers = Executors.newFixedThreadPool(2);
    private final SecureRandom random = new SecureRandom();

    ResponseEntity<?> answer(Principal me, String background, Callable<ResponseEntity<?>> task) throws IOException {
        if (background == null) {
            try {
                return task.call();
            } catch (IOException | RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        sweep();
        byte[] raw = new byte[16];
        random.nextBytes(raw);
        String id = HexFormat.of().formatHex(raw);
        CompletableFuture<ResponseEntity<?>> result = CompletableFuture.supplyAsync(() -> {
            try {
                return task.call();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        }, workers);
        jobs.put(id, new Job(me.getName(), result, Instant.now()));
        return ResponseEntity.status(HttpStatus.ACCEPTED).header("X-Job-Id", id).build();
    }

    /** Refuses before any work is prepared when one person already has too much waiting. */
    void room(Principal me) {
        if (jobs.values().stream().filter(j -> j.owner().equals(me.getName()) && !j.result().isDone()).count() >= MOST_PER_PERSON) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Wait for your other videos to finish");
        }
    }

    @GetMapping("/api/v1/media/jobs/{id}")
    public ResponseEntity<?> job(Principal me, @PathVariable String id) {
        Job job = jobs.get(id);
        if (job == null || !job.owner().equals(me.getName())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "That job has ended. Try again");
        }
        if (!job.result().isDone()) return ResponseEntity.status(HttpStatus.ACCEPTED).build();
        jobs.remove(id);
        try {
            return job.result().join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException cause) throw cause;
            log.warn("A background job failed: {}", e.getMessage());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "That could not be processed");
        }
    }

    /** Forgets answers nobody came for. */
    private void sweep() {
        Instant old = Instant.now().minus(KEPT);
        jobs.values().removeIf(job -> {
            if (!job.result().isDone() || job.made().isAfter(old)) return false;
            if (!job.result().isCompletedExceptionally()
                    && job.result().join().getBody() instanceof InputStreamResource unread) {
                try {
                    unread.getInputStream().close();
                } catch (IOException e) {
                    log.warn("Could not close an unread result: {}", e.getMessage());
                }
            }
            return true;
        });
    }
}
