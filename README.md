# Matrix Search

Hệ thống tìm kiếm toàn văn (Full-text Search Engine) thu thập dữ liệu từ `hust.edu.vn` và các trang web con (`*.hust.edu.vn`), trích xuất và chuẩn hóa tài liệu, tách từ tiếng Việt bằng **VnCoreNLP**, đánh chỉ mục và truy vấn bằng **Apache Lucene**.

## Công nghệ sử dụng

- **Java 25** & **Spring Boot 4.1.2** (Maven)
- **Apache Lucene 10.6.0** (`lucene-core`, `lucene-analysis-common`, `lucene-queryparser`, `lucene-highlighter`)
- **VnCoreNLP 1.2** (tách từ tiếng Việt `wseg`)
- **Jsoup 1.24.1** (crawl & parse HTML)
- **MongoDB 8.0** + **Spring Data MongoDB** (tài liệu, tiến trình thu thập và thống kê tên miền)
- **SpringDoc OpenAPI** (Swagger UI)

## Cấu trúc thư mục

```text
SearchEngine/
├── compose.yaml                # MongoDB replica set cho môi trường local
├── be/
│   ├── data/
│   │   ├── lucene-index-mongo/ # Chỉ mục Lucene của cơ sở dữ liệu MongoDB
│   │   └── mongo-snapshots/    # Bản xuất MongoDB và CSV của mỗi lượt hoàn tất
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

Mở Docker Desktop và dùng JDK 25. Chạy các lệnh sau bằng PowerShell từ thư mục gốc của dự án.

```powershell
docker compose up -d --wait mongo
Set-Location .\be\search
.\mvnw.cmd clean spring-boot:run
```

- Mở [Matrix Search](http://localhost:8080/) để tìm kiếm trên kho dữ liệu HUST. Trang [Google](http://localhost:8080/google) dùng cùng kho dữ liệu.
- Mở [trang quản trị](http://localhost:8080/admin) để quản lý tài liệu, thu thập, tên miền và chỉ mục. Mục **Làm sạch HTML** nằm trong **Tài liệu**. Trang quản trị hiện mở trực tiếp.
- Maven sao chép giao diện từ `fe/` vào tài nguyên tĩnh khi build. Khi phát triển, có thể mở trực tiếp `fe/index.html` hoặc `fe/admin.html`. Đổi địa chỉ backend trong **Cài đặt** trên trang quản trị.
- [Swagger UI](http://localhost:8080/swagger-ui.html)
- `spring-boot:run` và `test` tự bật mô-đun `jdk.incubator.vector` của JDK 25. `spring-boot:run` giữ trình biên dịch C2 của HotSpot để Lucene có thể dùng SIMD. Khi bật thành công, Lucene ghi `Java vector incubator API enabled` cùng độ rộng vector.
- MongoDB lưu dữ liệu trong volume `mongo-data`. Backend mặc định dùng `mongodb://localhost:27017/hust_search?replicaSet=rs0&directConnection=true`. Đặt `$env:MONGODB_URI` trước khi chạy backend nếu dùng replica set khác. Ứng dụng cần replica set để lưu thay đổi tài liệu và tiến trình thu thập bằng giao dịch MongoDB.
- Mỗi cơ sở dữ liệu MongoDB cấp quyền ghi cho một backend. Backend gia hạn quyền mỗi 20 giây theo giờ máy chủ MongoDB. Nếu tiến trình thoát đột ngột, quyền hết hạn sau tối đa 2 phút kể từ lần gia hạn cuối. Tệp `backend.lock` bảo vệ thư mục Lucene khi hai tiến trình dùng cùng đường dẫn.
- Các tệp SQLite, CSV và chỉ mục Lucene cũ vẫn nằm ở đường dẫn trước đây. Backend MongoDB bắt đầu với bộ dữ liệu riêng.

### Chạy kiểm thử

