(() => {
    const input = document.getElementById('queryInput');
    const list = document.getElementById('querySuggestions');
    const phrases = [
        'học phí', 'học phần', 'học bổng', 'học bổng sinh viên',
        'tuyển sinh', 'tuyển sinh đại học', 'quy chế tuyển sinh 2026',
        'lịch thi học kỳ', 'thư viện', 'tài khoản bạn đọc', 'tài nguyên số',
        'tài liệu theo học phần', 'đại học bách khoa hà nội', 'đoàn thanh niên',
        'chuyển sinh hoạt đoàn', 'báo cáo thường niên', 'ban giám đốc',
        'viện công nghệ năng lượng', 'nhận diện thương hiệu', 'BK Fintech Hackday'
    ];

    function fold(text) {
        return text.trim().toLowerCase().normalize('NFD').replace(/\p{M}/gu, '')
            .replace(/đ/g, 'd').replace(/\s+/g, ' ');
    }

    function closeList() {
        list.hidden = true;
        input.setAttribute('aria-expanded', 'false');
        input.removeAttribute('aria-activedescendant');
    }

    input.addEventListener('input', () => {
        closeList();
        list.replaceChildren();
        const prefix = fold(input.value);
        if (!prefix) return;
        const matches = phrases.filter(phrase => fold(phrase).startsWith(prefix)).slice(0, 5);
        for (const phrase of matches) {
            const option = document.createElement('li');
            option.id = 'suggestion-' + list.childElementCount;
            option.setAttribute('role', 'option');
            option.textContent = phrase;
            list.append(option);
        }
        list.hidden = matches.length === 0;
        input.setAttribute('aria-expanded', String(!list.hidden));
    });

    function choose(option) {
        input.value = option.textContent;
        input.form.requestSubmit();
    }

    input.addEventListener('keydown', event => {
        if (list.hidden || event.isComposing || event.keyCode === 229) return;
        const current = list.querySelector('[aria-selected="true"]');
        switch (event.key) {
            case 'ArrowDown':
            case 'ArrowUp': {
                const next = event.key === 'ArrowDown'
                    ? current?.nextElementSibling || list.firstElementChild
                    : current?.previousElementSibling || list.lastElementChild;
                current?.removeAttribute('aria-selected');
                next.setAttribute('aria-selected', 'true');
                input.setAttribute('aria-activedescendant', next.id);
                break;
            }
            case 'Enter':
                if (!current) return;
                choose(current);
                break;
            case 'Escape':
                closeList();
                break;
            default:
                return;
        }
        event.preventDefault();
    });

    // Keep focus in the input until the clicked option has been submitted.
    list.addEventListener('mousedown', event => event.preventDefault());
    list.addEventListener('click', event => {
        if (event.target.matches('[role="option"]')) choose(event.target);
    });
    input.addEventListener('blur', closeList);
    input.form.addEventListener('submit', closeList);
})();
