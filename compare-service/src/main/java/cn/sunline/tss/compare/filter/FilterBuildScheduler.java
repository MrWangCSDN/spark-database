package cn.sunline.tss.compare.filter;

import cn.sunline.tss.compare.api.ApiException;
import org.springframework.http.HttpStatus;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** Only the head of each run's queue is eligible for a worker and a JDBC connection. */
final class FilterBuildScheduler implements AutoCloseable {
    private final ThreadPoolExecutor workers;
    private final int limit;
    private final long capacity;
    private final Map<String, ArrayDeque<Job<?>>> byRun = new HashMap<>();
    private long outstanding;
    private boolean closed;

    FilterBuildScheduler(int maxConcurrentRuns) {
        if (maxConcurrentRuns < 1) {
            throw new IllegalArgumentException("maxConcurrentRuns must be positive");
        }
        limit = maxConcurrentRuns;
        capacity = Math.max(64L, 4L * limit);
        var sequence = new AtomicInteger();
        workers = new ThreadPoolExecutor(limit, limit, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), task -> {
            Thread thread = new Thread(task, "bd-filter-build-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        workers.allowCoreThreadTimeOut(true);
    }

    synchronized <T> CompletableFuture<T> submit(String run, Supplier<T> work) {
        // A backlog for one run must leave admission open for another run if a worker is idle.
        while (!closed && outstanding >= capacity && (byRun.containsKey(run) || byRun.size() >= limit)) {
            try {
                wait();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw unavailable();
            }
        }
        if (closed || Thread.currentThread().isInterrupted()) throw unavailable();

        var job = new Job<>(run, work);
        var queue = byRun.computeIfAbsent(run, ignored -> new ArrayDeque<>());
        queue.addLast(job);
        outstanding++;
        if (queue.size() == 1) workers.execute(job);
        return job.result;
    }

    private final class Job<T> implements Runnable {
        private final String run;
        private final Supplier<T> work;
        private final CompletableFuture<T> result = new CompletableFuture<>();

        Job(String run, Supplier<T> work) {
            this.run = run;
            this.work = work;
        }

        @Override public void run() {
            try {
                result.complete(work.get());
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            } finally {
                finished(run);
            }
        }
    }

    private synchronized void finished(String run) {
        if (closed) return;
        outstanding--;
        var queue = byRun.get(run);
        queue.removeFirst();
        if (queue.isEmpty()) {
            byRun.remove(run);
        } else {
            workers.execute(queue.getFirst());
        }
        notifyAll();
    }

    static <T> T await(CompletableFuture<T> future) {
        if (Thread.currentThread().isInterrupted()) throw unavailable();
        try {
            return future.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof RuntimeException cause) throw cause;
            if (failure.getCause() instanceof Error cause) throw cause;
            throw new IllegalStateException(failure.getCause());
        }
    }

    private static ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "FILTER_BUILD_UNAVAILABLE", "过滤请求等待中断，请用原请求标识重试");
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        for (var queue : byRun.values()) {
            for (var job : queue) job.result.completeExceptionally(unavailable());
        }
        byRun.clear();
        workers.shutdownNow();
        notifyAll();
    }
}
