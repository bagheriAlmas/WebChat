package io.github.bagherialmas.webchat.common;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class RateLimits {
    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();
    private final Semaphore capacity = new Semaphore(20000);

    public void check(String key, int limit, long seconds) {
        long now = System.nanoTime();
        long duration = TimeUnit.SECONDS.toNanos(seconds);
        windows.compute(key, (ignored, window) -> {
            if (window == null) {
                if (!capacity.tryAcquire()) throw limited();
                return new Window(now + duration, 1);
            }
            if (now >= window.expires()) return new Window(now + duration, 1);
            if (window.count() >= limit) throw limited();
            return new Window(window.expires(), window.count() + 1);
        });
    }

    @Scheduled(fixedDelay = 30000)
    void prune() {
        long now = System.nanoTime();
        windows.forEach((key, window) -> {
            if (now >= window.expires() && windows.remove(key, window)) capacity.release();
        });
    }

    private ApiFailure limited() { return new ApiFailure(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED"); }
    private record Window(long expires, int count) {}
}
