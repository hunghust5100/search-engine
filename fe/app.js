'use strict';

const $ = id => document.getElementById(id);
const params = new URLSearchParams(location.search);
const admin = document.body.hasAttribute('data-admin');
const views = ['documents', 'document', 'clean', 'crawler', 'domains', 'index', 'settings'];
const view = admin && views.includes(params.get('view')) ? params.get('view') : 'search';
const query = params.get('q')?.trim() || '';
const page = Math.max(0, parseInt(params.get('page'), 10) || 0);
const defaultBase = location.protocol === 'file:' ? 'http://localhost:8080' : location.origin;
const base = localStorage.getItem('hust.api') || defaultBase;
const count = n => n.toLocaleString('vi-VN');
const date = value => value ? new Date(value).toLocaleString('vi-VN') : 'Chưa có';
const states = {
    IDLE: 'Sẵn sàng', RUNNING: 'Đang thu thập', STOPPING: 'Đang dừng', STOPPED: 'Đã dừng',
    COMPLETED: 'Đã hoàn thành', FAILED: 'Thất bại', INDEXING: 'Đang lập chỉ mục',
    REBUILDING: 'Đang tạo lại chỉ mục', EXPORTING: 'Đang xuất dữ liệu', EXPORT_FAILED: 'Xuất dữ liệu thất bại'
};

async function api(path, method = 'GET', data) {
    const options = { method, signal: AbortSignal.timeout(30000) };
    if (data) {
        options.headers = { 'Content-Type': 'application/json' };
        options.body = JSON.stringify(data);
    }
    let response;
    try {
        response = await fetch(base + '/api/' + path, options);
    } catch {
        throw new Error('Không nhận được phản hồi. Vui lòng kiểm tra kết nối và thử lại.');
    }
    const body = await response.json().catch(() => null);
    if (!response.ok) {
        throw new Error(body?.message || (response.status === 409
            ? 'Máy chủ đang bận. Hãy thử lại sau.' : 'Yêu cầu thất bại (HTTP ' + response.status + ').'));
    }
    if (!body) throw new Error('Phản hồi không hợp lệ. Kiểm tra địa chỉ máy chủ trong Cài đặt.');
    return body;
}

function showError(error) {
    $('error').textContent = error.message;
}

function element(tag, text = '') {
    const node = document.createElement(tag);
    node.textContent = text;
    return node;
}