Chạy `.\mvnw.cmd test` từ `be/search`. Các kiểm thử tích hợp tự tạo cơ sở dữ liệu riêng trên replica set local và bỏ qua nhóm này nếu replica set mặc định chưa chạy. Có thể đặt `$env:TEST_MONGODB_URI = 'mongodb://localhost:27017/?replicaSet=rs0&directConnection=true'` để chỉ định replica set dùng cho kiểm thử. Nếu đã đặt biến này, kết nối thất bại sẽ làm kiểm thử báo lỗi.

### Xếp hạng và đánh giá

Mặc định `app.search.enhanced=true` bật BM25 theo trường, truy vấn thích ứng, ưu tiên cụm từ, mở rộng từ viết tắt và PageRank. Crawler lưu liên kết đi ra trong MongoDB. PageRank cập nhật nền khi backend sẵn sàng và sau khi lượt thu thập kết thúc. Tìm kiếm dùng điểm PageRank gần nhất đã tính xong hoặc chỉ dùng điểm văn bản trong thời gian chuẩn bị mô hình đầu tiên. Đặt `app.search.enhanced=false` rồi khởi động lại để dùng cách xếp hạng cũ.

Từ `be/search`, chạy `.\mvnw.cmd '-Dtest=SearchEvaluation' test` để so sánh NDCG@10, MRR và Precision@10 trên chỉ mục hiện có. Xem [phương pháp, dữ liệu gán nhãn và kết quả từng truy vấn](be/search/evaluation/README.md).

### Gợi ý chính tả trong Matrix Search

`GET /api/search` và `POST /api/search` trả thêm `suggestedQuery`. Giá trị này là `null` khi không cần sửa hoặc các ứng viên có điểm quá gần nhau. Ví dụ, với dữ liệu tuyển sinh, truy vấn `tuyen sinhh dai hoc` có thể nhận gợi ý `tuyen sinh dai hoc`. Gợi ý chính tả không thay đổi kết quả và điểm xếp hạng của truy vấn gốc. Nhấn gợi ý để tìm lại từ trang đầu với cùng tên miền và kích thước trang.

Bộ sửa chính tả xét cả tiếng đứng trước và đứng sau. Ví dụ, `tuyển xinh` có thể được gợi ý thành `tuyển sinh`, trong khi `xinh đẹp` vẫn được giữ nguyên. Truy vấn không dấu nhận gợi ý không dấu như `hoc phii` → `hoc phi`. Với truy vấn nhập lẫn hai kiểu, `IT1 học phii` có thể nhận `IT1 học phí`.

- [ContextModel](be/search/src/main/java/com/matrix/search/spellcheck/ContextModel.java) đếm các cụm hai tiếng (Bigram) và ba tiếng (Trigram) trong tiêu đề, mô tả và phần đầu nội dung của tài liệu còn hiệu lực. Mô hình có cả phiên bản giữ dấu và bỏ dấu.
- [QuerySpellChecker](be/search/src/main/java/com/matrix/search/spellcheck/QuerySpellChecker.java) kết hợp độ gần chính tả, tần suất của tiếng và các cụm khớp với ngữ cảnh. Một tiếng đã có trong từ điển chỉ được đề xuất thay thế khi ngữ cảnh gốc yếu và cụm thay thế có đủ bằng chứng. Với từ lạ thiếu ngữ cảnh, hệ thống dùng cách chấm điểm từng tiếng trước đây.
- Chỉ sửa tiếng viết thường gồm 3–32 chữ cái Latin. Giữ nguyên khoảng trắng, tên viết hoa, mã ngành và số. Bỏ qua truy vấn dài hơn 256 ký tự hoặc có ký hiệu cú pháp Lucene như dấu ngoặc kép, dấu hai chấm hay dấu gạch nối.
- Từ điển và mô hình được cập nhật nền theo bản ghi Lucene. Tìm kiếm dùng mô hình gần nhất đã tạo xong. Gợi ý có thể chưa có khi backend mới khởi động hoặc dữ liệu vừa thay đổi. Chỉ mục mới lưu riêng đoạn đầu dùng cho mô hình. Chi tiết cách tính điểm nằm ở mục 8 của [mô hình tìm kiếm](MO_HINH_SEARCH.txt).

