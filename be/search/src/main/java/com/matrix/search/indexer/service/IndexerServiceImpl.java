package com.matrix.search.indexer.service;

import com.matrix.search.common.LuceneFields;
import com.matrix.search.document.entity.WebDocument;
import com.matrix.search.document.service.DocumentService;
import com.matrix.search.indexer.mapper.LuceneDocumentMapper;
import com.matrix.search.storage.MongoBackendLease;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.IndexWriterConfig.OpenMode;
import org.apache.lucene.index.Term;
import org.apache.lucene.store.Directory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Service
public class IndexerServiceImpl implements IndexerService {

    private static final String REBUILD_REVISION = "rebuildRevision";
    private static final int MARK_BATCH_SIZE = 100;

    private final Directory directory;
    private final Analyzer vietnameseAnalyzer;
    private final ObjectProvider<DocumentService> documentService;
    private final MongoBackendLease lease;
    private final ApplicationEventPublisher events;

    @Autowired
    public IndexerServiceImpl(Directory directory, Analyzer vietnameseAnalyzer,
                              ObjectProvider<DocumentService> documentService, MongoBackendLease lease,
                              ApplicationEventPublisher events) {
        this.directory = directory;
        this.vietnameseAnalyzer = vietnameseAnalyzer;
        this.documentService = documentService;
        this.lease = lease;
        this.events = events;
    }

    public IndexerServiceImpl(Directory directory, Analyzer vietnameseAnalyzer,
                              ObjectProvider<DocumentService> documentService) {
        this(directory, vietnameseAnalyzer, documentService, null, event -> {});
    }

    @Override
    public void indexDocument(WebDocument document) {
        indexBatch(List.of(document));
    }

    @Override
    public synchronized void indexBatch(List<WebDocument> documents) {
        if (!documents.isEmpty()) {
            try (IndexWriter writer = openWriter(OpenMode.CREATE_OR_APPEND)) {
                for (WebDocument source : documents) {
                    Document document = LuceneDocumentMapper.toLuceneDocument(source);
                    writer.updateDocument(new Term(LuceneFields.ID, document.get(LuceneFields.ID)), document);
                }
                commit(writer);
            } catch (IOException ex) {
                throw new UncheckedIOException("Could not write the Lucene index", ex);
            }
            DocumentService service = documentService.getIfAvailable();
            if (service != null) {
                markIndexed(service, documents);
            }
        }
    }

    @Override
    public synchronized int reindexAll() {
        DocumentService service = documentService.getIfAvailable();
        if (service == null) {
            throw new IllegalStateException("Reindexing requires a DocumentService implementation");
        }
        try (IndexWriter writer = openWriter(OpenMode.CREATE);
             var documents = service.streamDocumentsForRebuild()) {
            for (var cursor = documents.iterator(); cursor.hasNext();) {
                checkInterrupted();
                WebDocument source = cursor.next();
                Document document = LuceneDocumentMapper.toLuceneDocument(source);
                if (!source.isIndexed()) {
                    Instant revision = source.getUpdatedAt();
                    document.add(new StoredField(REBUILD_REVISION, revision == null ? "" : revision.toString()));
                }
                writer.addDocument(document);
            }
            commit(writer);
        } catch (IOException ex) {
            throw new UncheckedIOException("Could not rebuild the Lucene index", ex);
        }
        return markRebuiltDocuments(service);
    }

    private IndexWriter openWriter(OpenMode mode) throws IOException {
        assertLease();
        // Closing a writer without a commit rolls back a failed batch or rebuild.
        return new IndexWriter(directory, new IndexWriterConfig(vietnameseAnalyzer)
                .setOpenMode(mode).setCommitOnClose(false));
    }

    private void commit(IndexWriter writer) throws IOException {
        checkInterrupted();
        assertLease();
        writer.commit();
        events.publishEvent(new LuceneIndexCommitted());
    }

    private int markRebuiltDocuments(DocumentService service) {
        try (DirectoryReader reader = DirectoryReader.open(directory)) {
            var stored = reader.storedFields();
            var fields = Set.of(LuceneFields.ID, REBUILD_REVISION);
            var batch = new ArrayList<WebDocument>(MARK_BATCH_SIZE);
            for (int id = 0; id < reader.maxDoc(); id++) {
                checkInterrupted();
                Document indexed = stored.document(id, fields);
                String revision = indexed.get(REBUILD_REVISION);
                if (revision != null) {
                    batch.add(WebDocument.builder().id(Long.valueOf(indexed.get(LuceneFields.ID)))
                            .updatedAt(revision.isEmpty() ? null : Instant.parse(revision)).build());
                    if (batch.size() == MARK_BATCH_SIZE) {
                        markIndexed(service, batch);
                        batch.clear();
                    }
                }
            }
            if (!batch.isEmpty()) {
                markIndexed(service, batch);
            }
            return reader.numDocs();
        } catch (IOException ex) {
            throw new UncheckedIOException("Could not mark rebuilt documents", ex);
        }
    }

    private void markIndexed(DocumentService service, List<WebDocument> documents) {
        if (lease == null) {
            service.markIndexed(documents);
        } else {
            lease.runFenced(() -> service.markIndexed(documents));
        }
    }

    private void assertLease() {
        if (lease != null) {
            lease.assertHeld();
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Lucene indexing interrupted");
        }
    }
}
