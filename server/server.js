'use strict';
/*
 * Tessera relay
 * Tablet  --(ws /ingest)-->  this server  --(ws /view)-->  browser(s)
 * No dependencies. Node 18+.
 *
 * Packet layout (binary, tablet -> viewers, relayed untouched):
 *   byte 0      type: 1 = H.264 config (SPS/PPS, Annex B)
 *                     2 = H.264 key frame
 *                     3 = H.264 delta frame
 *                     4 = PCM audio, s16le, 48 kHz, stereo, interleaved
 *   bytes 1-8   timestamp, microseconds, big-endian
 *   bytes 9..   payload
 */
const http = require('http');
const fs = require('fs');
const path = require('path');
const os = require('os');
const crypto = require('crypto');

const PORT = Number(process.env.PORT) || 8080;
const KEYFILE = path.join(__dirname, '.key');
let KEY = process.env.MIRROR_KEY || (fs.existsSync(KEYFILE) ? fs.readFileSync(KEYFILE, 'utf8').trim() : '');
if (!KEY) {
  KEY = crypto.randomBytes(4).toString('hex');
  try { fs.writeFileSync(KEYFILE, KEY); } catch (_) { /* read-only dir: key is per-run */ }
}

const GUID = '258EAFA5-E914-47DA-95CA-C5AB0DC85B11';
const MAX_PAYLOAD = 8 * 1024 * 1024;
const VIDEO_BACKLOG = 1.5 * 1024 * 1024;  // per-viewer socket backlog before we shed delta frames
const AUDIO_BACKLOG = 1024 * 1024;

const loopback = a => a === '127.0.0.1' || a === '::1' || a === '::ffff:127.0.0.1';
const keyOk = k => {
  const a = Buffer.from(String(k || ''));
  const b = Buffer.from(KEY);
  return a.length === b.length && crypto.timingSafeEqual(a, b);
};

/* ---------- minimal RFC 6455 ---------- */
function encodeFrame(opcode, payload) {
  const len = payload.length;
  let h;
  if (len < 126) { h = Buffer.alloc(2); h[1] = len; }
  else if (len < 65536) { h = Buffer.alloc(4); h[1] = 126; h.writeUInt16BE(len, 2); }
  else { h = Buffer.alloc(10); h[1] = 127; h.writeBigUInt64BE(BigInt(len), 2); }
  h[0] = 0x80 | opcode;
  return [h, payload];
}

class Peer {
  constructor(sock, role) {
    this.sock = sock;
    this.role = role;
    this.buf = Buffer.alloc(0);
    this.frag = null;
    this.fragOp = 0;
    this.alive = Date.now();
    this.needKey = true;
    this.dropped = 0;
    this.closed = false;
    this.onmessage = () => {};
    this.onclose = () => {};
    sock.setNoDelay(true);
    sock.on('data', d => this.feed(d));
    sock.on('close', () => this.finish());
    sock.on('error', () => this.finish());
  }
  finish() {
    if (this.closed) return;
    this.closed = true;
    this.onclose();
    this.sock.destroy();
  }
  write(opcode, payload) {
    if (this.closed || !this.sock.writable) return false;
    const [h, p] = encodeFrame(opcode, payload);
    this.sock.cork();
    this.sock.write(h);
    this.sock.write(p);
    this.sock.uncork();
    return true;
  }
  sendBinary(b) { return this.write(2, b); }
  sendText(s) { return this.write(1, Buffer.from(s)); }
  get backlog() { return this.sock.writableLength; }
  close(code = 1000) {
    if (this.closed) return;
    const p = Buffer.alloc(2); p.writeUInt16BE(code);
    this.write(8, p);
    this.sock.end();
    setTimeout(() => this.finish(), 500).unref();
  }
  feed(chunk) {
    this.alive = Date.now();
    this.buf = this.buf.length ? Buffer.concat([this.buf, chunk]) : chunk;
    for (;;) {
      const b = this.buf;
      if (b.length < 2) return;
      const fin = !!(b[0] & 0x80), op = b[0] & 0x0f, masked = !!(b[1] & 0x80);
      let len = b[1] & 0x7f, off = 2;
      if (len === 126) { if (b.length < 4) return; len = b.readUInt16BE(2); off = 4; }
      else if (len === 127) { if (b.length < 10) return; len = Number(b.readBigUInt64BE(2)); off = 10; }
      if (len > MAX_PAYLOAD) { this.close(1009); return; }
      const total = off + (masked ? 4 : 0) + len;
      if (b.length < total) return;
      let payload = b.subarray(off + (masked ? 4 : 0), total);
      if (masked) {
        const m = b.subarray(off, off + 4);
        const out = Buffer.allocUnsafe(len);
        for (let i = 0; i < len; i++) out[i] = payload[i] ^ m[i & 3];
        payload = out;
      }
      this.buf = b.subarray(total);
      if (op === 8) { this.close(1000); return; }
      if (op === 9) { this.write(10, payload); continue; }
      if (op === 10) continue;
      if (op === 0) {                       // continuation
        if (!this.frag) continue;
        this.frag.push(payload);
        if (fin) { const full = Buffer.concat(this.frag); this.frag = null; this.onmessage(this.fragOp, full); }
      } else if (!fin) {                    // first fragment
        this.frag = [payload]; this.fragOp = op;
      } else {
        this.onmessage(op, payload);
      }
    }
  }
}

