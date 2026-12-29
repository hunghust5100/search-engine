"""Read-only crawler statistics. Run python be/tools/crawl_stats.py --help."""
import argparse
import json
import math
import os
from collections import Counter, defaultdict
from pathlib import Path
import statistics
import subprocess
import sys
import time
from datetime import datetime, timedelta, timezone
from html import escape
from urllib.parse import urlencode
from urllib.request import build_opener, ProxyHandler

BE = Path(__file__).resolve().parents[1]
VN = timezone(timedelta(hours=7))


def fmt(n):
    return f"{n:,}".replace(",", ".") if isinstance(n, int) else str(n)


def pct(n, total):
    return f"{100*n/total:.2f}%" if total else "—"


def stamp(ms):
    return datetime.fromtimestamp(ms/1000, VN).strftime("%d/%m/%Y %H:%M:%S") if ms else "—"


def p95(values):
    return sorted(values)[math.ceil(.95 * len(values)) - 1] if values else 0


def mib(n):
    return f"{n / (1024**2):.2f} MiB"


def bson_value(obj):
    if len(obj) == 1:
        key, value = next(iter(obj.items()))
        if key in ("$numberInt", "$numberLong"):
            return int(value)
        if key == "$numberDouble":
            return float(value)
        if key == "$date":
            return value
    return obj


def records(snapshot, collection):
    with (snapshot / f"{collection}.jsonl").open(encoding="utf-8") as source:
        for line in source:
            if line.strip():
                yield json.loads(line, object_hook=bson_value)


def latest_snapshot():
    snapshots = BE / "data/mongo-snapshots"
    def published_at(snapshot):
        manifest = snapshot / "snapshot.json"
        return (manifest if manifest.is_file() else snapshot).stat().st_mtime_ns
    return max((entry for entry in snapshots.glob("crawl-*") if entry.is_dir()),
               key=published_at, default=None)


