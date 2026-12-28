import { readFileSync } from 'node:fs';

const paths = process.argv.slice(2);
if (!paths.length) {
    console.error('用法：node infra/catalog-latency-report.mjs <样本.jsonl> [更多样本.jsonl]');
    process.exit(2);
}

const catalogs = ['vehicle', 'order', 'chat'];
const modes = ['legacy', 'poll', 'dual', 'dual-fallback'];
const groups = new Map();
for (const path of paths) {
    for (const [index, line] of readFileSync(path, 'utf8').split(/\r?\n/).entries()) {
        if (!line.trim()) continue;
        const sample = JSON.parse(line);
        const { mode, catalog, status, ui } = sample;
        if (!modes.includes(mode) || !catalogs.includes(catalog) ||
            !['ok', 'timeout', 'failure'].includes(status) ||
            (status === 'ok' && (!Number.isFinite(ui) || ui < 0))) {
            throw new Error(`样本字段无效：${path}:${index + 1}`);
        }
        const key = `${mode}/${catalog}`;
        if (!groups.has(key)) groups.set(key, []);
        groups.get(key).push(sample);
    }
}

function summarize(rows) {
    const successful = rows.filter(row => row.status === 'ok').map(row => row.ui).sort((a, b) => a - b);
    const percentile = fraction => successful[Math.ceil(successful.length * fraction) - 1] ?? null;
    const within30 = successful.filter(ms => ms <= 30_000).length;
    return {
        样本: rows.length,
        三十秒内: within30,
        成功样本中位毫秒: percentile(0.5),
        成功样本P95毫秒: percentile(0.95),
        最慢成功毫秒: successful.at(-1) ?? null,
        超时: rows.filter(row => row.status === 'timeout').length,
        失败: rows.filter(row => row.status === 'failure').length,
        通过: rows.length >= 100 && within30 * 100 >= rows.length * 95,
    };
}

const required = ['poll', 'dual'].flatMap(mode => catalogs.map(catalog => `${mode}/${catalog}`));
const report = Object.fromEntries([...new Set([...required, ...groups.keys()])].map(key => [key, summarize(groups.get(key) ?? [])]));
console.table(report);
if (!required.every(key => report[key].通过)) {
    console.error('正式计时门槛未通过：纯轮询与双通道各目录均须至少 100 条、至少 95% 在 30 秒内。');
    process.exitCode = 1;
}
