import { chromium } from 'playwright';
import { readFileSync, writeFileSync } from 'node:fs';
import { performance } from 'node:perf_hooks';
import assert from 'node:assert/strict';

const dir = process.env.PLATEVIEW_HTTP_FIXTURE;
const read = name => readFileSync(`${dir}/${name}`, 'utf8').trim();
const port = Number(read('port'));
assert(Number.isInteger(port) && port > 0 && port <= 65535);
const base = `http://127.0.0.1:${port}`;
const password = read('password');
async function request(path, options) {
  const response = await fetch(base + path, { signal: AbortSignal.timeout(15000), ...options });
  assert(response.ok, `本地请求失败：${response.status}`);
  return response;
}
const login = await request('/auth/login', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ username: 'bench-user', password }),
});
const auth = { Authorization: `Bearer ${(await login.json()).accessToken}` };
const percentiles = values => {
  const sorted = [...values].sort((a, b) => a - b);
  return Object.fromEntries([50, 95, 99].map(p => [`p${p}`, Number(sorted[Math.ceil(sorted.length * p / 100) - 1].toFixed(2))]));
};
const report = { http: [], browser: [], upload: [] };
for (const concurrency of [1, 4, 8]) {
  const samples = [];
  async function sample() {
    const start = performance.now();
    const paths = ['/vehicles/search', '/work-orders/home-search'];
    try {
      const measurements = await Promise.all(paths.map(async path => {
        const begin = performance.now();
        const result = await request(`${path}?keyword=001`, { headers: auth });
        const body = await result.text();
        const data = JSON.parse(body);
        assert(!data.workOrderFailed && !data.wechatMessageFailed);
        if (path === paths[0]) assert((data.candidates ?? data.items).length > 0);
        return { ms: performance.now() - begin, bytes: Buffer.byteLength(body) };
      }));
      return { elapsed: performance.now() - start, measurements };
    } catch { return { elapsed: performance.now() - start, failed: true }; }
  }
  await Promise.all(Array.from({ length: concurrency }, sample));
  for (let round = 0; round < 3; round++) {
    await Promise.all(Array.from({ length: concurrency }, async (_, worker) => {
      for (let i = worker; i < 40; i += concurrency) samples.push(await sample());
    }));
  }
  const ok = samples.filter(s => !s.failed);
  assert(ok.length > 0);
  report.http.push({ concurrency, n: samples.length, failures: samples.length - ok.length,
    combined: percentiles(samples.map(s => s.elapsed)),
    vehicle: percentiles(ok.map(s => s.measurements[0].ms)), home: percentiles(ok.map(s => s.measurements[1].ms)),
    bytes: ok[0].measurements.map(s => s.bytes) });
}
const browser = await chromium.launch();
try {
  const page = await browser.newPage({ serviceWorkers: 'block' });
  await page.route('**/*', route => route.request().url().startsWith(`${base}/`) ? route.continue() : route.abort());
  await page.goto(`${base}/web/`);
  await page.getByLabel('账号').fill('bench-user');
  await page.getByLabel('密码').fill(password);
  await page.getByRole('button', { name: '登录系统' }).click();
  const input = page.locator('.home-fixed-tools input');
  await input.waitFor();
  const rows = page.locator('.result-section .result-row');
  for (let i = 0; i < 123; i++) {
    await input.fill('');
    await rows.first().waitFor({ state: 'hidden' });
    const timing = await page.evaluate(() => {
      performance.clearResourceTimings();
      const input = document.querySelector('.home-fixed-tools input');
      return new Promise(resolve => {
        let entered;
        input.addEventListener('input', () => { entered = performance.now(); }, { once: true });
        const finish = (result) => { observer.disconnect(); clearTimeout(timeout); resolve(result); };
        const observer = new MutationObserver(() => {
          const row = document.querySelector('.result-section .result-row');
          if (entered === undefined || !row?.getClientRects().length) return;
          const visible = performance.now();
          requestAnimationFrame(() => {
            const resources = performance.getEntriesByType('resource').filter(entry =>
              ['/vehicles/search', '/work-orders/home-search'].includes(new URL(entry.name).pathname));
            if (resources.length !== 2) return finish({ failed: true, endToEnd: visible - entered });
            const started = Math.min(...resources.map(r => r.startTime));
            const ended = Math.max(...resources.map(r => r.responseEnd));
            finish({ debounce: started - entered, request: ended - started, render: visible - ended, endToEnd: visible - entered });
          });
        });
        observer.observe(document.body, { childList: true, subtree: true });
        const timeout = setTimeout(() => finish({ failed: true, endToEnd: 15000 }), 15000);
        const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set;
        setter.call(input, '001');
        input.dispatchEvent(new Event('input', { bubbles: true }));
      });
    });
    if (i >= 3) report.browser.push(timing);
  }
} finally { await browser.close(); }

const upload = async (size, i) => {
  const form = new FormData();
  for (const [k,v] of Object.entries({ sourceKey: '31463879194@chatroom', sourceName: '贾登峪车道口',
    localAttachmentId: `fixture-${size}-${i}`, sentAt: '2026-08-15T02:00:00Z' })) form.append(k,v);
  form.append('original', new Blob([Buffer.alloc(size, 65)], { type: 'application/octet-stream' }), 'fixture.bin');
  const start = performance.now();
  await (await request('/internal/wechat/attachments', { method: 'POST', headers: {
    'X-PlateView-Collector-Token': process.env.WECHAT_COLLECTOR_TOKEN,
  }, body: form })).arrayBuffer();
  return performance.now() - start;
};
let offset = 0;
for (const size of [65536, 1048576]) {
  const totals = [];
  for (let i = 0; i < 123; i++) totals.push(await upload(size, i));
  const phases = read('upload.tsv').split('\n').slice(offset + 3, offset + 123).map(line => line.split('\t').map(ns => Number(ns) / 1e6));
  assert.equal(phases.length, 120);
  offset += 123;
  report.upload.push({ size, n: phases.length, receive: percentiles(phases.map(p => p[0])),
    save: percentiles(phases.map(p => p[1])), database: percentiles(phases.map(p => p[2])), total: percentiles(totals.slice(3)) });
}
const visible = report.browser.filter(s => !s.failed);
assert(visible.length > 0);
report.browser = { n: report.browser.length, failures: report.browser.length - visible.length,
  endToEnd: percentiles(report.browser.map(s => s.endToEnd)), debounce: percentiles(visible.map(s => s.debounce)),
  request: percentiles(visible.map(s => s.request)), render: percentiles(visible.map(s => s.render)) };
writeFileSync(`${dir}/summary.json`, JSON.stringify(report, null, 2));
console.log(JSON.stringify(report));