### Tự động xuất dữ liệu sau khi thu thập

Khi crawler lưu `COMPLETED`, MongoDB cũng ghi công việc xuất dữ liệu cho chính `runId` đó. Backend lập chỉ mục cho các tài liệu còn chờ rồi công bố bản xuất tại `be/data/mongo-snapshots/crawl-<runId>/`. Có thể đổi đường dẫn bằng `app.search.crawler.snapshot-dir`.

- Mỗi tệp `.jsonl` chứa một collection dạng MongoDB Extended JSON. Bản xuất gồm toàn bộ tài liệu và liên kết đi ra, bộ đếm ID, dữ liệu tên miền, thời hạn chờ theo host và tiến trình của lượt vừa hoàn tất. Lịch sử của các lượt trước vẫn nằm trong MongoDB và các bản sao trước đó.
- `documents.csv` chứa cùng các tài liệu trong `web_documents.jsonl`, gồm nội dung đã làm sạch. Tệp dùng UTF-8 có BOM. Các ô dễ bị hiểu là công thức được thêm dấu nháy đơn ở đầu.
- `snapshot.json` ghi `runId` và thời điểm xuất. Backend công bố cả thư mục cùng lúc và dùng lại bản xuất hợp lệ có cùng `runId` nếu bị gián đoạn trước khi xác nhận trong MongoDB.

Kiểm tra `GET /api/crawler/status` cho đúng `runId` và chờ `COMPLETED` với `exportPending = false`. Trong thời gian hoàn tất, trang Crawler tạm khóa bắt đầu và tiếp tục. Trang Chỉ mục hiển thị ID lượt đang chờ xuất. Backend thử lại theo chu kỳ kiểm tra chỉ mục và sau mỗi lần khởi động. Nếu lỗi lặp lại, kiểm tra nhật ký và dung lượng đĩa. Có thể nhấn **Lập chỉ mục tài liệu chờ** để thử lại ngay.

Lượt bị dừng, gián đoạn hoặc thất bại sẽ xuất dữ liệu khi được tiếp tục đến `COMPLETED`. Backend giữ lại các bản xuất đã công bố. Khi cần giải phóng dung lượng, hãy kiểm tra bản sao lưu và khả năng khôi phục trước khi lưu trữ hoặc dọn các thư mục cũ.

### Thống kê từ bản xuất

Chạy từ thư mục gốc với Python 3. Công cụ mặc định đọc bản xuất mới nhất. Dùng `--snapshot` để chọn một thư mục `crawl-*` khác, `--lucene` để đọc chỉ mục trên máy và `--search` để đo tìm kiếm trên backend đang chạy.

```powershell
python .\be\tools\crawl_stats.py --html .\crawl-stats.html
```

### Sao lưu MongoDB thủ công

Dừng backend để chốt tiến trình đang lưu, giữ MongoDB chạy và thực hiện từ thư mục gốc. Bản sao sau đây gồm dữ liệu và các chỉ mục MongoDB của cơ sở dữ liệu local mặc định.

```powershell
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$archive = "hust-search-$stamp.archive.gz"
docker compose exec -T mongo mongodump --db hust_search --archive="/tmp/$archive" --gzip
docker compose cp "mongo:/tmp/$archive" "./be/data/$archive"
```

Dùng `mongorestore` với tệp archive. Có thể nhập từng collection từ bản xuất tự động bằng `mongoimport`, với tên collection cùng tên tệp trước `.jsonl`. Hãy nhập vào một cơ sở dữ liệu mới, trỏ `MONGODB_URI` đến cơ sở dữ liệu đó rồi khởi động backend cùng một thư mục Lucene trống qua `APP_SEARCH_LUCENE_INDEX_DIR`. Backend tạo chỉ mục MongoDB và lập lại chỉ mục tìm kiếm từ tài liệu đã nhập.