def collect(path, add):
    run = max(records(path, "crawl_runs"), key=lambda row: row["runNumber"], default=None)
    if not run:
        raise ValueError("Bản xuất chưa có phiên thu thập.")
    rid = run["_id"]
    ended = run.get("finishedAt")
    duration = (ended - run["startedAt"]) / 1000 if ended else 0
    attempts, html, stored = (run[k] for k in ("attempts", "crawled", "stored"))
    states = Counter()
    depths = defaultdict(Counter)
    for url in records(path, "crawl_urls"):
        if url["runId"] == rid:
            state = url["state"]
            states[state] += 1
            depth = depths[url["depth"]]
            depth[state] += 1
            depth["total"] += 1
            depth["redirected"] += int(url.get("redirects", 0) > 0)
    settings = [
        ("Phiên", rid), ("Trạng thái", run["state"]), ("Seed", ", ".join(run["seeds"])),
        ("Bắt đầu · giờ Việt Nam", stamp(run["startedAt"])), ("Kết thúc", stamp(ended)),
        ("Worker / độ sâu tối đa", f"{run['threads']} / {run['maxDepth']}"),
        ("Độ trễ / timeout (ms)", f"{run['delayMs']} / {run['timeoutMs']}"),
        ("Robots / User-Agent", ("Bật" if run["respectRobots"] else "Tắt") + " · " + run["userAgent"]),
        ("Số mẫu / tỉ lệ tối thiểu", f"{run['minimumQualitySamples']} / " + pct(run["minimumUsefulRatio"], 1))]
    add("Phiên gần nhất", settings)
    counts = [
        ("URL đã ghi vào hàng đợi", run["discovered"]),
        *[(state, count) for state, count in sorted(states.items())],
        ("Lượt thử / ngân sách", f"{fmt(attempts)} / {fmt(run['maxPages'])}"),
        ("HTML hợp lệ", html), ("Thất bại", run["failed"]),
        ("Bị giới hạn tần suất", run["backedOff"]), ("Bỏ qua ở bước robots", run["robotsSkipped"]),
        ("Bỏ qua do host", run["unsuitableSkipped"]), ("Bỏ do nội dung", run["contentSkipped"]),
        ("Lượt lưu", stored), ("Lỗi ghi", run["persistenceFailed"])]
    add("Kết quả crawl", counts)
    rates = [("Dùng ngân sách", pct(attempts,run["maxPages"])), ("HTML / lượt thử", pct(html,attempts)),
             ("Lỗi / lượt thử", pct(run["failed"],attempts)), ("Lưu / lượt thử", pct(stored,attempts)),
             ("Lưu / HTML", pct(stored,html)), ("Loại / HTML", pct(run["contentSkipped"],html))]
    if duration > 0:
        rates += [("Thời gian phiên", str(timedelta(seconds=round(duration)))),
                  ("Lượt thử / giây", f"{attempts/duration:.2f}"), ("HTML / giây", f"{html/duration:.2f}"),
                  ("Lượt lưu / giây", f"{stored/duration:.2f}"), ("Lượt lưu / phút", f"{60*stored/duration:.2f}")]
    add("Hiệu suất phiên", rates)
    add("Theo độ sâu", [(depth, counts["total"], counts["DONE"], counts["QUEUED"], counts["FETCHING"],
                          counts["redirected"]) for depth, counts in sorted(depths.items())],
        ("Sâu", "URL", "Xong", "Chờ", "Đang tải", "Qua redirect"))

    urls = set()
    hashes = Counter()
    host_counts = Counter()
    host_lengths = Counter()
    lengths = []
    indexed = no_title = no_description = 0
    for doc in records(path, "web_documents"):
        urls.add(doc["url"])
        if doc.get("contentHash") is not None:
            hashes[doc["contentHash"]] += 1
        host = doc["subdomain"].strip().lower()
        length = len(doc.get("cleanContent") or "")
        host_counts[host] += 1
        host_lengths[host] += length
        lengths.append(length)
        indexed += int(doc.get("indexed") is True)
        no_title += int(not (doc.get("title") or "").strip())
        no_description += int(not (doc.get("description") or "").strip())
    lengths.sort()
    n = len(lengths)
    root_docs = host_counts[run["domainSuffix"]]
    repeated = [count for count in hashes.values() if count > 1]
    add("Kho tài liệu · toàn bộ MongoDB", [
        ("Tài liệu", n), ("URL phân biệt", len(urls)), ("Host có tài liệu", len(host_counts)),
        ("Tài liệu miền gốc", root_docs), ("Có cờ indexed", indexed), ("Chờ lập chỉ mục", n-indexed),
        ("Tỉ lệ đã đánh dấu", pct(indexed,n)), ("Thiếu tiêu đề", no_title),
        ("Thiếu mô tả", no_description), ("Hash phần thân phân biệt", len(hashes)),
        ("Nhóm có cùng hash", len(repeated)), ("Bản thuộc nhóm lặp", sum(repeated)),
        ("Bản dư nếu giữ 1 / hash", sum(repeated)-len(repeated))])
    snapshot_bytes = sum(file.stat().st_size for file in path.glob("*.jsonl"))
    content = [("Bản xuất MongoDB", mib(snapshot_bytes)), ("Tổng ký tự sạch", sum(lengths))]
    csv = path / "documents.csv"
    if csv.is_file():
        content.append(("Tệp documents.csv cùng thư mục", mib(csv.stat().st_size)))
    if lengths:
        content += [("Ngắn nhất", lengths[0]), ("Trung bình", round(statistics.mean(lengths))),
                    ("Trung vị", statistics.median(lengths)), ("P95", p95(lengths)), ("Dài nhất", lengths[-1])]
    add("Dung lượng và độ dài", content)
    outcomes = Counter()
    availability = Counter()
    suitability = defaultdict(Counter)
    hosts = []
    success = 0
    for domain in records(path, "crawler_domains"):
        host = domain["_id"]
        access = domain.get("availability", "UNKNOWN")
        quality = domain.get("suitability", "UNKNOWN")
        outcomes.update(domain.get("outcomeCounts", {}))
        availability[access] += 1
        suitability[quality]["hosts"] += 1
        suitability[quality]["with_docs"] += int(host_counts[host] > 0)
        suitability[quality]["docs"] += host_counts[host]
        success += int(domain.get("lastSuccessfulFetchAt") is not None)
        hosts.append((host, access, quality, domain.get("lastHttpStatus"), domain.get("lastOutcome"), host_counts[host]))
    add("Kết quả theo nguyên nhân", sorted(outcomes.items(), key=lambda row: (-row[1], row[0])), ("Kết quả", "Lượt"))
    add("Phát hiện host · cả kho", [("Phát hiện", len(hosts)), ("Từng tải thành công", success),
        ("Có tài liệu", len(host_counts)), ("Miền con có tài liệu", len(host_counts)-int(bool(root_docs)))])
    add("Khả năng truy cập gần nhất", availability.most_common(), ("Trạng thái", "Host"))
    quality_rows = [(quality, counts["hosts"], counts["with_docs"], counts["docs"])
                    for quality, counts in suitability.items()]
    add("Mức phù hợp và tài liệu", sorted(quality_rows, key=lambda row: (-row[3], row[0])),
        ("Đánh giá", "Host", "Có tài liệu", "Tài liệu"))
    leaders = sorted(host_counts.items(), key=lambda row: (-row[1], row[0]))[:10]
    add("Host có nhiều tài liệu nhất", [(host, count, round(host_lengths[host]/count)) for host, count in leaders],
        ("Host", "Tài liệu", "Ký tự TB"))
    add("Tất cả host", sorted(hosts, key=lambda row: (-row[5], row[0])),
        ("Host", "Truy cập", "Phù hợp", "HTTP cuối", "Kết quả cuối", "Tài liệu"), detail=True)
    return [(fmt(attempts), "lượt thử"), (fmt(html), "trang HTML"), (fmt(stored), "lượt lưu"),
            (fmt(len(host_counts)), "host có tài liệu")]


