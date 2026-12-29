const input = document.getElementById('queryInput');
document.getElementById('clear').onclick = () => {
    input.value = '';
    input.dispatchEvent(new Event('input'));
    input.focus();
};

const Speech = window.SpeechRecognition || window.webkitSpeechRecognition;
if (Speech) {
    const voice = document.getElementById('voice');
    const recognition = new Speech();
    recognition.lang = 'vi-VN';
    voice.hidden = false;
    voice.onclick = () => {
        recognition.start();
        voice.disabled = true;
        document.getElementById('error').textContent = 'Đang nghe…';
    };
    recognition.onend = () => { voice.disabled = false; };
    recognition.onerror = () => {
        document.getElementById('error').textContent = 'Không nhận được giọng nói. Vui lòng kiểm tra micro.';
    };
    recognition.onresult = event => {
        input.value = event.results[0][0].transcript;
        input.form.requestSubmit();
    };
}
