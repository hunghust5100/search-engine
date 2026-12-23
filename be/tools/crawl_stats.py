"""Read-only crawler statistics. Run python be/tools/crawl_stats.py --help."""
import argparse
import json
import math
import os
from pathlib import Path
import sqlite3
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


def collect(db, path, add):
    run = db.execute("SELECT * FROM crawl_runs ORDER BY run_number DESC LIMIT 1").fetchone()
    if not run:
        raise ValueError("Chưa có phiên crawl trong tệp này.")
    rid = run["run_id"]
    ended = run["finished_at"]
    duration = (ended - run["started_at"]) / 1000 if ended else 0
    attempts, html, stored = (run[k] for k in ("attempts", "crawled", "stored"))
    states = dict(db.execute("SELECT state, COUNT(*) FROM crawl_urls WHERE run_id=? GROUP BY state", (rid,)))
    settings = [
        ("Phiên", rid), ("Trạng thái", run["state"]), ("Seed", run["seeds"]),
        ("Bắt đầu · giờ Việt Nam", stamp(run["started_at"])), ("Kết thúc", stamp(ended)),
        ("Worker / độ sâu tối đa", f"{run['threads']} / {run['max_depth']}"),
        ("Độ trễ / timeout (ms)", f"{run['delay_ms']} / {run['timeout_ms']}"),
        ("Robots / User-Agent", ("Bật" if run["respect_robots"] else "Tắt") + " · " + run["user_agent"]),
        ("Số mẫu / tỉ lệ tối thiểu", f"{run['minimum_quality_samples']} / " + pct(run["minimum_useful_ratio"], 1))]
    add("Phiên gần nhất", settings)
    counts = [
        ("URL đã ghi vào hàng đợi", run["discovered"]),
        *[(state, count) for state, count in sorted(states.items())],
        ("Lượt thử / ngân sách", f"{fmt(attempts)} / {fmt(run['max_pages'])}"),
        ("HTML hợp lệ", html), ("Thất bại", run["failed"]),
        ("Bị giới hạn tần suất", run["backed_off"]), ("Bỏ qua ở bước robots", run["robots_skipped"]),
        ("Bỏ qua do host", run["unsuitable_skipped"]), ("Bỏ do nội dung", run["content_skipped"]),
        ("Lượt lưu", stored), ("Lỗi ghi", run["persistence_failed"])]
    add("Kết quả crawl", counts)
    rates = [("Dùng ngân sách", pct(attempts,run["max_pages"])), ("HTML / lượt thử", pct(html,attempts)),
             ("Lỗi / lượt thử", pct(run["failed"],attempts)), ("Lưu / lượt thử", pct(stored,attempts)),
             ("Lưu / HTML", pct(stored,html)), ("Loại / HTML", pct(run["content_skipped"],html))]
    if duration > 0:
        rates += [("Thời gian phiên", str(timedelta(seconds=round(duration)))),
                  ("Lượt thử / giây", f"{attempts/duration:.2f}"), ("HTML / giây", f"{html/duration:.2f}"),
                  ("Lượt lưu / giây", f"{stored/duration:.2f}"), ("Lượt lưu / phút", f"{60*stored/duration:.2f}")]
    add("Hiệu suất phiên", rates)
    add("Theo độ sâu", list(db.execute("""SELECT depth, COUNT(*), SUM(state='DONE'), SUM(state='QUEUED'),
        SUM(state='FETCHING'), SUM(redirects>0) FROM crawl_urls WHERE run_id=? GROUP BY depth ORDER BY depth""", (rid,))),
        ("Sâu","URL","Xong","Chờ","Đang tải","Qua redirect"))
    add("Kết quả theo nguyên nhân", list(db.execute("""SELECT outcome, SUM(count) n FROM crawler_domain_outcomes
        GROUP BY outcome ORDER BY n DESC, outcome""")), ("Kết quả", "Lượt"))
    docs = db.execute("""SELECT COUNT(*) n, COUNT(DISTINCT url) urls, COUNT(DISTINCT subdomain) hosts,
        COUNT(DISTINCT content_hash) hashes, COUNT(content_hash) hashed, SUM(indexed) idx,
        SUM(subdomain=?) root_docs, SUM(TRIM(COALESCE(title,''))='') no_title,
        SUM(TRIM(COALESCE(description,''))='') no_desc FROM web_documents""", (run["domain_suffix"],)).fetchone()
    n, indexed = docs["n"], docs["idx"] or 0
    groups, copies = db.execute("""SELECT COUNT(*), COALESCE(SUM(c),0) FROM
        (SELECT COUNT(*) c FROM web_documents WHERE content_hash IS NOT NULL GROUP BY content_hash HAVING COUNT(*)>1)""").fetchone()
    add("Kho tài liệu · toàn bộ SQLite", [
        ("Tài liệu", n), ("URL phân biệt", docs["urls"]), ("Host có tài liệu", docs["hosts"]),
        ("Tài liệu miền gốc", docs["root_docs"] or 0), ("Có cờ indexed", indexed), ("Chờ lập chỉ mục", n-indexed),
        ("Tỉ lệ đã đánh dấu", pct(indexed,n)), ("Thiếu tiêu đề", docs["no_title"] or 0),
        ("Thiếu mô tả", docs["no_desc"] or 0), ("Hash phần thân phân biệt", docs["hashes"]),
        ("Nhóm có cùng hash", groups), ("Bản thuộc nhóm lặp", copies),
        ("Bản dư nếu giữ 1 / hash", docs["hashed"]-docs["hashes"])])
    lengths = [r[0] for r in db.execute("SELECT length(COALESCE(clean_content,'')) FROM web_documents ORDER BY 1")]
    content = [("Tệp SQLite chính", mib(path.stat().st_size)), ("Tổng ký tự sạch",sum(lengths))]
    csv = path.with_name("documents.csv")
    if csv.is_file():
        content.append(("Tệp documents.csv cùng thư mục", mib(csv.stat().st_size)))
    if lengths:
        content += [("Ngắn nhất", lengths[0]), ("Trung bình", round(statistics.mean(lengths))),
                    ("Trung vị", statistics.median(lengths)), ("P95", p95(lengths)), ("Dài nhất", lengths[-1])]
    add("Dung lượng và độ dài", content)
    hosts, success = db.execute("SELECT COUNT(*), COUNT(last_successful_fetch_at) FROM crawler_domains").fetchone()
    add("Phát hiện host · cả kho", [("Phát hiện",hosts), ("Từng tải thành công",success),
        ("Có tài liệu",docs["hosts"]), ("Miền con có tài liệu",docs["hosts"]-int(bool(docs["root_docs"])))])
    add("Khả năng truy cập gần nhất", list(db.execute("SELECT availability,COUNT(*) FROM crawler_domains GROUP BY availability ORDER BY 2 DESC")), ("Trạng thái","Host"))
    add("Mức phù hợp và tài liệu", list(db.execute("""SELECT d.suitability, COUNT(DISTINCT d.host),
        COUNT(DISTINCT w.subdomain), COUNT(w.id) FROM crawler_domains d LEFT JOIN web_documents w ON d.host=w.subdomain
        GROUP BY d.suitability ORDER BY 4 DESC""")), ("Đánh giá","Host","Có tài liệu","Tài liệu"))
    add("Host có nhiều tài liệu nhất", list(db.execute("""SELECT subdomain, COUNT(*) c, ROUND(AVG(length(clean_content)))
        FROM web_documents GROUP BY subdomain ORDER BY c DESC,subdomain LIMIT 10""")), ("Host","Tài liệu","Ký tự TB"))
    add("Tất cả host", list(db.execute("""SELECT d.host, d.availability, d.suitability, d.last_http_status,
        d.last_outcome, COUNT(w.id) n FROM crawler_domains d LEFT JOIN web_documents w ON d.host=w.subdomain
        GROUP BY d.host ORDER BY n DESC, d.host""")), ("Host","Truy cập","Phù hợp","HTTP cuối","Kết quả cuối","Tài liệu"), detail=True)
    return [(fmt(attempts), "lượt thử"), (fmt(html), "trang HTML"), (fmt(stored), "lượt lưu"), (fmt(docs["hosts"]), "host có tài liệu")]


