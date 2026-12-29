package com.matrix.search.spellcheck;

import com.matrix.search.common.LuceneFields;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field.Store;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.store.FilterDirectory;
import org.apache.lucene.store.IOContext;
import org.apache.lucene.store.IndexInput;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class BackgroundSpellCheckerTest {
    @Test
    void servesWithoutARefreshAndBuildsFromStoredLeadsWithLegacyFallback() throws IOException {
        try (var directory = new ByteBuffersDirectory(); var analyzer = new StandardAnalyzer()) {
            try (var writer = new IndexWriter(directory, new IndexWriterConfig(analyzer))) {
                var current = new Document();
                current.add(new TextField(LuceneFields.CONTENT, "tuition ignore this", Store.YES));
                current.add(new StoredField(LuceneFields.CONTENT_LEAD, "học phí"));
                writer.addDocument(current);

                var legacy = new Document();
                legacy.add(new TextField(LuceneFields.CONTENT, "tuyển sinh", Store.YES));
                writer.addDocument(legacy);
                writer.commit();
            }

            try (var reader = DirectoryReader.open(directory)) {
                var context = ContextModel.build(reader);
                assertThat(context.evidence(List.of("học", "phí"), 0, "học", false).pairs()).isOne();
                assertThat(context.evidence(List.of("tuyển", "sinh"), 0, "tuyển", false).pairs()).isOne();
                assertThat(context.evidence(List.of("ignore", "this"), 0, "ignore", false).pairs()).isZero();
            }

            var spellcheck = new BackgroundSpellChecker(directory);
            try {
                assertThat(spellcheck.suggest("tuiton")).isNull();
                spellcheck.requestRefresh();
                await().untilAsserted(() -> assertThat(spellcheck.suggest("tuiton")).isEqualTo("tuition"));
            } finally {
                spellcheck.close();
            }
        }
    }

    @Test
    void keepsThePreviousModelAvailableWhileALaterRefreshIsBlocked() throws Exception {
        try (var directory = new ByteBuffersDirectory(); var analyzer = new StandardAnalyzer()) {
            writeOneDocument(directory, analyzer, "tuition");
            var block = new AtomicBoolean();
            var rebuilding = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            var backgroundDirectory = new FilterDirectory(directory) {
                @Override
                public IndexInput openInput(String name, IOContext context) throws IOException {
                    if (block.get()) {
                        rebuilding.countDown();
                        try {
                            if (!resume.await(10, TimeUnit.SECONDS)) {
                                throw new IOException("Timed out waiting to release the spelling model scan");
                            }
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                            throw new InterruptedIOException("Interrupted while waiting to release the scan");
                        }
                    }
                    return super.openInput(name, context);
                }
            };
            var spellcheck = new BackgroundSpellChecker(backgroundDirectory);
            try {
                spellcheck.requestRefresh();
                await().untilAsserted(() -> assertThat(spellcheck.suggest("tuiton")).isEqualTo("tuition"));
                writeOneDocument(directory, analyzer, "scholarship");
                block.set(true);
                spellcheck.requestRefresh();
                assertThat(rebuilding.await(10, TimeUnit.SECONDS)).isTrue();
                assertTimeoutPreemptively(Duration.ofSeconds(1), () ->
                        assertThat(spellcheck.suggest("tuiton")).isEqualTo("tuition"));
                resume.countDown();
                await().untilAsserted(() -> assertThat(spellcheck.suggest("scholrship")).isEqualTo("scholarship"));
            } finally {
                resume.countDown();
                spellcheck.close();
            }
        }
    }

    private static void writeOneDocument(ByteBuffersDirectory directory, StandardAnalyzer analyzer, String word)
            throws IOException {
        try (var writer = new IndexWriter(directory, new IndexWriterConfig(analyzer)
                .setOpenMode(IndexWriterConfig.OpenMode.CREATE))) {
            var document = new Document();
            document.add(new TextField(LuceneFields.CONTENT, word, Store.YES));
            document.add(new StoredField(LuceneFields.CONTENT_LEAD, word));
            writer.addDocument(document);
            writer.commit();
        }
    }
}