## Crawler module

The crawler collects HTML pages from `hust.edu.vn` and its subdomains (`*.hust.edu.vn`) with a configurable pool of parallel worker threads.

**URL filtering** — only `http(s)` URLs on the allowed domain or its subdomains enter the crawl frontier. The crawler preserves escaped path characters and trailing slashes, lowercases the scheme and host, and removes fragments, default ports, and known tracking parameters. Non-HTML assets such as PDFs, images, and archives are skipped. Each page redirect is checked and queued at the source page's depth, subject to the same domain and robots rules and fetch budget.

**robots.txt** — the longest matching rule wins, with support for `*` and `$` and priority for an `Allow` rule of equal length. A missing file permits crawling. Access denials block pages for that origin. Transient failures also block pages while rules are unknown and retry after at least 60 seconds or a longer `Retry-After`. After three transient failures in one start or resume, the host's queued URLs wait for the next resume. Robots requests, including redirects, share the hostname's dispatch limits with page requests.

**Scheduling** — workers rotate among ready hosts. Each hostname has at most one HTTP request in flight and waits at least the configured delay or a longer robots `Crawl-delay`. MongoDB stores the queue. The scheduler keeps up to 1,024 queued and active tasks in memory and refills in windows of up to 128 tasks. A host in cooldown can wait in MongoDB while other hosts continue.

**Rate limits** — HTTP 429 and HTTP 503 with `Retry-After` increase the delay for the affected host and keep other hosts eligible for requests. The adaptive delay starts at twice the larger of one second and the host's minimum delay, doubles on each further rate limit, and caps at one minute. The crawler honors any longer configured delay, robots `Crawl-delay`, or `Retry-After`. A missing or invalid `Retry-After` uses a one-minute pause. Twelve successful, non-partial page responses reduce the adaptive delay by one level. A followed redirect keeps the current streak. A failed request resets it. Outstanding deadlines carry over to fresh runs. The crawler retries a rate-limited URL once if budget remains.

**Checkpoints** — MongoDB records each fetch claim and settles its outcome, counters, host state, document, and newly discovered links in transactions. Discovery retains the shortest known depth and can reopen a page when a shorter path allows further expansion. Canonical URLs are limited to 4,096 bytes. Each response can contribute up to 8,192 child URLs and an estimated 2 MiB of frontier entries. Database commands batch discovery by count and encoded size. The durable queue and counters are used to resume interrupted runs.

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

The status response reports the run `state` (`IDLE`, `RUNNING`, `STOPPING`, `COMPLETED`, `STOPPED`, `FAILED`) and the effective run parameters. `pageFetchAttempts` counts claimed page attempts, including redirects and retries. Interrupted claims stay charged because their requests may have reached the origin. `interruptedFetchAttempts` counts the claims recovered without a recorded outcome. Robots requests use separate accounting. `pageRequestsBackedOff` counts rate-limited page responses. `pagesCrawled` counts parsed HTML, `pagesFailed` counts rejected or failed fetches, and `pagesStored` counts successful saves or updates. Frontier counters include `urlsDiscovered`, `urlsQueued`, and `urlsSkippedRobots`.

Trong khi chạy, backend ghi `Crawl diagnostics` mỗi 30 giây và khi kết thúc. Số lượt thử và lượt đã xử lý tính từ lần bắt đầu hoặc tiếp tục gần nhất. Nhật ký cũng ghi tốc độ trong kỳ, số host sẵn sàng, đang tải hoặc đang chờ, thời gian chờ của worker và độ trễ ghi MongoDB. Dòng `Crawl host throttled` ghi tên host, mã HTTP, mức tăng độ trễ và thời gian chờ khi mức phạt tăng. Dùng `GET /api/crawler/status` để xem số liệu cộng dồn của cả lượt thu thập.

### Stopping and resuming