def lucene(add):
    jar = Path.home()/".m2/repository/org/apache/lucene/lucene-core/10.6.0/lucene-core-10.6.0.jar"
    directory = BE/"data/lucene-index"
    if not jar.is_file() or not directory.is_dir():
        raise ValueError("Cần Lucene 10.6.0 trong Maven cache và be/data/lucene-index.")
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
    parser = argparse.ArgumentParser(description="HUST · thống kê chỉ đọc từ SQLite, Lucene và API tìm kiếm")
    parser.add_argument("--db", type=Path, default=BE/"data/snapshots/hust_search.sqlite")
    parser.add_argument("--html", type=Path, help="Xuất báo cáo .html độc lập")
    parser.add_argument("--hosts", action="store_true", help="In toàn bộ host ra terminal")
    parser.add_argument("--lucene", action="store_true", help="Đọc chỉ mục bằng JDK 25 và Maven cache")
    parser.add_argument("--search", action="store_true", help="Đo 30 GET /api/search trên localhost, gồm 5 lần làm nóng")
    args = parser.parse_args()
    path = args.db.resolve(strict=True)
    if args.html and (args.html.suffix.lower() != ".html" or args.html.resolve() == path):
        parser.error("Chọn tệp .html riêng cho báo cáo")
    sections = []
    def add(title, rows, labels=("Chỉ số","Giá trị"), *, detail=False):
        sections.append((title, rows, labels, detail))
    with sqlite3.connect(path.as_uri()+"?mode=ro", uri=True) as db:
        db.row_factory = sqlite3.Row
        db.execute("BEGIN")
        cards = collect(db, path, add)
    db.close()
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
    main()
