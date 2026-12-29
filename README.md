# Matrix Search

Hệ thống tìm kiếm toàn văn (Full-text Search Engine) thu thập dữ liệu từ `hust.edu.vn` và các trang web con (`*.hust.edu.vn`), trích xuất và chuẩn hóa tài liệu, tách từ tiếng Việt bằng **VnCoreNLP**, đánh chỉ mục và truy vấn bằng **Apache Lucene**.

## Công nghệ sử dụng

- **Java 25** & **Spring Boot 4.1.2** (Maven)
- **Apache Lucene 10.6.0** (`lucene-core`, `lucene-analysis-common`, `lucene-queryparser`, `lucene-highlighter`)
- **VnCoreNLP 1.2** (tách từ tiếng Việt `wseg`)
- **Jsoup 1.24.1** (crawl & parse HTML)
- **SQLite** + **Spring Data JPA** và **Spring JDBC** (tài liệu, tiến trình thu thập và thống kê tên miền)
- **SpringDoc OpenAPI** (Swagger UI)

## Cấu trúc thư mục

```text
SearchEngine/
├── be/
│   ├── data/                   # Dữ liệu runtime (được ignore bởi git)
│   │   ├── db/                 # Cơ sở dữ liệu SQLite
│   │   ├── lucene-index/       # Thư mục lưu inverted index của Lucene
│   │   └── raw-docs/           # Snapshot tài liệu thô (nếu cần)
│   ├── models/
│   │   └── vncorenlp/          # VnCoreNLP-1.2.jar và thư mục models/
│   └── search/                 # Project Spring Boot chính
│       └── src/main/java/com/matrix/search/
│           ├── config/         # LuceneConfig, VnNlpConfig, CrawlerConfig, CorsConfig, OpenApiConfig
│           ├── common/         # LuceneFields, tiện ích và xử lý lỗi dùng chung
│           ├── crawler/        # Thu thập dữ liệu web (*.hust.edu.vn)
│           ├── document/       # Làm sạch nội dung & lưu trữ WebDocument
│           ├── nlp/            # Xử lý tiếng Việt (VnCoreNLP) & VietnameseAnalyzer
│           ├── indexer/        # Đánh chỉ mục Lucene & reindex
│           ├── ranking/        # Truy vấn thích ứng, BM25 theo trường và PageRank
│           └── search/         # API tìm kiếm, phân trang và highlight snippet
└── fe/                         # Giao diện HTML, CSS và JavaScript
```

## Hướng dẫn chạy Backend

```bash
cd be/search
mvn clean install
mvn spring-boot:run
```

