// scylla-benchmark.js
// Нагрузочный эксперимент для лабораторной №3 (ScyllaDB, п.7)
// Поиск зоны насыщения: ramp по виртуальным пользователям (VU).
//
// Запуск:
//   k6 run -e SCENARIO=write --out csv=scylla-benchmark-results.csv scylla-benchmark.js
//   k6 run -e SCENARIO=read  --out csv=scylla-benchmark-results.csv scylla-benchmark.js
//
// Параметры (все необязательные, задаются через -e ИМЯ=значение):
//   SCENARIO   = write | read        (по умолчанию write)
//   BASE_URL   = http://localhost:8081
//   USER       = admin
//   PASS       = admin123
//   READ_SEED  = 100                 (сколько событий предзаписать для read-сценария)
//   PAGE_SIZE  = 20                  (size в read-запросе)
//   READ_DAYS  = 7                   (диапазон from..to для read)

import http from 'k6/http';
import { check } from 'k6';
import { Trend, Counter, Rate } from 'k6/metrics';
import encoding from 'k6/encoding';
import { tagWithCurrentStageIndex } from 'https://jslib.k6.io/k6-utils/1.3.0/index.js';

// ---------- Параметры ----------
const SCENARIO  = __ENV.SCENARIO  || 'write';
const BASE_URL  = __ENV.BASE_URL  || 'http://localhost:8081';
const USER      = __ENV.USER      || 'admin';
const PASS      = __ENV.PASS      || 'admin123';
const READ_SEED = parseInt(__ENV.READ_SEED || '100', 10);
const PAGE_SIZE = parseInt(__ENV.PAGE_SIZE || '20', 10);
const READ_DAYS = parseInt(__ENV.READ_DAYS || '7', 10);

if (SCENARIO !== 'write' && SCENARIO !== 'read') {
    throw new Error(`SCENARIO must be "write" or "read", got "${SCENARIO}"`);
}

// ---------- Auth ----------
const AUTH = 'Basic ' + encoding.b64encode(`${USER}:${PASS}`);
const HEADERS = {
    'Authorization': AUTH,
    'Content-Type': 'application/json',
};

// ---------- Кастомные метрики ----------
const opLatency = new Trend(SCENARIO === 'write' ? 'write_latency' : 'read_latency', true);
const opErrors  = new Counter(SCENARIO === 'write' ? 'write_errors' : 'read_errors');
const opSuccess = new Rate(SCENARIO === 'write' ? 'write_success_rate' : 'read_success_rate');

// ---------- Профиль нагрузки ----------
// Ступени: 1, 2, 3, 5, 10, 15, 20, 25 VU.
// Каждая ступень: 10 с подъём + 60 с измерение.
// В начале — 20 с прогрев (stage 0).
function buildStages() {
    const vus = [1, 2, 3, 5, 10, 15, 20, 25];
    const stages = [
        { duration: '20s', target: 1 },   // stage 0 — прогрев
    ];
    for (const v of vus) {
        stages.push({ duration: '10s', target: v });   // ramp
        stages.push({ duration: '60s', target: v });   // measure
    }
    stages.push({ duration: '10s', target: 0 });       // cooldown
    return stages;
}

export const options = {
    scenarios: {
        bench: {
            executor: 'ramping-vus',
            startVUs: 0,
            stages: buildStages(),
            gracefulRampDown: '5s',
        },
    },
    thresholds: {
        [`${SCENARIO === 'write' ? 'write' : 'read'}_success_rate`]: ['rate>0.95'],
    },
    summaryTrendStats: ['avg', 'min', 'med', 'p(50)', 'p(95)', 'p(99)', 'max'],
};

// ---------- setup(): создаём объект и (для read) предзаписываем события ----------
export function setup() {
    // 1) Создаём тестовый объект (книгу)
    const bookBody = JSON.stringify({
        title: `Bench Book ${Date.now()}`,
        description: 'Test book for load experiment',
        author: 'Bench Author',
        category: 'Fiction',
        availableCopies: 10,
        rating: 4.5,
        genres: ['novel', 'test'],
        type: 'book',
    });

    const createRes = http.post(`${BASE_URL}/api/events`, bookBody, { headers: HEADERS });
    if (createRes.status !== 200 && createRes.status !== 201) {
        throw new Error(`Failed to create test object: ${createRes.status} ${createRes.body}`);
    }
    const obj = createRes.json();
    const objectId = obj.id;
    console.log(`[setup] Created test object: ${objectId}`);

    // 2) Для read-сценария предзаписываем READ_SEED событий
    if (SCENARIO === 'read') {
        console.log(`[setup] Seeding ${READ_SEED} events into ${objectId} ...`);
        const seedUrl = `${BASE_URL}/api/action-history/benchmark?objectId=${objectId}&count=${READ_SEED}`;
        const seedRes = http.post(seedUrl, null, { headers: HEADERS, timeout: '120s' });
        if (seedRes.status !== 200 && seedRes.status !== 201) {
            throw new Error(`Failed to seed events: ${seedRes.status} ${seedRes.body}`);
        }
        console.log(`[setup] Seeded ${READ_SEED} events`);
    }

    // 3) Диапазон дат для read-запроса
    const now = new Date();
    const from = new Date(now.getTime() - READ_DAYS * 24 * 3600 * 1000);
    const iso = (d) => d.toISOString().replace(/\.\d+Z$/, 'Z');
    return {
        objectId,
        from: iso(from),
        to: iso(now),
    };
}

