package com.matrix.search.indexer.mapper;

import com.matrix.search.common.LuceneFields;
import com.matrix.search.document.entity.WebDocument;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field.Store;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;

import java.util.Objects;

public final class LuceneDocumentMapper {

    private LuceneDocumentMapper() {
    }

    public static Document toLuceneDocument(WebDocument source) {
        if (source.getId() == null) {
            throw new IllegalArgumentException("WebDocument must have a database ID");
        }

        String title = Objects.requireNonNullElse(source.getTitle(), "");
        String description = Objects.requireNonNullElse(source.getDescription(), "");
        String content = Objects.requireNonNullElse(source.getCleanContent(), "");

        Document document = new Document();
        document.add(new StringField(LuceneFields.ID, source.getId().toString(), Store.YES));
        document.add(new StringField(LuceneFields.URL, source.getUrl(), Store.YES));
        document.add(new StringField(LuceneFields.SUBDOMAIN, source.getSubdomain(), Store.YES));
        document.add(new TextField(LuceneFields.TITLE, title, Store.YES));
        document.add(new TextField(LuceneFields.DESCRIPTION, description, Store.YES));
        document.add(new StoredField(LuceneFields.CONTENT_LEAD, LuceneFields.contentLead(content)));
        document.add(new TextField(LuceneFields.CONTENT, content, Store.YES));
        document.add(new TextField(LuceneFields.TITLE_FOLDED, title, Store.NO));
        document.add(new TextField(LuceneFields.DESCRIPTION_FOLDED, description, Store.NO));
        document.add(new TextField(LuceneFields.CONTENT_FOLDED, content, Store.NO));
        document.add(new StoredField(LuceneFields.CRAWLED_AT, source.getCrawledAt().toString()));
        return document;
    }
}