The crawler saves the run ID, effective settings, queue, visited URLs, counters, and host cooldowns in MongoDB. If MongoDB is unavailable when the workers exit, the backend reconciles their terminal checkpoint after the connection returns. After a stop or backend restart, check `resumable` on the latest run. Resume keeps the same `runId` and uses the remaining attempt budget. Starting a fresh crawl creates a new run with a new budget and replaces the previous resume point. A new attempt for an interrupted URL uses a budget slot.

Choose **Tiếp tục** in the crawler panel to resume. From a PowerShell window connected to the running backend, check the status before resuming an interrupted run.

```powershell
$api = 'http://127.0.0.1:8080/api'
$crawl = Invoke-RestMethod "$api/crawler/status"
if ($crawl.resumable) {
    Invoke-RestMethod -Method Post "$api/crawler/resume"
}
```

### Chạy thử 500 lượt rồi chạy mặc định 30.000 lượt

Mở cửa sổ PowerShell khác khi backend đã chạy. Tạo một lượt nhỏ với tối đa 500 lần thử tải trang. Số trang lưu thành công có thể thấp hơn vì lượt chuyển hướng, thử lại, lỗi tải và nội dung bị loại vẫn được tính vào ngân sách tải.

```powershell
$api = 'http://127.0.0.1:8080/api'
$started = Invoke-RestMethod -Method Post "$api/crawler/start" -ContentType 'application/json' -Body '{"maxPages":500}'
```

Theo dõi crawler, chỉ mục và bản xuất trong cùng cửa sổ. Có thể nhấn `Ctrl+C` để thoát vòng theo dõi. Để yêu cầu dừng lượt thu thập, gửi `POST /api/crawler/stop`.

```powershell
function Watch-Crawl([string]$runId) {
    while ($true) {
        $crawl = Invoke-RestMethod "$api/crawler/status"
        if ($crawl.runId -ne $runId) { throw "Crawl đang hiển thị không còn là lượt $runId" }
        $index = Invoke-RestMethod "$api/index/status"
        Write-Host "$($crawl.state) $($crawl.pageFetchAttempts)/$($crawl.maxPages) lượt thử, $($crawl.pagesStored) lượt lưu, chỉ mục $($index.state), $($index.unindexedDocuments) tài liệu chờ"

        if ($crawl.state -in 'IDLE', 'STOPPED', 'FAILED') { return }
        if ($crawl.state -eq 'COMPLETED' -and -not $crawl.exportPending) { return }
        Start-Sleep -Seconds 5
    }
}
Watch-Crawl $started.runId
```

Khi lượt thử đã `COMPLETED` và bản xuất đã xong, gửi `{}` để bắt đầu lượt mới với ngân sách mặc định 30.000 lần thử tải. Có thể xem tiến độ qua **Crawler** và **Chỉ mục tìm kiếm** trong giao diện.