def lucene(add):
    jar = Path.home()/".m2/repository/org/apache/lucene/lucene-core/10.6.0/lucene-core-10.6.0.jar"
    directory = BE/"data/lucene-index-mongo"
    if not jar.is_file() or not directory.is_dir():
        raise ValueError("Cần Lucene 10.6.0 trong Maven cache và be/data/lucene-index-mongo.")
    java = os.environ.get("STATS_JAVA", "java")
    proc = subprocess.run([java, "-cp", str(jar), str(BE/"tools/IndexStats.java"), str(directory)],
                          capture_output=True, text=True, timeout=30)
    if proc.returncode:
        raise ValueError(proc.stderr[-500:])
    fields = []
    for line in proc.stdout.splitlines():
        parts = line.split("\t")
        if parts[0] == "INDEX":
            live, deleted, segments, size = map(int, parts[1:])
            add("Lucene · chỉ mục trên máy", [("Tài liệu còn hiệu lực",live), ("Đã xóa, còn trong segment",deleted),
                ("Segment",segments), ("Tệp của commit gần nhất",mib(size))])
        elif parts[0] == "FIELD":
            fields.append((parts[1], *map(int, parts[2:])))
    add("Chỉ mục ngược theo trường", fields, ("Trường","Tài liệu","Term riêng","Lượt term","Postings"))


def benchmark(add):
    queries = ["học bổng", "tuyển sinh đại học", "sinh viên", "học phí", "đại học bách khoa hà nội"]
    client = build_opener(ProxyHandler({}))
    def request(q):
        url = "http://127.0.0.1:8080/api/search?" + urlencode({"q":q,"page":0,"size":10})
        start = time.perf_counter()
        with client.open(url, timeout=10) as response:
            raw = response.read()
        elapsed = 1000*(time.perf_counter()-start)
        data = json.loads(raw)
        return data["totalHits"], data["tookMs"], elapsed
    samples = {q:[] for q in queries}
    for q in queries:
        request(q)
    for _ in range(5):
        for q in queries:
            samples[q].append(request(q))
    rows = []
    for q, values in list(samples.items()) + [("Tất cả",sum(samples.values(),[]))]:
        server = [v[1] for v in values]
        http = [v[2] for v in values]
        rows.append((q, len(values), values[-1][0] if q in samples else "—", statistics.median(server),
                     round(statistics.median(http),1),round(p95(http),1)))
    add("Tìm kiếm hiện tại · mili giây", rows, ("Truy vấn","Lượt","API hits","P50 server","P50 HTTP","P95 HTTP"))


