package com.matrix.search.spellcheck;

import com.matrix.search.indexer.service.LuceneIndexCommitted;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.store.Directory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Loads a model from the latest Lucene commit while searches use the last completed model. */
@Component
@RequiredArgsConstructor
@Slf4j
public class BackgroundSpellChecker {
    private final Directory directory;
    private final QuerySpellChecker checker = new QuerySpellChecker();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("spelling-model").factory());
    private volatile SpellingDictionary current;
    private boolean refreshRequested;
    private boolean scheduled;

    @EventListener({ApplicationReadyEvent.class, LuceneIndexCommitted.class})
    public synchronized void requestRefresh() {
        if (worker.isShutdown()) {
            return;
        }
        refreshRequested = true;
        if (!scheduled) {
            schedule(current == null ? 0 : 5);
        }
    }

    public String suggest(String query) throws IOException {
        return checker.suggest(query, current);
    }

    private void schedule(long delaySeconds) {
        scheduled = true;
        worker.schedule(this::refresh, delaySeconds, TimeUnit.SECONDS);
    }

    private void refresh() {
        synchronized (this) {
            refreshRequested = false;
        }
        try {
            if (!DirectoryReader.indexExists(directory)) {
                return;
            }
            try (var reader = DirectoryReader.open(directory)) {
                if (current == null || current.version() != reader.getVersion()) {
                    current = SpellingDictionary.build(reader);
                }
            }
        } catch (InterruptedIOException ex) {
            log.debug("Spelling model refresh interrupted");
        } catch (IOException | RuntimeException ex) {
            log.warn("Could not refresh the spelling model. Keeping the previous model.", ex);
        } finally {
            synchronized (this) {
                scheduled = false;
                if (refreshRequested && !worker.isShutdown()) {
                    schedule(5);
                }
            }
        }
    }

    @PreDestroy
    synchronized void close() {
        worker.shutdownNow();
    }
}
