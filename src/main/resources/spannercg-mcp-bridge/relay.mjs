// SpannerCG MCP Bridge: stdioで受けたMCPのメッセージを、IDE内のプラグインへ取り次ぐ。
// このファイルと connection.json は、IDEの起動時にプラグインが書き直す。
import fs from 'node:fs';
import http from 'node:http';
import readline from 'node:readline';

const WAIT_MS = Number(process.env.SPANNERCG_BRIDGE_WAIT_MS ?? 10000); // IDEの起動直後は少し待つ
const agent = new http.Agent({ keepAlive: true }); // 環境変数のプロキシ設定を使わない

const post = body => new Promise((resolve, reject) => {
  const { port, key } = JSON.parse(fs.readFileSync(new URL('./connection.json', import.meta.url), 'utf8'));
  const req = http.request({
    agent, host: '127.0.0.1', port, path: '/mcp', method: 'POST',
    headers: {
      'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body),
      'X-API-Key': key, 'X-SpannerCG-Cwd': encodeURIComponent(process.cwd()),
    },
  }, res => {
    const chunks = [];
    res.on('data', c => chunks.push(c));
    res.on('error', reject);
    res.on('end', () => resolve({ status: res.statusCode, text: Buffer.concat(chunks).toString('utf8') }));
  });
  req.on('error', reject);
  req.end(body);
});

async function send(body) {
  for (const end = Date.now() + WAIT_MS; ;) {
    try {
      return await post(body);
    } catch (e) {
      if (!['ECONNREFUSED', 'ENOENT'].includes(e.code) || Date.now() >= end) throw e;
      await new Promise(r => setTimeout(r, 300));
    }
  }
}

async function relay(line) {
  let id;
  try { id = JSON.parse(line).id; } catch { /* 解釈はIDE側に任せる */ }
  let failure;
  try {
    const { status, text } = await send(line);
    if (text) { process.stdout.write(text + '\n'); return; }
    if (status < 300) return;
    failure = `HTTP ${status}`;
  } catch (e) {
    failure = e.code ?? e.message;
  }
  if (id === undefined) return;
  const message = `SpannerCG MCP Bridge is not reachable (${failure}). Android Studio with the plugin must be running.`;
  process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id, error: { code: -32000, message } }) + '\n');
}

const pending = new Set();
const input = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
input.on('line', line => {
  if (!line.trim()) return;
  const p = relay(line).finally(() => pending.delete(p));
  pending.add(p);
});
input.on('close', async () => {
  await Promise.allSettled(pending);
  process.exitCode = 0;
  agent.destroy();
});