STYLE = """
*{box-sizing:border-box}body{margin:0;background:#f3f5f5;color:#172e36;font:16px/1.42 'Segoe UI',sans-serif}
main{max-width:1090px;margin:auto;padding:34px 22px}h1{font-size:32px;margin:8px 0}h2,summary{font-size:19px;font-weight:650;margin:0 0 12px}summary{cursor:pointer}
header{color:#116961;font-weight:700;letter-spacing:1.3px}p{color:#4a6268;margin:8px 0;font-size:14px}
.stats,.grid{display:grid;gap:15px;grid-template-columns:repeat(4,minmax(0,1fr));margin:20px 0}
.stats div{background:#104d49;color:white;border-radius:10px;padding:15px 20px}.stats b{display:block;font-size:31px}
.grid{grid-template-columns:repeat(2,minmax(0,1fr));align-items:start}
section,details{background:white;padding:18px;border:1px solid #d6dede;border-radius:10px;overflow:auto}
.wide{grid-column:1/-1}table{border-collapse:collapse;width:100%;font-size:14px;font-variant-numeric:tabular-nums}
th,td{text-align:right;padding:6px;border-bottom:1px solid #e1e8e7}th{color:#15635f;background:#ecf5f2}
td:first-child,th:first-child{text-align:left}tr:hover{background:#f1f8f7}
@media(max-width:830px){.grid{display:block}.stats{grid-template-columns:1fr 1fr}section{margin:12px 0}}
@media print{body{background:white}main{padding:0}section{break-inside:avoid}tr{break-inside:avoid}.grid{display:block}.stats div{color:black}section{margin-bottom:10px}}
"""


def main():
    parser = argparse.ArgumentParser(description="HUST · thống kê từ bản xuất MongoDB, Lucene và API tìm kiếm")
    parser.add_argument("--snapshot", type=Path, help="Thư mục bản xuất MongoDB, mặc định dùng bản mới nhất")
    parser.add_argument("--html", type=Path, help="Xuất báo cáo .html độc lập")
    parser.add_argument("--hosts", action="store_true", help="In toàn bộ host ra terminal")
    parser.add_argument("--lucene", action="store_true", help="Đọc chỉ mục bằng JDK 25 và Maven cache")
    parser.add_argument("--search", action="store_true", help="Đo 30 GET /api/search trên localhost, gồm 5 lần làm nóng")
    args = parser.parse_args()
    snapshot = args.snapshot or latest_snapshot()
    if snapshot is None or not snapshot.is_dir():
        parser.error("Chọn thư mục bản xuất đã hoàn tất bằng --snapshot")
    path = snapshot.resolve()
    if args.html and args.html.suffix.lower() != ".html":
        parser.error("Chọn tệp .html riêng cho báo cáo")
    sections = []
    def add(title, rows, labels=("Chỉ số","Giá trị"), *, detail=False):
        sections.append((title, rows, labels, detail))
    try:
        cards = collect(path, add)
    except (OSError, ValueError, KeyError) as exc:
        parser.error(str(exc))
    errors = []
    for enabled, fn in [(args.lucene,lucene),(args.search,benchmark)]:
        if enabled:
            try:
                fn(add)
            except (OSError, ValueError, KeyError, subprocess.SubprocessError) as exc:
                errors.append(f"{fn.__name__} · {exc}")
                add("Không lấy được số liệu bổ sung",[(fn.__name__,str(exc))])
    now = datetime.now(VN).strftime("%d/%m/%Y %H:%M:%S")
    source = f"{path.parent.name}/{path.name} · Tạo lúc {now} (UTC+7)"
    print(source)
    tiles = "".join(f"<div><b>{n}</b>{label}</div>" for n,label in cards)
    output = [f'<!doctype html><html lang="vi"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>HUST · Thống kê</title><style>{STYLE}</style><main><header>HUST / TÌM KIẾM THÔNG TIN</header><h1>Dữ liệu thu thập và chỉ số kỹ thuật</h1><p>{escape(source)}</p><div class="stats">{tiles}</div><div class="grid">']
    # Put the optional live measurements before the large breakdowns.
    sections.sort(key=lambda s: 2 if s[-1] else 0 if s[0].startswith(("Phiên","Kết quả crawl","Hiệu suất","Kho tài liệu","Lucene","Chỉ mục","Tìm kiếm")) else 1)
    for title, rows, labels, detail in sections:
        tag, head = ("details","summary") if detail else ("section","h2")
        wide = "wide" if len(labels)>2 else ""
        output.append(f'<{tag} class="{wide}"><{head}>{escape(title)}</{head}><table>')
        show = not detail or args.hosts
        if show:
            print("\n"+title.upper())
        for i,row in enumerate([labels,*rows]):
            cells = [fmt(x) if x is not None else "—" for x in row]
            if show:
                print("  |  ".join(cells))
            cell = "th" if not i else "td"
            output.append("<tr>"+"".join(f"<{cell}>{escape(x)}</{cell}>" for x in cells)+"</tr>")
        output.append(f"</table></{tag}>")
    if args.html:
        args.html.write_text("".join(output)+"</div></main></html>", encoding="utf-8")
        print("\nHTML",args.html.resolve())
    if errors:
        sys.exit("\n".join(errors))


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    main()
