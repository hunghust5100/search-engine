CREATE TABLE IF NOT EXISTS web_documents (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    url TEXT NOT NULL UNIQUE,
    subdomain TEXT NOT NULL,
    title TEXT,
    description TEXT,
    clean_content TEXT,
    content_hash TEXT,
    indexed INTEGER NOT NULL CHECK (indexed IN (0, 1)),
    crawled_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_web_documents_subdomain ON web_documents (subdomain);
CREATE INDEX IF NOT EXISTS idx_web_documents_indexed ON web_documents (indexed);
CREATE INDEX IF NOT EXISTS idx_web_documents_content_hash ON web_documents (content_hash);

-- Targets may be discovered before their documents are saved.
CREATE TABLE IF NOT EXISTS document_links (
    source_url TEXT NOT NULL REFERENCES web_documents(url) ON DELETE CASCADE,
    target_url TEXT NOT NULL,
    PRIMARY KEY (source_url, target_url)
) WITHOUT ROWID;
