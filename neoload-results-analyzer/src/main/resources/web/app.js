/**
 * NeoLoad Results Analyzer — Simplified UI
 * Report HTML displayed by default, Claude AI as a prompt bar.
 */

// === Init ===
document.addEventListener('DOMContentLoaded', () => {
    loadReport();
    loadTheme();

    // Enter key triggers Claude
    document.getElementById('claudePrompt').addEventListener('keydown', (e) => {
        if (e.key === 'Enter') askClaude();
    });
});

// === Load the HTML report directly into the page ===
async function loadReport() {
    try {
        const resp = await fetch('/api/report');
        const html = await resp.text();

        // Inject report into an iframe (preserves its own CSS)
        const iframe = document.createElement('iframe');
        iframe.style.width = '100%';
        iframe.style.minHeight = '90vh';
        iframe.style.border = 'none';
        iframe.style.borderRadius = '0';

        const container = document.getElementById('reportContainer');
        container.innerHTML = '';
        container.appendChild(iframe);

        // Write the report HTML into the iframe
        iframe.contentDocument.open();
        iframe.contentDocument.write(html);
        iframe.contentDocument.close();

        // Auto-resize iframe to content height
        iframe.onload = () => {
            try {
                const h = iframe.contentDocument.body.scrollHeight;
                iframe.style.height = (h + 40) + 'px';
            } catch (e) {}
        };
        // Also resize after a short delay (fonts loading)
        setTimeout(() => {
            try {
                const h = iframe.contentDocument.body.scrollHeight;
                iframe.style.height = (h + 40) + 'px';
            } catch (e) {}
        }, 1000);

    } catch (e) {
        document.getElementById('reportContainer').innerHTML =
            '<div class="loading-full">Erreur de chargement du rapport: ' + e.message + '</div>';
    }
}

// === Theme toggle ===
function toggleTheme() {
    const html = document.documentElement;
    const current = html.getAttribute('data-theme');
    const next = current === 'dark' ? 'light' : 'dark';
    html.setAttribute('data-theme', next);
    document.getElementById('themeIcon').textContent = next === 'dark' ? '🌙' : '☀️';
    localStorage.setItem('theme', next);

    // Send theme to iframe (report)
    const iframe = document.querySelector('#reportContainer iframe');
    if (iframe && iframe.contentWindow) {
        iframe.contentWindow.postMessage({ theme: next }, '*');
    }
}

function loadTheme() {
    const saved = localStorage.getItem('theme');
    if (saved) {
        document.documentElement.setAttribute('data-theme', saved);
        document.getElementById('themeIcon').textContent = saved === 'dark' ? '🌙' : '☀️';
    }
}

// === Claude AI prompt ===
let isAsking = false;

async function askClaude() {
    const input = document.getElementById('claudePrompt');
    const prompt = input.value.trim();
    if (!prompt || isAsking) return;

    isAsking = true;
    const btn = document.getElementById('claudeBtn');
    btn.disabled = true;
    btn.textContent = 'Analyse...';

    const responseDiv = document.getElementById('claudeResponse');
    responseDiv.classList.add('open');
    responseDiv.innerHTML = '<div class="loading-indicator">Claude analyse vos résultats...</div>';

    let fullText = '';

    try {
        const resp = await fetch('/api/analyze', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ type: 'custom', prompt: prompt })
        });

        const reader = resp.body.getReader();
        const decoder = new TextDecoder();
        let buffer = '';

        responseDiv.innerHTML = '';

        while (true) {
            const { done, value } = await reader.read();
            if (done) break;

            buffer += decoder.decode(value, { stream: true });
            const lines = buffer.split('\n');
            buffer = lines.pop();

            for (const line of lines) {
                if (line.startsWith('data: ')) {
                    try {
                        const data = JSON.parse(line.substring(6));
                        if (data.error) {
                            responseDiv.innerHTML = '<div class="error-msg">' + escHtml(data.error) + '</div>';
                            break;
                        }
                        if (data.done) break;
                        if (data.text) {
                            fullText += data.text;
                            responseDiv.innerHTML = marked.parse(fullText);
                            responseDiv.scrollTop = responseDiv.scrollHeight;
                        }
                    } catch (e) {}
                }
            }
        }

        if (fullText) responseDiv.innerHTML = marked.parse(fullText);

    } catch (e) {
        responseDiv.innerHTML = '<div class="error-msg">Erreur : ' + escHtml(e.message) + '</div>';
    }

    isAsking = false;
    btn.disabled = false;
    btn.textContent = 'Analyser';
}

function escHtml(s) {
    const d = document.createElement('div');
    d.textContent = s;
    return d.innerHTML;
}