function link(text, url) {
    const a = element('a', text);
    if (/^https?:\/\//i.test(url) || url.startsWith('?')) a.href = url;
    return a;
}

function fields(values) {
    const list = element('dl');
    for (const [label, value] of Object.entries(values)) {
        const text = Array.isArray(value) ? value.join(', ') : value;
        list.append(element('dt', label), element('dd', text === '' || text == null ? 'Không có' : text));
    }
    return list;
}

function paginate(totalPages) {
    if (totalPages <= 1 && !page) return;
    function pageLink(label, number) {
        const next = new URLSearchParams(params);
        next.set('page', number);
        return link(label, '?' + next);
    }
    if (page) $('pages').append(pageLink('Trang trước', page - 1));
    $('pages').append(element('span', 'Trang ' + (page + 1) + ' / ' + totalPages));
    if (page + 1 < totalPages) $('pages').append(pageLink('Trang sau', page + 1));
}

function result(hit) {
    const article = element('article');
    const title = element('h2');
    title.append(link(hit.title || hit.url, hit.url));
    const snippet = element('p');
    // Only the Lucene highlight delimiters carry formatting.
    const text = hit.snippet || hit.description || '';
    text.split(/<mark>(.*?)<\/mark>/gs).forEach((part, i) => {
        snippet.append(i % 2 ? element('mark', part) : part);
    });
    article.append(element('small', hit.url), title, snippet);
    const info = element('details');
    info.append(element('summary', 'Thông tin kết quả'), fields({
        'Tên miền': hit.subdomain, 'Điểm xếp hạng': hit.score, 'Thu thập lúc': date(hit.crawledAt)
    }));
    article.append(info);
    return article;
}

function setupSearchOptions(form) {
    form.elements.subdomain.value = params.get('subdomain') || '';
    form.elements.size.value = params.get('size') || '10';
    if (!form.elements.size.value) form.elements.size.value = '10';
    function toggleFilters(open) {
        $('filters').hidden = !open;
        $('toggle').setAttribute('aria-expanded', String(open));
        $('toggle').textContent = open ? 'Ẩn bộ lọc' : 'Bộ lọc';
    }
    toggleFilters(Boolean(form.elements.subdomain.value) || form.elements.size.value !== '10');
    $('toggle').onclick = () => toggleFilters($('filters').hidden);
    $('topics').onclick = event => {
        if (!event.target.matches('button')) return;
        $('queryInput').value = event.target.textContent;
        form.requestSubmit();
    };
}

async function search() {
    const form = $('searchForm');
    const home = !query;
    document.body.classList.toggle('home', home);
    $('search').querySelector('h1').hidden = !home;
    $('queryInput').value = query;
    if (admin) setupSearchOptions(form);
    if (home) {
        $('queryInput').focus();
        return;
    }
    document.title = query + ' - Matrix Search';
    const request = { q: query, subdomain: form.elements.subdomain?.value.trim() || '', page, size: Number(form.elements.size?.value || 10) };
    $('searchMeta').textContent = 'Đang tìm kiếm...';
    if (admin) api('index/status').then(s => {
        if (s.state !== 'IDLE' || s.unindexedDocuments) {
            $('indexNotice').textContent = (s.state === 'IDLE' ? '' : states[s.state] + '. ') + count(s.unindexedDocuments) + ' tài liệu đang chờ lập chỉ mục.';
        }
    }).catch(() => {}); // Search can still succeed without index status.
    let data;
    try {
        data = request.q.length > 500
            ? await api('search', 'POST', request)
            : await api('search?' + new URLSearchParams(request));
    } finally {
        $('searchMeta').textContent = '';
    }
    if (params.get("lucky") === "1" && form.elements.lucky && /^https?:\/\//i.test(data.hits[0]?.url)) {
        location.replace(data.hits[0].url);
        return;
    }
    if (data.suggestedQuery) {
        const corrected = new URLSearchParams({ ...request, q: data.suggestedQuery, page: 0 });
        $('suggestion').append('Có phải bạn muốn tìm: ', link(data.suggestedQuery, '?' + corrected));
    }
    $('searchMeta').textContent = data.hits.length
        ? count(data.totalHits) + ' kết quả trong ' + data.tookMs + ' ms'
        : 'Không có kết quả trên trang này. ' + (request.subdomain ? 'Thử bỏ bộ lọc tên miền.' : 'Thử từ khóa khác.');
    $('results').replaceChildren(...data.hits.map(result));
    paginate(Math.ceil(data.totalHits / data.size));
}

function formatBytes(bytes) {
    const units = ['B', 'KB', 'MB', 'GB', 'TB'];
    let unit = 0;
    while (bytes >= 1000 && unit < units.length - 1) {
        bytes /= 1000;
        unit++;
    }
    return bytes.toLocaleString('vi-VN', { maximumFractionDigits: 2 }) + ' ' + units[unit];
}

async function documents() {
    api('documents/stats').then(s => {
        $('stats').textContent = count(s.totalDocuments) + ' tài liệu, ' + count(s.indexedDocuments)
            + ' đã lập chỉ mục, ' + count(s.unindexedDocuments) + ' đang chờ. Tổng dung lượng ' + formatBytes(s.contentBytes) + '.';
        if (!s.domains.length) return;
        $('domainSummary').textContent = 'Thống kê theo tên miền (' + count(s.domains.length) + ')';
        for (const domain of s.domains) {
            const row = element('tr');
            row.append(element('td', domain.subdomain), element('td', count(domain.documents)),
                element('td', formatBytes(domain.contentBytes)));
            $('domainRows').append(row);
        }
        $('domainStats').hidden = false;
    }).catch(error => {
        $('stats').textContent = '';
        showError(error);
    });
    $('docs').textContent = 'Đang tải tài liệu...';
    const data = await api('documents?page=' + page + '&size=20').finally(() => $('docs').replaceChildren());
    if (!data.content.length) $('docs').textContent = 'Trang này chưa có tài liệu.';
    for (const doc of data.content) {
        const article = element('article');
        const title = element('h2');
        title.append(link(doc.title || doc.url, '?view=document&id=' + doc.id));
        article.append(element('small', 'Mã ' + doc.id + ' / ' + doc.subdomain + ' / ' + formatBytes(doc.contentBytes) + (doc.indexed ? ' / Đã lập chỉ mục' : ' / Đang chờ')),
            title, element('p', doc.cleanContentPreview || doc.description));
        $('docs').append(article);
    }
    paginate(data.totalPages);
}

function displayDocument(target, doc) {
    const content = element('p', doc.cleanContent);
    content.className = 'content';
    const values = doc.id ? {
        'Mã tài liệu': doc.id, 'Tên miền': doc.subdomain,
        'Dung lượng nội dung': formatBytes(new TextEncoder().encode(doc.cleanContent || '').length),
        'Chỉ mục': doc.indexed ? 'Đã lập' : 'Đang chờ',
        'Thu thập lúc': date(doc.crawledAt), 'Cập nhật lúc': date(doc.updatedAt)
    } : {};
    target.replaceChildren(element('h2', doc.title || 'Chưa có tiêu đề'), link(doc.url, doc.url || ''),
        fields({ ...values, 'Mô tả': doc.description, 'Số ký tự': doc.contentLength ?? doc.cleanContent?.length,
            'SHA-256': doc.contentHash }), content);
}

function preview() {
    $('preview').onsubmit = async event => {
        event.preventDefault();
        const button = event.submitter;
        button.disabled = true;
        $('error').replaceChildren();
        $('cleaned').textContent = 'Đang xử lý...';
        try {
            const data = Object.fromEntries(new FormData(event.target));
            displayDocument($('cleaned'), await api('documents/clean', 'POST', data));
        } catch (error) {
            $('cleaned').replaceChildren();
            showError(error);
        } finally {
            button.disabled = false;
        }
    };
}

async function domains() {
    const refresh = $('domains').querySelector('.refresh');
    refresh.onclick = () => domains().catch(showError);
    refresh.disabled = true;
    $('error').replaceChildren();
    $('domainCount').textContent = 'Đang tải...';
    const hosts = await api('crawler/domains').finally(() => {
        refresh.disabled = false;
        $('domainCount').replaceChildren();
    });
    const labels = {
        UNKNOWN: 'Chưa xác định', AVAILABLE: 'Truy cập được', HTTP_ERROR: 'Lỗi HTTP',
        UNREACHABLE: 'Không thể truy cập', RATE_LIMITED: 'Bị giới hạn',
        SUITABLE: 'Phù hợp', UNSUITABLE: 'Không phù hợp'
    };
    function filter() {
        const term = $('hostFilter').value.trim().toLowerCase();
        const matches = hosts.filter(h => h.host.toLowerCase().includes(term));
        $('domainCount').textContent = count(matches.length) + ' tên miền';
        $('hosts').replaceChildren();
        for (const h of matches) {
            const item = element('details');
            item.append(element('summary', h.host + ' / ' + labels[h.availability]));
            item.ontoggle = () => {
                if (!item.open || item.childElementCount > 1) return;
                item.append(fields({
                    'Phát hiện': date(h.firstDiscoveredAt), 'Kiểm tra': date(h.lastCheckedAt),
                    'Kết quả gần nhất': h.lastOutcome, 'Mã HTTP': h.lastHttpStatus,
                    'Kiểm tra kết nối': date(h.lastAvailabilityAt), 'Tải thành công': date(h.lastSuccessfulFetchAt),
                    'Lưu tài liệu': date(h.lastStoredDocumentAt), 'Đánh giá': labels[h.suitability],
                    'Thời điểm đánh giá': date(h.suitabilityCheckedAt),
                    'Mẫu hữu ích': h.usefulSampleCount + ' / ' + h.qualitySampleCount,
                    ...h.outcomeCounts
                }));
            };
            $('hosts').append(item);
        }
    }
    $('hostFilter').oninput = filter;
    filter();
}

function showCrawl(s) {
    const active = ['RUNNING', 'STOPPING'].includes(s.state);
    const indexing = Boolean(s.indexerState) && s.indexerState !== 'IDLE';
    const unindexed = s.unindexedDocuments > 0;
    const waitingSnapshot = s.state === 'COMPLETED' && !s.snapshotReady;
    const finishing = indexing || unindexed || s.exportPending || waitingSnapshot;
    $('start').disabled = active || finishing;
    $('stop').disabled = s.state !== 'RUNNING';
    $('resume').disabled = active || s.exportPending || indexing || unindexed || !s.resumable;
    const pending = [];
    if (indexing) pending.push(states[s.indexerState] || s.indexerState);
    if (unindexed) pending.push(count(s.unindexedDocuments) + ' tài liệu chờ lập chỉ mục');
    if (s.exportPending || waitingSnapshot) pending.push('đang xuất bản dữ liệu');
    $('crawlState').textContent = states[s.state] + '. Đã tải ' + count(s.pagesCrawled)
        + ' trang, lưu ' + count(s.pagesStored) + ' trang, lỗi tải ' + count(s.pagesFailed) + '.'
        + (pending.length ? ' Chờ hoàn tất: ' + pending.join(', ') + '.' : '');
    $('session').replaceChildren(fields({
        'Mã phiên': s.runId, 'Thông báo': s.message, 'Bắt đầu': date(s.startedAt), 'Kết thúc': date(s.finishedAt),
        'URL bắt đầu': s.seedUrls, 'Cho phép': s.allowedHosts, 'Bị chặn': s.blockedHosts,
        'Lần thử tải / giới hạn': count(s.pageFetchAttempts) + ' / ' + count(s.maxPages), 'Độ sâu': s.maxDepth, 'Số luồng': s.threads,
        'Lần thử bị gián đoạn': s.interruptedFetchAttempts,
        'Lượt hoãn': s.pageRequestsBackedOff, 'Bỏ qua nội dung': s.pagesSkippedContent,
        'Lỗi lưu': s.pagesFailedPersistence, 'URL phát hiện': s.urlsDiscovered, 'URL đang chờ': s.urlsQueued,
        'Bị robots.txt chặn': s.urlsSkippedRobots, 'URL không phù hợp': s.urlsSkippedUnsuitable
    }));
}

function showIndex(s) {
    const busy = ['INDEXING', 'REBUILDING', 'EXPORTING'].includes(s.state);
    $('pending').disabled = busy;
    $('rebuild').disabled = busy;
    $('indexState').textContent = states[s.state];
    $('indexDetails').replaceChildren(fields({
        'Tổng số tài liệu': count(s.totalDocuments), 'Đã lập chỉ mục': count(s.indexedDocuments),
        'Đang chờ': count(s.unindexedDocuments), 'Hoàn thành gần nhất': date(s.lastCompletedAt),
        'Chờ xuất dữ liệu': s.exportPending ? 'Có' : 'Không', 'Phiên chờ xuất': s.exportRunId,
        'Số liệu được cập nhật lúc': date(s.countsAt)
    }));
}

function crawlOptions(form) {
    const data = {};
    for (const name of ['maxPages', 'maxDepth', 'threads']) {
        const value = form.elements[name].value;
        if (value) data[name] = Number(value);
    }
    for (const name of ['seedUrls', 'allowedHosts', 'blockedHosts']) {
        const input = form.elements[name];
        const items = input.value.split(/[,\s]+/).filter(Boolean);
        if (input.disabled) data[name] = [];
        else if (items.length) data[name] = items;
    }
    return data;
}

function monitor() {
    const crawler = view === 'crawler';
    const refresh = $(view).querySelector('.refresh');
    const actions = crawler ? ['start', 'stop', 'resume'] : ['pending', 'rebuild'];
    let timer;
    let sending = false;
    let version = 0;

    async function update(action = 'status', data) {
        if (sending) return;
        clearTimeout(timer);
        const current = ++version;
        sending = action !== 'status';
        refresh.disabled = true;
        if (sending) actions.forEach(id => $(id).disabled = true);
        try {
            const status = await api(view + '/' + action, sending ? 'POST' : 'GET', data);
            if (current !== version) return;
            if (crawler) showCrawl(status);
            else showIndex(status);
            if ($('error').dataset.source === 'status') $('error').replaceChildren();
        } catch (error) {
            if (current !== version) return;
            $('error').dataset.source = action;
            showError(error);
        } finally {
            if (current === version) {
                sending = false;
                refresh.disabled = false;
                timer = setTimeout(update, 4000);
            }
        }
    }

    refresh.onclick = () => {
        $('error').replaceChildren();
        update();
    };
    for (const action of actions) {
        if (action === 'start') continue;
        $(action).onclick = () => {
            if (action === 'rebuild' && !confirm('Tạo lại chỉ mục cho toàn bộ tài liệu?')) return;
            $('error').replaceChildren();
            update(action);
        };
    }
    if (crawler) {
        const form = $('crawlForm');
        for (const [check, name] of [['clearAllowed', 'allowedHosts'], ['clearBlocked', 'blockedHosts']]) {
            form.elements[check].onchange = event => form.elements[name].disabled = event.target.checked;
        }
        form.onsubmit = event => {
            event.preventDefault();
            if ($('start').disabled) return;
            if (!$('resume').disabled && !confirm('Bắt đầu phiên mới sẽ thay thế phiên có thể tiếp tục. Bạn muốn bắt đầu?')) return;
            $('error').replaceChildren();
            update('start', crawlOptions(form));
        };
    }
    update();
}

function settings() {
    $('apiBase').value = base;
    $('reset').onclick = () => $('apiBase').value = defaultBase;
    $('config').onsubmit = event => {
        event.preventDefault();
        const url = $('apiBase').value.trim().replace(/\/+$/, '');
        if (url === defaultBase) localStorage.removeItem('hust.api');
        else localStorage.setItem('hust.api', url);
        location.href = '?';
    };
}

async function init() {
    $(view).hidden = false;
    document.querySelector('header').hidden = !admin && !query;
    document.querySelector('header .brand').hidden = view === 'search' && !query;
    if (admin) $('swagger').href = base + '/swagger-ui.html';
    if (view !== 'search') {
        document.title = $(view).querySelector('h1').textContent + ' - Matrix Search';
        const active = ['clean', 'document'].includes(view) ? 'documents' : view;
        document.querySelector('a[href="?view=' + active + '"]').setAttribute('aria-current', 'page');
    }
    switch (view) {
        case 'search': return search();
        case 'documents': return documents();
        case 'document': {
            const id = params.get('id');
            if (!/^\d+$/.test(id)) throw new Error('Mã tài liệu không hợp lệ.');
            displayDocument($('detail'), await api('documents/' + id));
            break;
        }
        case 'clean': return preview();
        case 'domains': return domains();
        case 'crawler':
        case 'index': return monitor();
        case 'settings': return settings();
    }
}

init().catch(showError);
