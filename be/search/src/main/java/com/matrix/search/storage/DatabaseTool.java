package com.matrix.search.storage;

import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.io.IOException;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.Properties;

import static java.nio.charset.StandardCharsets.UTF_8;

public final class DatabaseTool {

    private static final String LEGACY_FILE_EXTENSION = ".mv.db";
    private static final String SCHEMA_RESOURCE = "db/schema-sqlite.sql";
    private static final String DOCUMENT_COLUMNS =
            "id,url,subdomain,title,description,clean_content,content_hash,indexed,crawled_at,updated_at";
    private static final String SELECT_DOCUMENTS = "SELECT " + DOCUMENT_COLUMNS + " FROM web_documents ORDER BY id";
    private static final String INSERT_DOCUMENT = "INSERT INTO web_documents (" + DOCUMENT_COLUMNS + ") "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private DatabaseTool() {
    }

    public static void main(String[] args) {
        if (args.length == 1 && ("--help".equals(args[0]) || "-h".equals(args[0]))) {
            System.out.print(usage());
            return;
        }
        if (args.length != 3) {
            System.err.print(usage());
            System.exit(2);
            return;
        }

        try {
            Path source = Path.of(args[1]).toAbsolutePath().normalize();
            Path target = Path.of(args[2]).toAbsolutePath().normalize();
            switch (args[0]) {
                case "migrate-h2" -> {
                    long count = migrateH2(source, target);
                    System.out.printf("Verified %,d H2 documents in %s%n", count, target);
                }
                case "backup" -> {
                    backup(source, target);
                    System.out.println("Saved SQLite snapshot to " + target);
                }
                case "export-documents" -> {
                    exportDocuments(source, target);
                    System.out.println("Saved document CSV to " + target);
                }
                default -> throw new IllegalArgumentException("Unknown command: " + args[0]);
            }
        } catch (Exception failure) {
            System.err.println("Database operation failed: " + failure.getMessage());
            System.exit(1);
        }
    }

    private static String usage() {
        return """
                Usage:
                  migrate-h2 <offline-h2.mv.db> <sqlite-db>
                  backup <sqlite-db> <new-snapshot-db>
                  export-documents <sqlite-db> <new-csv>
                """;
    }

