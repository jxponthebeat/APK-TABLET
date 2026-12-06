'use strict';
// Simulates a tablet and two browsers against the relay. Run: node test.js
const { spawn } = require('child_process');
const path = require('path');
const http = require('http');

const PORT = 18080, KEY = 'testkey1';
const srv = spawn(process.execPath, [path.join(__dirname, 'server.js')], { env: { ...process.env, PORT, MIRROR_KEY: KEY }, stdio: 'ignore' });
const sleep = ms => new Promise(r => setTimeout(r, ms));
let fails = 0;
const ok = (c, m) => { console.log((c ? 'PASS  ' : 'FAIL  ') + m); if (!c) fails++; };

function pkt(type, n, ts = 1000) {
  const b = Buffer.alloc(9 + n, type); b[0] = type; b.writeBigUInt64BE(BigInt(ts), 1); return b;
}
function open(role, key) {
  return new Promise(res => {
    const w = new WebSocket(`ws://127.0.0.1:${PORT}/${role}?key=${key}`);
    w.binaryType = 'arraybuffer';
    w.log = []; w.text = [];
    w.onmessage = e => typeof e.data === 'string' ? w.text.push(e.data) : w.log.push(new Uint8Array(e.data));
    w.onopen = () => res(w);
    w.onerror = () => res(null);
  });
}
const types = w => w.log.map(b => b[0]).join('');

(async () => {
  await sleep(500);
  const info = await new Promise(r => http.get(`http://127.0.0.1:${PORT}/info`, res => { let d = ''; res.on('data', c => d += c); res.on('end', () => r(JSON.parse(d))); }));
  ok(info.key === KEY, '/info returns key to loopback');
  const page = await new Promise(r => http.get(`http://127.0.0.1:${PORT}/`, res => { let d = ''; res.on('data', c => d += c); res.on('end', () => r(d)); }));
  ok(page.includes('Tessera'), 'serves viewer page');

  ok((await open('view', 'wrong')) === null, 'bad key rejected');

  const tab = await open('ingest', KEY);
  ok(!!tab, 'tablet connects');
  const keyReqs = []; tab.onmessage = e => keyReqs.push(e.data);

  const v1 = await open('view', KEY);
  await sleep(100);
  ok(keyReqs.includes('keyframe'), 'new viewer triggers key-frame request to tablet');

  tab.send(pkt(1, 30)); tab.send(pkt(2, 4000)); tab.send(pkt(3, 500)); tab.send(pkt(4, 3840)); tab.send(pkt(3, 500));
  await sleep(200);
  ok(types(v1) === '12343', 'viewer 1 receives config,key,delta,audio,delta in order (got ' + types(v1) + ')');
  ok(v1.log[1].length === 9 + 4000, 'large frame arrives intact');

  const v2 = await open('view', KEY);
  await sleep(150);
  ok(types(v2)[0] === '1', 'late viewer gets cached config immediately');
  tab.send(pkt(3, 500)); await sleep(100);
  ok(!types(v2).includes('3'), 'late viewer gets no delta before a key frame');
  tab.send(pkt(2, 2000)); tab.send(pkt(3, 500)); await sleep(100);
  ok(types(v2).endsWith('23'), 'late viewer starts cleanly at key frame (got ' + types(v2) + ')');

  const big = pkt(2, 200000); tab.send(big); await sleep(200);
  ok(v1.log.some(b => b.length === big.length), '200 KB frame relayed (extended length frames)');

  const st = v1.text.map(t => JSON.parse(t));
  ok(st.some(s => s.ingest === true), 'status message reports tablet online');
  tab.close(); await sleep(200);
  ok(v1.text.map(t => JSON.parse(t)).some(s => s.ingest === false), 'status message reports tablet offline');

  console.log(fails ? `\n${fails} FAILED` : '\nAll relay checks passed');
  srv.kill(); process.exit(fails ? 1 : 0);
})().catch(e => { console.error(e); srv.kill(); process.exit(1); });