```powershell
$started = Invoke-RestMethod -Method Post "$api/crawler/start" -ContentType 'application/json' -Body '{}'
Watch-Crawl $started.runId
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
| `max-pages`                  | `30000`                | Fetch attempts per run, including redirects and retries |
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
| GET | `/api/index/status` | Trạng thái, số liệu gần nhất, thời điểm lấy mẫu và ID lượt thu thập đang chờ xuất |
| POST | `/api/index/pending` | Lập chỉ mục cho tài liệu mới hoặc có nội dung thay đổi |
| POST | `/api/index/rebuild` | Tạo lại chỉ mục từ toàn bộ tài liệu trong MongoDB |

Hai lệnh POST trả về HTTP 202 khi được tiếp nhận hoặc 409 nếu đang có tác vụ khác. Khi tạo lại chỉ mục, backend đọc tài liệu theo luồng, công bố một commit Lucene rồi cập nhật phiên bản tài liệu theo lô. Trong thời gian đó, người dùng có thể tìm trên commit đã lưu gần nhất. Khi khôi phục cơ sở dữ liệu vào thư mục Lucene trống, hệ thống sẽ tự lập chỉ mục lại. Nếu thư mục đã có chỉ mục của một cơ sở dữ liệu khác, hãy dùng `/api/index/rebuild`.

```powershell
$index = 'http://127.0.0.1:8080/api/index'
Invoke-RestMethod "$index/status"
# Cập nhật ngay các tài liệu đang chờ
Invoke-RestMethod -Method Post "$index/pending"
# Chỉ khi cần tạo lại toàn bộ chỉ mục
Invoke-RestMethod -Method Post "$index/rebuild"
```

## Document module

Module `document` chịu trách nhiệm làm sạch dữ liệu HTML thô thu được từ crawler, trích xuất siêu dữ liệu (`title`, `description`), chuẩn hóa văn bản, băm SHA-256 để chống trùng lặp dữ liệu, và quản lý lưu trữ / cập nhật `WebDocument` trong MongoDB.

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
     - Khi crawler gửi một URL đã có trong MongoDB, hệ thống so sánh `contentHash` mới với `contentHash` đã lưu.
     - **Nếu hash trùng nhau**: Nội dung trang không đổi -> Chỉ cập nhật `crawledAt`, `updatedAt`, giữ nguyên trạng thái `indexed` (tránh việc Lucene phải index lại vô ích).
     - **Nếu hash khác nhau**: Nội dung trang đã được cập nhật -> Cập nhật `title`, `description`, `cleanContent`, `contentHash`, `crawledAt`, `updatedAt` và đặt `indexed = false` để Indexer quét và cập nhật lại vào Lucene index.
   - **Chống trùng lặp theo Content**:
     - Cung cấp phương thức `findFirstByContentHash(contentHash)` để phát hiện trùng lặp nội dung giữa các URL khác nhau.

3. **`WebDocumentRepository` & `DocumentServiceImpl` (Spring Data MongoDB)**:
   - Lưu `WebDocument` vào collection `web_documents` với ID số và chỉ mục URL duy nhất.
   - Hỗ trợ các thao tác CRUD, phân trang, đếm tài liệu đã/chưa index.
   - Sau khi Lucene lưu thành công, `markIndexed` kiểm tra ID và thời điểm cập nhật của từng tài liệu. Nếu crawler đã lưu phiên bản mới hơn, tài liệu vẫn nằm trong hàng đợi.

### Document REST API

| Method | Path | Description |
|--------|------|-------------|
| `GET`  | `/api/documents` | Lấy danh sách WebDocument đã lưu trong MongoDB (phân trang: `page`, `size`) |
| `GET`  | `/api/documents/{id}` | Lấy thông tin chi tiết một WebDocument theo ID |
| `GET`  | `/api/documents/stats` | Thống kê số lượng, trạng thái chỉ mục và dung lượng nội dung sạch (byte UTF-8) cho toàn kho và số lượng, dung lượng theo tên miền |
| `POST` | `/api/documents/clean` | Thử nghiệm làm sạch HTML và xem mã băm SHA-256 trực tiếp (không lưu DB) |

## Bộ Contract dùng chung (`feature/common`)

1. **Tài liệu Web (`crawler` → `document` → `indexer`)**:
   - `RawCrawledPage`: dữ liệu HTML thô crawler thu được.
   - `WebDocument` & `DocumentService`: tài liệu đã làm sạch, chống trùng và giao diện lưu/đọc từ MongoDB.
2. **Tiếng Việt & Trường Lucene (`nlp` → `indexer` & `search`)**:
   - `LuceneFields`: hằng số tên trường Lucene (`id`, `url`, `subdomain`, `title`, `description`, `content`, `crawledAt`).
   - `VietnameseNlpService` & `VietnameseAnalyzer`: bean Lucene Analyzer dùng chung khi đánh index và tìm kiếm.
3. **Indexer & Search DTO (`indexer` ↔ `search`)**:
   - `IndexerService`: giao diện đánh index đơn lẻ, theo lô và `reindexAll()`.
   - `SearchRequest`, `SearchHitDto`, `SearchResponse`, `SearchService`: hợp đồng đầu vào/đầu ra cho API tìm kiếm.