/* ---------- state ---------- */
let ingest = null;
let config = null;            // cached type-1 packet
const viewers = new Set();
let lastKeyReq = 0;

function requestKey() {
  const now = Date.now();
  if (!ingest || now - lastKeyReq < 400) return;
  lastKeyReq = now;
  ingest.sendText('keyframe');
}
function broadcastStatus() {
  const m = JSON.stringify({ t: 'status', ingest: !!ingest, viewers: viewers.size });
  for (const v of viewers) v.sendText(m);
}

function onIngestPacket(pkt) {
  if (pkt.length < 9) return;
  const type = pkt[0];
  if (type === 1) config = pkt;
  for (const v of viewers) {
    if (type === 4) {
      if (v.backlog < AUDIO_BACKLOG) v.sendBinary(pkt);
    } else if (type === 1) {
      v.sendBinary(pkt);
    } else if (type === 2) {
      if (v.backlog < VIDEO_BACKLOG * 2) { v.sendBinary(pkt); v.needKey = false; }
      else requestKey();
    } else if (type === 3) {
      if (v.needKey) continue;
      if (v.backlog > VIDEO_BACKLOG) { v.needKey = true; v.dropped++; requestKey(); continue; }
      v.sendBinary(pkt);
    }
  }
}

/* ---------- http ---------- */
function lanAddrs() {
  const out = [];
  for (const list of Object.values(os.networkInterfaces()))
    for (const i of list || []) if (i.family === 'IPv4' && !i.internal) out.push(i.address);
  return out;
}

const server = http.createServer((req, res) => {
  const u = new URL(req.url, 'http://x');
  if (u.pathname === '/' || u.pathname === '/index.html') {
    fs.readFile(path.join(__dirname, 'public', 'index.html'), (e, d) => {
      if (e) { res.writeHead(500); return res.end('missing public/index.html'); }
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store' });
      res.end(d);
    });
  } else if (u.pathname === '/info') {
    if (!loopback(req.socket.remoteAddress)) { res.writeHead(403); return res.end(); }
    res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
    res.end(JSON.stringify({ key: KEY, port: PORT, addrs: lanAddrs() }));
  } else {
    res.writeHead(404); res.end();
  }
});

server.on('upgrade', (req, sock, head) => {
  const u = new URL(req.url, 'http://x');
  const role = u.pathname === '/ingest' ? 'ingest' : u.pathname === '/view' ? 'view' : null;
  const wsKey = req.headers['sec-websocket-key'];
  if (!role || !wsKey || !keyOk(u.searchParams.get('key'))) {
    sock.write('HTTP/1.1 401 Unauthorized\r\nConnection: close\r\nContent-Length: 0\r\n\r\n');
    return sock.destroy();
  }
  const accept = crypto.createHash('sha1').update(wsKey + GUID).digest('base64');
  sock.write('HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n' +
             'Sec-WebSocket-Accept: ' + accept + '\r\n\r\n');
  const peer = new Peer(sock, role);

  if (role === 'ingest') {
    if (ingest) ingest.close(4000);          // newest tablet wins
    ingest = peer;
    config = null;
    log('tablet connected from ' + sock.remoteAddress);
    peer.onmessage = (op, data) => { if (op === 2) onIngestPacket(data); };
    peer.onclose = () => {
      if (ingest === peer) { ingest = null; config = null; log('tablet disconnected'); broadcastStatus(); }
    };
    for (const v of viewers) v.needKey = true;
    broadcastStatus();
  } else {
    viewers.add(peer);
    log('viewer connected (' + viewers.size + ')');
    peer.sendText(JSON.stringify({ t: 'status', ingest: !!ingest, viewers: viewers.size }));
    if (config) peer.sendBinary(config);
    requestKey();
    peer.onmessage = (op, data) => { if (op === 1 && data.toString() === 'keyframe') { peer.needKey = true; requestKey(); } };
    peer.onclose = () => { viewers.delete(peer); log('viewer left (' + viewers.size + ')'); };
  }
  if (head && head.length) peer.feed(head);
});

setInterval(() => {
  const now = Date.now();
  for (const p of [ingest, ...viewers]) {
    if (!p) continue;
    if (now - p.alive > 30000) p.finish();
    else p.write(9, Buffer.alloc(0));
  }
}, 10000).unref();

function log(m) { console.log(new Date().toLocaleTimeString() + '  ' + m); }

server.listen(PORT, '0.0.0.0', () => {
  const a = lanAddrs();
  console.log('\n  Tessera relay running\n');
  console.log('  Open on this PC   http://localhost:' + PORT + '/');
  console.log('  Tablet address    ' + (a[0] || '<this-pc-ip>') + ':' + PORT);
  console.log('  Access key        ' + KEY + '\n');
});