// ---------- default(): один запрос в цикле ----------
export default function (data) {
    tagWithCurrentStageIndex();  // помечает запрос индексом текущей ступени (тег stage)

    const url = SCENARIO === 'write'
        ? `${BASE_URL}/api/action-history/benchmark?objectId=${data.objectId}&count=1`
        : `${BASE_URL}/api/action-history/object/${data.objectId}` +
        `?from=${encodeURIComponent(data.from)}&to=${encodeURIComponent(data.to)}` +
        `&page=0&size=${PAGE_SIZE}`;

    const method = SCENARIO === 'write' ? 'POST' : 'GET';
    const res = http.request(method, url, null, { headers: HEADERS, tags: { op: SCENARIO } });

    const ok = res.status >= 200 && res.status < 300;
    opLatency.add(res.timings.duration);
    opSuccess.add(ok);
    if (!ok) opErrors.add(1);

    check(res, {
        [`${SCENARIO} 2xx`]: (r) => r.status >= 200 && r.status < 300,
    });
}

// ---------- handleSummary(): сводка по всему прогону ----------
export function handleSummary(data) {
    const latKey = SCENARIO === 'write' ? 'write_latency' : 'read_latency';
    const errKey = SCENARIO === 'write' ? 'write_errors' : 'read_errors';
    const okKey  = SCENARIO === 'write' ? 'write_success_rate' : 'read_success_rate';

    const lat = data.metrics[latKey] ? data.metrics[latKey].values : {};
    const err = data.metrics[errKey] ? data.metrics[errKey].values : {};
    const ok  = data.metrics[okKey]  ? data.metrics[okKey].values  : {};

    const durationSec = data.state ? data.state.testRunDurationMs / 1000 : 0;
    const requests = data.metrics.http_reqs ? data.metrics.http_reqs.values.count : 0;
    const throughput = durationSec > 0 ? requests / durationSec : 0;

    const rows = [
        {
            workload: SCENARIO,
            duration_s: durationSec.toFixed(1),
            requests,
            throughput_ops: throughput.toFixed(2),
            avg_ms: (lat.avg ?? 0).toFixed(2),
            p50_ms: (lat['p(50)'] ?? 0).toFixed(2),
            p95_ms: (lat['p(95)'] ?? 0).toFixed(2),
            p99_ms: (lat['p(99)'] ?? 0).toFixed(2),
            max_ms: (lat.max ?? 0).toFixed(2),
            errors: err.count ?? 0,
            error_rate_pct: ((1 - (ok.rate ?? 1)) * 100).toFixed(2),
        },
    ];

    const header = Object.keys(rows[0]).join(',');
    const body = rows.map(r => Object.values(r).join(',')).join('\n');
    const csvSummary = header + '\n' + body + '\n';

    const consoleTable = [
        '',
        `=== ${SCENARIO.toUpperCase()} — сводка по всему прогону ===`,
        `Запросов: ${requests}, длительность: ${durationSec.toFixed(1)} с, throughput: ${throughput.toFixed(2)} ops/s`,
        `Latency: avg=${(lat.avg ?? 0).toFixed(2)} ms, p50=${(lat['p(50)'] ?? 0).toFixed(2)} ms, ` +
        `p95=${(lat['p(95)'] ?? 0).toFixed(2)} ms, p99=${(lat['p(99)'] ?? 0).toFixed(2)} ms, max=${(lat.max ?? 0).toFixed(2)} ms`,
        `Ошибки: ${err.count ?? 0}, success rate: ${((ok.rate ?? 1) * 100).toFixed(2)}%`,
        '',
        'Поиск насыщения: в scylla-benchmark-results.csv сгруппируйте строки по колонке "stage"',
        '(она появилась благодаря tagWithCurrentStageIndex) и постройте throughput(stage) и p95(stage).',
        'Точка, где throughput выходит на плато, а p95 резко растёт — зона насыщения.',
        '',
    ].join('\n');

    return {
        'scylla-benchmark-summary.csv': csvSummary,
        stdout: consoleTable,
    };
}