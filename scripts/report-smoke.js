#!/usr/bin/env node
// Runs a lab report page's inline script (lab report, task 1.13) against a fake DOM and canvas: no browser,
// no audio. Usage: node scripts/report-smoke.js .local/lab/reports/<run>/<song>.html (exit code 1 on an error).
const fs = require("fs");
const html = fs.readFileSync(process.argv[2], "utf8");
const dataText = html.match(/<script id="data" type="application\/json">([\s\S]*?)<\/script>/)[1];
const code = html.match(/<script>\n([\s\S]*?)<\/script>/)[1];
const calls = {}; let frames = [];
const ctx = new Proxy({}, { get: (t, k) => (k in t ? t[k] : (...a) => { calls[k] = (calls[k] || 0) + 1; }), set: (t, k, v) => { t[k] = v; return true; } });
function el(extra) { const listeners = {}; return Object.assign({ style: {}, textContent: "", innerHTML: "", listeners,
  addEventListener: (type, fn) => { (listeners[type] = listeners[type] || []).push(fn); },
  fire: (type, ev) => (listeners[type] || []).forEach(fn => fn(ev || {})) }, extra); }
const canvas = el({ width: 0, height: 0, getContext: () => ctx, getBoundingClientRect: () => ({ left: 0, top: 0 }) });
Object.defineProperty(canvas, "clientWidth", { get() { return parseFloat(this.style.width) || 0; } });
Object.defineProperty(canvas, "clientHeight", { get() { return parseFloat(this.style.height) || 0; } });
const els = { data: el({ textContent: dataText }), audio: el({ paused: true, currentTime: 0, src: "" }), scroll: el({ scrollLeft: 0, clientWidth: 1280 }),
  canvas, spacer: el(), zoom: el({ value: "80" }), follow: el({ checked: true }), clock: el(), title: el(), meta: el(), levels: el(), legend: el(), "audio-note": el() };
const sandbox = { document: { getElementById: id => { if (!els[id]) throw new Error("missing element " + id); return els[id]; }, documentElement: {} },
  getComputedStyle: () => ({ getPropertyValue: name => "#123456" }), window: { devicePixelRatio: 2, addEventListener: () => {} },
  requestAnimationFrame: fn => frames.push(fn), console };
new Function(...Object.keys(sandbox), code)(...Object.values(sandbox));
const run = n => { for (let i = 0; i < n && frames.length; i++) { const f = frames.shift(); f(); } };
run(5);
const first = { ...calls };
els.scroll.scrollLeft = 80 * 60; els.scroll.fire("scroll"); run(5);
els.zoom.value = "400"; els.zoom.fire("input"); run(5);
els.audio.currentTime = 95.5; els.audio.paused = false; els.audio.fire("play"); run(20); els.audio.paused = true; run(5);
els.canvas.fire("click", { clientX: 600 }); run(5);
const data = JSON.parse(dataText);
console.log(JSON.stringify({ song: data.song, title: els.title.textContent, levels: els.levels.innerHTML.replace(/<[^>]+>/g, " ").replace(/\s+/g, " ").trim().slice(0, 260),
  canvas: [els.canvas.style.width, els.canvas.style.height, els.canvas.width, els.canvas.height], spacer: els.spacer.style.width,
  scrollAfterFollow: Math.round(els.scroll.scrollLeft), clock: els.clock.textContent, seekTo: Number(els.audio.currentTime.toFixed(2)), audio: els.audio.src,
  firstFrame: { arc: first.arc || 0, fillRect: first.fillRect || 0, fillText: first.fillText || 0 }, total: { arc: calls.arc || 0, fillRect: calls.fillRect, lineTo: calls.lineTo } }));