    static long migrateH2(Path source, Path target) throws IOException, SQLException {
        String sourceName = source.toAbsolutePath().normalize().toString();
        if (!sourceName.endsWith(LEGACY_FILE_EXTENSION) || sourceName.contains(";")) {
            throw new IllegalArgumentException("Expected an H2 .mv.db path without semicolons");
        }
        requireDatabaseFile(source);
        if (Files.exists(target) && Files.isSameFile(source, target)) {
            throw new IllegalArgumentException("The H2 source and SQLite target must be different files");
        }

        String h2Url = "jdbc:h2:file:" + sourceName.substring(0, sourceName.length() - LEGACY_FILE_EXTENSION.length())
                + ";IFEXISTS=TRUE;ACCESS_MODE_DATA=r;DB_CLOSE_ON_EXIT=FALSE";
        Properties sqliteOptions = new Properties();
        sqliteOptions.setProperty("transaction_mode", "IMMEDIATE");
        sqliteOptions.setProperty("busy_timeout", "10000");
        sqliteOptions.setProperty("foreign_keys", "true");
        try (Connection legacy = DriverManager.getConnection(h2Url, "sa", "");
             Connection sqlite = DriverManager.getConnection(sqliteUrl(target, false), sqliteOptions)) {
            sqlite.setAutoCommit(false);
            try {
                ScriptUtils.executeSqlScript(sqlite, new ClassPathResource(SCHEMA_RESOURCE));
                if (!hasDocuments(sqlite)) {
                    copyDocuments(legacy, sqlite);
                }
                long count = verifyDocuments(legacy, sqlite);
                preserveNextId(legacy, sqlite);
                sqlite.commit();
                return count;
            } catch (SQLException | RuntimeException failure) {
                try {
                    sqlite.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            }
        }
    }

    private static boolean hasDocuments(Connection connection) throws SQLException {
        try (Statement query = connection.createStatement();
             ResultSet rows = query.executeQuery("SELECT 1 FROM web_documents LIMIT 1")) {
            return rows.next();
        }
    }

    private static void copyDocuments(Connection legacy, Connection sqlite) throws SQLException {
        try (Statement query = legacy.createStatement();
             ResultSet rows = query.executeQuery(SELECT_DOCUMENTS);
             PreparedStatement insert = sqlite.prepareStatement(INSERT_DOCUMENT)) {
            while (rows.next()) {
                insert.setLong(1, rows.getLong(1));
                for (int column = 2; column <= 7; column++) {
                    insert.setString(column, rows.getString(column));
                }
                insert.setInt(8, rows.getBoolean(8) ? 1 : 0);
                insert.setString(9, h2Timestamp(rows, 9));
                insert.setString(10, h2Timestamp(rows, 10));
                insert.executeUpdate();
            }
        }
    }

    private static long verifyDocuments(Connection legacy, Connection sqlite) throws SQLException {
        try (Statement sourceQuery = legacy.createStatement();
             ResultSet sourceRows = sourceQuery.executeQuery(SELECT_DOCUMENTS);
             Statement targetQuery = sqlite.createStatement();
             ResultSet targetRows = targetQuery.executeQuery(SELECT_DOCUMENTS)) {
            long count = 0;
            while (sourceRows.next()) {
                if (!targetRows.next() || !sameDocument(sourceRows, targetRows)) {
                    throw new SQLException("SQLite target documents differ from H2 at ID " + sourceRows.getLong(1));
                }
                count++;
            }
            if (targetRows.next()) {
                throw new SQLException("SQLite target contains documents absent from H2");
            }
            return count;
        }
    }

    private static boolean sameDocument(ResultSet legacy, ResultSet sqlite) throws SQLException {
        if (legacy.getLong(1) != sqlite.getLong(1) || legacy.getBoolean(8) != sqlite.getBoolean(8)) {
            return false;
        }
        for (int column = 2; column <= 7; column++) {
            if (!Objects.equals(legacy.getString(column), sqlite.getString(column))) {
                return false;
            }
        }
        return h2Timestamp(legacy, 9).equals(sqlite.getString(9))
                && h2Timestamp(legacy, 10).equals(sqlite.getString(10));
    }

    private static String h2Timestamp(ResultSet rows, int column) throws SQLException {
        return StoredInstant.format(rows.getObject(column, OffsetDateTime.class).toInstant());
    }

    private static void preserveNextId(Connection legacy, Connection sqlite) throws SQLException {
        try (Statement query = legacy.createStatement();
             ResultSet rows = query.executeQuery("""
                     SELECT identity_base FROM information_schema.columns
                     WHERE table_schema = SCHEMA() AND table_name = 'WEB_DOCUMENTS' AND column_name = 'ID'
                     """)) {
            if (!rows.next()) {
                throw new SQLException("Could not read the H2 identity sequence for web_documents.id");
            }
            long nextId = rows.getLong(1);
            if (rows.wasNull() || nextId <= 1) {
                return;
            }
            try (PreparedStatement update = sqlite.prepareStatement(
                    "UPDATE sqlite_sequence SET seq = MAX(seq, ?) WHERE name = 'web_documents'")) {
                update.setLong(1, nextId - 1);
                if (update.executeUpdate() > 0) {
                    return;
                }
            }
            try (PreparedStatement insert = sqlite.prepareStatement(
                    "INSERT INTO sqlite_sequence (name, seq) VALUES ('web_documents', ?)")) {
                insert.setLong(1, nextId - 1);
                insert.executeUpdate();
            }
        }
    }

    static void backup(Path source, Path target) throws IOException, SQLException {
        writeNewFile(source, target, (database, staged) -> {
            try (PreparedStatement vacuum = database.prepareStatement("VACUUM INTO ?")) {
                vacuum.setString(1, staged.toString());
                vacuum.executeUpdate();
            }
        });
    }

    static void exportDocuments(Path source, Path target) throws IOException, SQLException {
        writeNewFile(source, target, (database, staged) -> {
            try (Statement query = database.createStatement();
                 ResultSet rows = query.executeQuery(SELECT_DOCUMENTS);
                 Writer csv = Files.newBufferedWriter(staged, UTF_8)) {
                csv.write('\uFEFF');
                csv.write(DOCUMENT_COLUMNS + "\r\n");
                int columns = rows.getMetaData().getColumnCount();
                while (rows.next()) {
                    for (int column = 1; column <= columns; column++) {
                        if (column > 1) {
                            csv.write(',');
                        }
                        String value = rows.getString(column);
                        if (value != null) {
                            csv.write('"');
                            csv.write(spreadsheetText(value).replace("\"", "\"\""));
                            csv.write('"');
                        }
                    }
                    csv.write("\r\n");
                }
            }
        });
    }

    private static String spreadsheetText(String value) {
        // Spreadsheet programs can interpret quoted data as a formula.
        String leadingText = value.stripLeading();
        if (value.startsWith("\t") || value.startsWith("\r") || value.startsWith("\n")
                || (!leadingText.isEmpty() && "=+-@".indexOf(leadingText.charAt(0)) >= 0)) {
            return "'" + value;
        }
        return value;
    }

    private static void writeNewFile(Path source, Path target, Export export) throws IOException, SQLException {
        requireDatabaseFile(source);
        Path output = target.toAbsolutePath().normalize();
        if (Files.exists(output)) {
            throw new IOException("Output already exists: " + output);
        }
        Path staging = Files.createTempDirectory(output.getParent(), ".hust-search-export-");
        Path staged = staging.resolve("data");
        try {
            Properties sqliteOptions = new Properties();
            sqliteOptions.setProperty("busy_timeout", "10000");
            try (Connection database = DriverManager.getConnection(sqliteUrl(source, true), sqliteOptions)) {
                export.write(database, staged);
            }
            Files.move(staged, output);
        } finally {
            Files.deleteIfExists(staged);
            Files.deleteIfExists(staging);
        }
    }

    private static void requireDatabaseFile(Path source) throws IOException {
        if (!Files.isRegularFile(source)) {
            throw new IOException("Database file does not exist: " + source);
        }
    }

    private static String sqliteUrl(Path path, boolean readOnly) {
        return "jdbc:sqlite:" + path.toAbsolutePath().normalize().toUri().toASCIIString()
                + (readOnly ? "?mode=ro" : "");
    }

    @FunctionalInterface
    private interface Export {
        void write(Connection database, Path staged) throws IOException, SQLException;
    }
}