- Mở [Matrix Search](http://localhost:8080/) để tìm kiếm.
- [Giao diện mô phỏng Google](http://localhost:8080/google) tìm trên cùng kho dữ liệu HUST. Các liên kết dịch vụ Google mở trang bên ngoài.
- Truy cập trực tiếp [trang quản trị](http://localhost:8080/admin) để dùng bộ lọc, chủ đề, quản lý tài liệu, thu thập, tên miền, chỉ mục, tài liệu API và cài đặt. Trang này chưa yêu cầu đăng nhập.
- Maven sao chép giao diện từ `fe/` vào tài nguyên tĩnh khi build. Khi phát triển có thể mở trực tiếp `fe/index.html` hoặc `fe/admin.html`.
- **Swagger UI**: `http://localhost:8080/swagger-ui.html`
- **SQLite** lưu dữ liệu tại `be/data/db/hust_search.sqlite` khi khởi động từ `be/search`.

### Xếp hạng và đánh giá

Mặc định `app.search.enhanced=true` bật BM25 theo trường, truy vấn thích ứng, ưu tiên cụm từ, mở rộng từ viết tắt và PageRank. Chỉ mục Lucene cũ dùng được ngay. Crawler lưu liên kết vào SQLite từ lần thu thập tiếp theo. Khi chưa có đồ thị, hệ thống chỉ dùng điểm văn bản. Đặt `app.search.enhanced=false` rồi khởi động lại để dùng cách xếp hạng cũ.

Từ `be/search`, chạy `mvn -Dtest=SearchEvaluation test` để so sánh NDCG@10, MRR và Precision@10 trên chỉ mục hiện có. Xem [phương pháp, dữ liệu gán nhãn và kết quả từng truy vấn](be/search/evaluation/README.md).

### Gợi ý chính tả trong Matrix Search

`GET /api/search` và `POST /api/search` trả thêm `suggestedQuery`. Giá trị này là `null` khi không cần sửa hoặc các ứng viên có điểm quá gần nhau. Ví dụ, với dữ liệu tuyển sinh, truy vấn `tuyen sinhh dai hoc` có thể nhận gợi ý `tuyen sinh dai hoc`. Gợi ý chính tả không thay đổi kết quả và điểm xếp hạng của truy vấn gốc. Nhấn gợi ý để tìm lại từ trang đầu với cùng tên miền và kích thước trang.

Bộ sửa chính tả xét cả tiếng đứng trước và đứng sau. Ví dụ, `tuyển xinh` có thể được gợi ý thành `tuyển sinh`, trong khi `xinh đẹp` vẫn được giữ nguyên. Truy vấn không dấu nhận gợi ý không dấu như `hoc phii` → `hoc phi`. Với truy vấn nhập lẫn hai kiểu, `IT1 học phii` có thể nhận `IT1 học phí`.

- [ContextModel](be/search/src/main/java/com/matrix/search/spellcheck/ContextModel.java) đếm các cụm hai tiếng (Bigram) và ba tiếng (Trigram) trong tiêu đề, mô tả và phần đầu nội dung của tài liệu còn hiệu lực. Mô hình có cả phiên bản giữ dấu và bỏ dấu.
- [QuerySpellChecker](be/search/src/main/java/com/matrix/search/spellcheck/QuerySpellChecker.java) kết hợp độ gần chính tả, tần suất của tiếng và các cụm khớp với ngữ cảnh. Một tiếng đã có trong từ điển chỉ được đề xuất thay thế khi ngữ cảnh gốc yếu và cụm thay thế có đủ bằng chứng. Với từ lạ thiếu ngữ cảnh, hệ thống dùng cách chấm điểm từng tiếng trước đây.
- Chỉ sửa tiếng viết thường gồm 3–32 chữ cái Latin. Giữ nguyên khoảng trắng, tên viết hoa, mã ngành và số. Bỏ qua truy vấn dài hơn 256 ký tự hoặc có ký hiệu cú pháp Lucene như dấu ngoặc kép, dấu hai chấm hay dấu gạch nối.
- Từ điển và mô hình nằm trong bộ nhớ. Lượt gợi ý đầu tiên sau khi khởi động hoặc đổi phiên bản chỉ mục có thể chậm hơn vì phải tạo lại dữ liệu. Có thể dùng ngay chỉ mục hiện có. Chi tiết cách tính điểm nằm ở mục 8 của [mô hình tìm kiếm](MO_HINH_SEARCH.txt).

### Chuyển dữ liệu từ H2 và sao lưu SQLite

Chạy các lệnh PowerShell sau từ `be/search` với JDK 25. Nếu đang dùng H2, dừng ứng dụng cũ và chạy lệnh chuyển dữ liệu trước lần thu thập đầu tiên bằng SQLite. Với dự án mới, Spring Boot tự tạo cơ sở dữ liệu khi khởi động.

```powershell
.\mvnw.cmd -Ph2-migration '-Dexec.mainClass=com.matrix.search.storage.DatabaseTool' '-Dexec.args=migrate-h2 ../data/db/hust_search.mv.db ../data/db/hust_search.sqlite' compile exec:java
```

Công cụ mở nguồn H2 ở chế độ chỉ đọc, chuyển tài liệu và kiểm tra từng trường. Nếu đích đã có tài liệu, công cụ đối chiếu chúng với nguồn và dừng khi phát hiện khác biệt. Các tài liệu cũ cung cấp lịch sử tên miền. Chỉ các lượt thu thập chạy trên phiên bản SQLite mới có dữ liệu để tiếp tục sau khi dừng.

### Tự động xuất dữ liệu sau khi thu thập

Khi crawler chuyển sang `COMPLETED`, hệ thống lập chỉ mục cho các tài liệu còn chờ rồi tự động cập nhật hai tệp trong `be/data/snapshots/`. Có thể đổi thư mục đích bằng `app.search.crawler.snapshot-dir`.

- `hust_search.sqlite` là bản sao toàn bộ cơ sở dữ liệu, bao gồm tài liệu từ các lượt trước và tiến trình thu thập.
- `documents.csv` được xuất từ chính bản sao đó, gồm toàn bộ tài liệu trong bảng `web_documents`.

Chờ `GET /api/index/status` trả về `state = IDLE` và `exportPending = false` trước khi sử dụng hai tệp. Trong lúc xuất, hệ thống hiển thị `EXPORTING` và tạm khóa nút bắt đầu lượt mới. Bạn vẫn có thể tìm kiếm. Nếu thấy `EXPORT_FAILED`, hãy kiểm tra nhật ký máy chủ, đóng các tệp đang mở và dùng lệnh xuất thủ công bên dưới.

Lượt bị dừng, gián đoạn hoặc thất bại sẽ giữ nguyên bản sao trước đó. Khi bạn tiếp tục và hoàn thành lượt thu thập, hệ thống mới xuất dữ liệu. Việc khởi động máy chủ hoặc lập lại chỉ mục riêng lẻ không kích hoạt xuất. Ứng dụng không tự commit hay đẩy dữ liệu lên GitHub.

### Xuất thủ công

Để sao lưu hoặc xuất dữ liệu, chọn tên tệp mới cho mỗi lần chạy. Ví dụ sau tạo bản sao SQLite rồi xuất CSV từ chính bản sao đó.

```powershell
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$backup = "../data/db/backup-$stamp.sqlite"
$csv = "../data/db/documents-$stamp.csv"
.\mvnw.cmd '-Dexec.mainClass=com.matrix.search.storage.DatabaseTool' "-Dexec.args=backup ../data/db/hust_search.sqlite $backup" compile exec:java
.\mvnw.cmd '-Dexec.mainClass=com.matrix.search.storage.DatabaseTool' "-Dexec.args=export-documents $backup $csv" compile exec:java
```

- Bản sao SQLite chứa tài liệu, lịch sử tên miền và tiến trình thu thập đã lưu. Để kiểm tra hoặc khôi phục, dừng ứng dụng, sao chép bản sao sang một đường dẫn mới và đặt `$env:SPRING_DATASOURCE_URL = 'jdbc:sqlite:../data/db/restored.sqlite'` trước khi khởi động. Tệp chỉ mục Lucene nằm riêng tại `be/data/lucene-index`. Dùng chỉ mục tương ứng với bản sao hoặc tạo lại chỉ mục từ dữ liệu đã khôi phục.
- CSV chứa toàn bộ cột của bảng `web_documents`, gồm cả nội dung đã làm sạch. Tệp dùng UTF-8 có BOM và thêm dấu nháy đơn trước giá trị có thể bị bảng tính hiểu là công thức.

## Crawler module

The crawler collects HTML pages from `hust.edu.vn` and its subdomains (`*.hust.edu.vn`) with a configurable pool of parallel worker threads.

**URL filtering** — only `http(s)` URLs on the allowed domain or its subdomains enter the crawl frontier. The crawler preserves escaped path characters and trailing slashes, lowercases the scheme and host, and removes fragments, default ports, and known tracking parameters. Non-HTML assets such as PDFs, images, and archives are skipped. Each page redirect is checked and queued at the source page's depth, subject to the same domain and robots rules and fetch budget.

**robots.txt** — the crawler caches rules per origin for each run. The longest matching rule wins, with support for `*` and `$` and priority for an `Allow` rule of equal length. A missing file permits crawling. Access denials, rate limits, server errors, and network errors block crawling for that origin. Redirects for robots files are limited to the allowed domain and its subdomains.

**Scheduling** — workers rotate among hosts that are ready to fetch and take URLs in discovery order within each host. Each host has at most one fetch in flight and waits at least `delay-ms` (or the longer robots `Crawl-delay`) between page requests.

**Rate limits** — an HTTP 429 or a 503 with `Retry-After` pauses page requests to that host. The crawler retries the affected URL once, subject to the remaining page-fetch budget. For a 429 without a usable `Retry-After` value the pause is one minute.

### Crawler REST API

| Method | Path                 | Description                                                        |
|--------|----------------------|--------------------------------------------------------------------|
| `POST` | `/api/crawler/start` | Start a new asynchronous crawl (optional JSON body, see below)      |
| `POST` | `/api/crawler/stop`  | Stop the currently running crawl (graceful, returns 409 if idle)   |
| `POST` | `/api/crawler/resume` | Resume the latest interrupted crawl with its saved settings and remaining budget |
| `GET`  | `/api/crawler/status`| Live snapshot of the running crawl, or of the most recent run       |
| `GET`  | `/api/crawler/domains` | List discovered hosts, availability and suitability observations |

Send `{}` to `POST /api/crawler/start` or leave the crawler panel fields blank to use the server defaults. A new crawl starts at the HUST root and follows eligible links until the queue empties or a limit is reached. The time limit applies separately to each start or resume. If it expires with work and budget remaining, choose **Tiếp tục** to continue. A completed run that spent its entire fetch budget requires a new start.

For a smaller run limited to two hosts, use this example request body. Omitted fields inherit the server configuration.

```json
{
  "seedUrls": ["https://hust.edu.vn"],
  "maxPages": 500,
  "maxDepth": 4,
  "threads": 8,
  "allowedHosts": ["hust.edu.vn", "library.hust.edu.vn"],
  "blockedHosts": []
}
```

The status response reports the run `state` (`IDLE`, `RUNNING`, `STOPPING`, `COMPLETED`, `STOPPED`, `FAILED`) and the effective run parameters. `pageFetchAttempts` counts budget slots claimed, including redirects and retries, and `pageRequestsBackedOff` counts rate-limited responses. `pagesCrawled` counts parsed HTML, `pagesFailed` counts rejected or failed fetches, and `pagesStored` counts successful saves or updates. `pagesSkippedContent` and `pagesFailedPersistence` track why fetched pages did not reach storage. Frontier counters include `urlsDiscovered`, `urlsQueued`, and `urlsSkippedRobots`.

### Stopping and resuming

The crawler saves the run ID, effective settings, queue, visited URLs, counters, and host cooldowns in SQLite. After a stop or backend restart, check `resumable` on the latest run. Resume keeps the same `runId`. Starting a fresh crawl creates a new run with a new budget and replaces the previous resume point. The crawler can fetch an interrupted request again, and saves documents by canonical URL.

Choose **Tiếp tục** in the crawler panel to resume. Only one backend can own a database at a time. The adjacent `.crawler.lock` file can remain after the process exits. Its operating system lock is released automatically.

In PowerShell, with the backend running, use the following commands individually.

```powershell
$api = 'http://127.0.0.1:8080/api/crawler'
Invoke-RestMethod -Method Post -Uri "$api/start" -ContentType 'application/json' -Body '{}'
Invoke-RestMethod -Method Post -Uri "$api/stop"
Invoke-RestMethod -Uri "$api/status"
Invoke-RestMethod -Method Post -Uri "$api/resume"
Invoke-RestMethod -Uri "$api/domains"
```

### Domain selection

Discovery follows in-scope links and redirects from the seeds. Use exact hostnames in `allowedHosts` and `blockedHosts`. Include `hust.edu.vn` explicitly when using the root as a seed with a nonempty allowlist. The blocklist takes precedence. Omit a field to inherit the server setting or supply `[]` to clear that list for the run.

If you omit `seedUrls` and the selected hosts exclude all configured seeds, the crawler starts at the HTTPS root of each permitted host in `allowedHosts`. To start at a specific page, include its URL in `seedUrls`. A request with no eligible seed returns HTTP 400.

`GET /api/crawler/domains` reports the latest observed availability, HTTP status, successful fetch time, outcome counts and suitability assessment per host. Hosts known only through earlier documents start with unknown availability. These observations come from the crawl itself. Check the timestamps to see how recent they are.

The crawler evaluates the fraction of assessed HTML pages that yielded searchable content. By default it starts checking after five samples from a host. Below 20% it skips further pages on that host for the rest of the run. Resuming keeps the samples, and a new run evaluates the host afresh. Redirects, robots denials, rate limits and network errors do not contribute to the quality ratio.

### Crawler configuration

| Key                          | Default                | Meaning                                              |
|------------------------------|------------------------|------------------------------------------------------|
| `seed-urls`                  | `https://hust.edu.vn`  | Entry points for a crawl                             |
| `allowed-domain-suffix`      | `hust.edu.vn`          | Only this domain and its subdomains are crawled      |
| `allowed-hosts`              | `[]`                   | Restrict the crawl to these exact hosts when populated |
| `blocked-hosts`              | `[]`                   | Skip these exact hosts |
| `minimum-quality-samples`    | `5`                    | Number of content samples before evaluating a host |
| `minimum-useful-ratio`       | `0.20`                 | Minimum fraction of samples yielding searchable documents |
| `max-pages`                  | `20000`                | Fetch attempts per run, including redirects and retries |
| `max-depth`                  | `20`                   | Maximum link-follow depth (0 = seed pages only)     |
| `max-duration-minutes`       | `480`                  | Time limit per start or resume (8 hours)            |
| `threads`                    | `8`                    | Worker threads per run                              |
| `respect-robots-txt`         | `true`                 | Honor robots.txt rules                               |
| `delay-ms`                   | `300`                  | Minimum interval between two fetches of one host     |
| `timeout-ms`                 | `10000`                | HTTP fetch timeout                                   |
| `user-agent`                 | `HustSearchBot/1.0`    | User agent sent with every request                   |

Crawled pages are handed to the document module via `DocumentService.saveOrUpdateFromCrawl(RawCrawledPage)`. Pages without usable text, including recognized loading and hosting-suspension screens, are skipped for storage. The crawler can still discover links on those pages.

## Tìm kiếm trong khi thu thập dữ liệu

Khi ứng dụng khởi động, hệ thống kiểm tra các tài liệu đang chờ lập chỉ mục. Sau đó, cứ 10 giây hệ thống kiểm tra lại. Khi crawler hoàn tất, dừng hoặc gặp lỗi, hệ thống yêu cầu thêm một lượt cập nhật ngay. Lượt này chạy nền nên trạng thái `COMPLETED` của crawler có thể xuất hiện trước khi tất cả tài liệu sẵn sàng để tìm kiếm.

Lucene lưu từng lô 100 tài liệu. Bạn có thể tìm kiếm ngay sau khi lô đầu tiên được lưu. Để xem kết quả mới, hãy tìm lại. Mở **Crawler → Chỉ mục tìm kiếm** để xem tiến độ, cập nhật ngay hoặc tạo lại toàn bộ chỉ mục. Có thể chỉnh `app.search.indexer.interval-ms` và `app.search.indexer.batch-size` trong `application.yaml`.

| Phương thức | API | Chức năng |
|---|---|---|
| GET | `/api/index/status` | Trạng thái, tổng số tài liệu, số đã lập chỉ mục, số đang chờ và lần hoàn tất gần nhất |
| POST | `/api/index/pending` | Lập chỉ mục cho tài liệu mới hoặc có nội dung thay đổi |
| POST | `/api/index/rebuild` | Tạo lại chỉ mục từ toàn bộ tài liệu trong SQLite |

Hai lệnh POST trả về HTTP 202 khi được tiếp nhận hoặc 409 nếu đang có tác vụ khác. Trong lúc tạo lại chỉ mục, người dùng vẫn có thể tìm trên bản đã lưu gần nhất. Khi khôi phục cơ sở dữ liệu vào thư mục Lucene trống, hệ thống sẽ tự lập chỉ mục lại. Nếu thư mục đã có chỉ mục của một cơ sở dữ liệu khác, hãy dùng `/api/index/rebuild`.

```powershell
$index = 'http://127.0.0.1:8080/api/index'
Invoke-RestMethod "$index/status"
# Cập nhật ngay các tài liệu đang chờ
Invoke-RestMethod -Method Post "$index/pending"
# Chỉ khi cần tạo lại toàn bộ chỉ mục
Invoke-RestMethod -Method Post "$index/rebuild"
```

## Document module

Module `document` chịu trách nhiệm làm sạch dữ liệu HTML thô thu được từ crawler, trích xuất siêu dữ liệu (`title`, `description`), chuẩn hóa văn bản, băm SHA-256 để chống trùng lặp dữ liệu, và quản lý lưu trữ / cập nhật `WebDocument` trong cơ sở dữ liệu SQLite.

### Các thành phần chính

1. **`HtmlCleaner` (Jsoup)**:
   - Phân tích cú pháp HTML bằng Jsoup.
   - Loại bỏ các thẻ không chứa nội dung chính hoặc gây nhiễu: `<script>`, `<style>`, `<noscript>`, `<iframe>`, `<header>`, `<footer>`, `<nav>`, `<aside>`, `<form>`, `<button>`, `<svg>`, `[role=navigation]`,...
   - Trích xuất `title`: ưu tiên thẻ `<title>`, fallback sang thẻ meta OpenGraph (`og:title`), Twitter card, hoặc heading `<h1>`.
   - Trích xuất `description`: ưu tiên thẻ `<meta name="description">`, `og:description`, fallback sang đoạn trích ngắn của nội dung sạch.
   - Trích xuất `cleanContent`: toàn bộ văn bản thuần (plain text) từ thẻ `<body>`, chuẩn hóa khoảng trắng thừa và giải mã HTML entities.

2. **`HashUtils` (SHA-256 Deduplication)**:
   - Tính mã băm SHA-256 (64 ký tự hex) từ `cleanContent`.
   - **Chống trùng lặp theo URL**:
     - Khi crawler gửi một URL đã có trong SQLite, hệ thống so sánh `contentHash` mới với `contentHash` đã lưu.
     - **Nếu hash trùng nhau**: Nội dung trang không đổi -> Chỉ cập nhật `crawledAt`, `updatedAt`, giữ nguyên trạng thái `indexed` (tránh việc Lucene phải index lại vô ích).
     - **Nếu hash khác nhau**: Nội dung trang đã được cập nhật -> Cập nhật `title`, `description`, `cleanContent`, `contentHash`, `crawledAt`, `updatedAt` và đặt `indexed = false` để Indexer quét và cập nhật lại vào Lucene index.
   - **Chống trùng lặp theo Content**:
     - Cung cấp phương thức `findFirstByContentHash(contentHash)` để phát hiện trùng lặp nội dung giữa các URL khác nhau.

3. **`WebDocumentRepository` & `DocumentServiceImpl` (SQLite & Spring Data JPA)**:
   - Lưu trữ thực thể `WebDocument` vào SQLite (`jdbc:sqlite:../data/db/hust_search.sqlite`).
   - Hỗ trợ các thao tác CRUD, phân trang, đếm tài liệu đã/chưa index.
   - Sau khi Lucene lưu thành công, `markIndexed` kiểm tra ID và thời điểm cập nhật của từng tài liệu. Nếu crawler đã lưu phiên bản mới hơn, tài liệu vẫn nằm trong hàng đợi.

### Document REST API

| Method | Path | Description |
|--------|------|-------------|
| `GET`  | `/api/documents` | Lấy danh sách WebDocument đã lưu trong SQLite (phân trang: `page`, `size`) |
| `GET`  | `/api/documents/{id}` | Lấy thông tin chi tiết một WebDocument theo ID |
| `GET`  | `/api/documents/stats` | Thống kê số lượng, trạng thái chỉ mục và dung lượng nội dung sạch (byte UTF-8) cho toàn kho và số lượng, dung lượng theo tên miền |
| `POST` | `/api/documents/clean` | Thử nghiệm làm sạch HTML và xem mã băm SHA-256 trực tiếp (không lưu DB) |

## Bộ Contract dùng chung (`feature/common`)

1. **Tài liệu Web (`crawler` → `document` → `indexer`)**:
   - `RawCrawledPage`: dữ liệu HTML thô crawler thu được.
   - `WebDocument` & `DocumentService`: entity tài liệu đã làm sạch, chống trùng và giao diện lưu/đọc từ SQLite.
2. **Tiếng Việt & Trường Lucene (`nlp` → `indexer` & `search`)**:
   - `LuceneFields`: hằng số tên trường Lucene (`id`, `url`, `subdomain`, `title`, `description`, `content`, `crawledAt`).
   - `VietnameseNlpService` & `VietnameseAnalyzer`: bean Lucene Analyzer dùng chung khi đánh index và tìm kiếm.
3. **Indexer & Search DTO (`indexer` ↔ `search`)**:
   - `IndexerService`: giao diện đánh index đơn lẻ, theo lô và `reindexAll()`.
   - `SearchRequest`, `SearchHitDto`, `SearchResponse`, `SearchService`: hợp đồng đầu vào/đầu ra cho API tìm kiếm.
