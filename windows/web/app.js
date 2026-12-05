'use strict';

/* ============================================================
   1333 Monitor (Windows) — окно монитора.
   Кадры приходят с локального сервера (/api/frame), обработка — WebGL2.
   ============================================================ */

const $ = (s) => document.querySelector(s);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// ---------- Состояние инструментов ----------

const DEFAULTS = {
  lutOn: false, lutName: '', measureOnLut: true,
  zebra: false, zebraLevel: 0.95, falseColor: false,
  peaking: false, peakSens: 7, peakColor: 0, mono: false,
  hist: false, wave: false, grid: 0, frame: 0, squeezeIdx: 0,
};
const T = Object.assign({}, DEFAULTS, readLS('tools'));
function readLS(k) { try { return JSON.parse(localStorage.getItem(k)) || {}; } catch (e) { return {}; } }
function saveTools() { try { localStorage.setItem('tools', JSON.stringify(T)); } catch (e) { /* ignore */ } }

const PEAK_COLORS = [[1, 0.16, 0.16], [0.16, 1, 0.31], [0.24, 0.55, 1], [1, 1, 0], [1, 1, 1]];
const PEAK_NAMES = ['Красный', 'Зелёный', 'Синий', 'Жёлтый', 'Белый'];
const SQUEEZE = [1, 1.33, 1.5, 1.8, 2];
const FRAME_NAMES = ['Off', '9:16', '4:5', '1:1', '1.85', '2.39'];
const FRAME_RATIOS = [0, 9 / 16, 4 / 5, 1, 1.85, 2.39];
const GRID_NAMES = ['Off', '3×3', '3×3 +', 'Safe'];
const BUILTIN = '@clog3';
const squeeze = () => SQUEEZE[T.squeezeIdx] || 1;
const peakThresh = () => 0.6 - T.peakSens * 0.05;

// ---------- Камера ----------

const PROPS = [
  { key: 'iso', title: 'ISO' },
  { key: 'shutter', title: 'Выдержка' },
  { key: 'aperture', title: 'Диафрагма' },
  { key: 'wb', title: 'Баланс белого' },
  { key: 'kelvin', title: 'Цветовая температура' },
];
const WB_NAMES = {
  auto: 'Авто', awbwhite: 'Авто (белый)', daylight: 'Дневной', shade: 'Тень', cloudy: 'Облачно',
  tungsten: 'Лампы нак.', whitefluorescent: 'Флуоресц.', flash: 'Вспышка', custom: 'Ручной', colortemp: 'Кельвины',
};

function propLabel(key, v, short) {
  if (v === null || v === undefined || v === '') return '—';
  v = String(v);
  if (key === 'iso') return (short ? '' : 'ISO ') + (v === 'auto' ? 'Auto' : v);
  if (key === 'aperture') return v.replace(/^f/i, 'F');
  if (key === 'wb') return WB_NAMES[v] || v;
  if (key === 'kelvin') return v + 'K';
  return v;
}

let mode = null; // 'wifi' | 'demo'
let session = 0;
let cam = { props: {}, recording: false, status: '', live: false };
let recStart = 0;

// ============================================================
//   LUT
// ============================================================

function parseCube(name, text) {
  let size = 0; let data = null; let count = 0;
  const dmin = [0, 0, 0]; const dmax = [1, 1, 1];
  const lines = text.split(/\r?\n/);
  for (const raw of lines) {
    const line = raw.trim();
    if (!line || line[0] === '#') continue;
    const p = line.split(/\s+/);
    const key = p[0].toUpperCase();
    if (key === 'TITLE') continue;
    if (key === 'LUT_1D_SIZE') throw new Error('1D LUT не поддерживается — нужен 3D .cube');
    if (key === 'LUT_3D_SIZE') {
      size = parseInt(p[1], 10);
      if (!(size >= 2 && size <= 129)) throw new Error('неподдерживаемый размер LUT: ' + p[1]);
      data = new Float32Array(size * size * size * 3);
      continue;
    }
    if (key === 'DOMAIN_MIN' && p.length >= 4) { for (let i = 0; i < 3; i++) dmin[i] = parseFloat(p[i + 1]); continue; }
    if (key === 'DOMAIN_MAX' && p.length >= 4) { for (let i = 0; i < 3; i++) dmax[i] = parseFloat(p[i + 1]); continue; }
    if (key === 'LUT_3D_INPUT_RANGE' && p.length >= 3) {
      for (let i = 0; i < 3; i++) { dmin[i] = parseFloat(p[1]); dmax[i] = parseFloat(p[2]); }
      continue;
    }
    if (!data || p.length < 3) continue;
    const r = parseFloat(p[0]); const g = parseFloat(p[1]); const b = parseFloat(p[2]);
    if (Number.isNaN(r) || Number.isNaN(g) || Number.isNaN(b)) continue;
    if (count + 3 <= data.length) { data[count++] = r; data[count++] = g; data[count++] = b; }
  }
  if (!size) throw new Error('в файле нет LUT_3D_SIZE');
  if (count !== data.length) throw new Error(`файл повреждён: ${count / 3} из ${data.length / 3} точек`);
  for (let i = 0; i < 3; i++) if (!(dmax[i] > dmin[i])) dmax[i] = dmin[i] + 1;
  return { name, size, data, dmin, dmax };
}

function clog3Lut(size = 33) {
  const dec = (x) => {
    if (x < 0.097465473) return -(Math.pow(10, (0.12512219 - x) / 0.42889912) - 1) / 14.98325;
    if (x <= 0.15277891) return (x - 0.12512219) / 1.9754798;
    return (Math.pow(10, (x - 0.12240537) / 0.42889912) - 1) / 14.98325;
  };
  const tone = (lin) => {
    const l = Math.max(0, lin) * 1.15;
    const t = l * (1 + l / 16) / (1 + l);
    return Math.pow(Math.min(1, t), 1 / 2.4);
  };
  const data = new Float32Array(size * size * size * 3);
  let i = 0;
  const c = [0, 0, 0];
  for (let b = 0; b < size; b++) for (let g = 0; g < size; g++) for (let r = 0; r < size; r++) {
    c[0] = tone(dec(r / (size - 1))); c[1] = tone(dec(g / (size - 1))); c[2] = tone(dec(b / (size - 1)));
    const y = 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2];
    for (let k = 0; k < 3; k++) data[i++] = Math.min(1, Math.max(0, y + (c[k] - y) * 1.25));
  }
  return { name: 'C-Log3 → Rec.709', size, data, dmin: [0, 0, 0], dmax: [1, 1, 1] };
}

function lutApply(l, r, g, b, out) {
  const s = l.size - 1;
  const n = (v, ch) => Math.min(1, Math.max(0, (v - l.dmin[ch]) / (l.dmax[ch] - l.dmin[ch])));
  const x = n(r, 0) * s; const y = n(g, 1) * s; const z = n(b, 2) * s;
  const x0 = Math.min(x | 0, s - 1); const y0 = Math.min(y | 0, s - 1); const z0 = Math.min(z | 0, s - 1);
  const fx = x - x0; const fy = y - y0; const fz = z - z0;
  const S = l.size; const d = l.data;
  const at = (xi, yi, zi, c) => d[((zi * S + yi) * S + xi) * 3 + c];
  for (let c = 0; c < 3; c++) {
    const c00 = at(x0, y0, z0, c) + (at(x0 + 1, y0, z0, c) - at(x0, y0, z0, c)) * fx;
    const c10 = at(x0, y0 + 1, z0, c) + (at(x0 + 1, y0 + 1, z0, c) - at(x0, y0 + 1, z0, c)) * fx;
    const c01 = at(x0, y0, z0 + 1, c) + (at(x0 + 1, y0, z0 + 1, c) - at(x0, y0, z0 + 1, c)) * fx;
    const c11 = at(x0, y0 + 1, z0 + 1, c) + (at(x0 + 1, y0 + 1, z0 + 1, c) - at(x0, y0 + 1, z0 + 1, c)) * fx;
    const c0 = c00 + (c10 - c00) * fy; const c1 = c01 + (c11 - c01) * fy;
    out[c] = c0 + (c1 - c0) * fz;
  }
}

let cpuLut = null;

// ============================================================
//   WebGL2
// ============================================================

const VS = `#version 300 es
out vec2 vUv;
void main() {
  vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
  vUv = vec2(p.x, p.y);
  gl_Position = vec4(p.x * 2.0 - 1.0, 1.0 - p.y * 2.0, 0.0, 1.0);
}`;

const FS = `#version 300 es
precision highp float;
precision highp sampler3D;
in vec2 vUv;
out vec4 fragColor;
uniform sampler2D uImg;
uniform sampler3D uLut;
uniform float uLutSize;
uniform vec3 uDomMin;
uniform vec3 uDomMax;
uniform int uLutOn;
uniform int uMeasureLut;
uniform int uZebra;
uniform float uZebraLevel;
uniform int uFalse;
uniform int uPeak;
uniform float uPeakThresh;
uniform vec3 uPeakColor;
uniform int uMono;
uniform vec2 uTexel;
uniform float uPhase;

float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
vec3 applyLut(vec3 c) {
  vec3 x = clamp((c - uDomMin) / (uDomMax - uDomMin), 0.0, 1.0);
  vec3 uvw = x * ((uLutSize - 1.0) / uLutSize) + 0.5 / uLutSize;
  return texture(uLut, uvw).rgb;
}
vec3 falseColor(float y) {
  float ire = y * 100.0;
  if (ire < 2.5) return vec3(0.45, 0.0, 0.6);
  if (ire < 10.0) return vec3(0.0, 0.2, 1.0);
  if (ire < 20.0) return vec3(0.25, 0.6, 1.0);
  if (ire >= 38.0 && ire < 44.0) return vec3(0.0, 0.8, 0.2);
  if (ire >= 54.0 && ire < 58.0) return vec3(1.0, 0.45, 0.7);
  if (ire >= 93.0 && ire < 99.0) return vec3(1.0, 0.9, 0.0);
  if (ire >= 99.0) return vec3(1.0, 0.0, 0.0);
  return vec3(y * 0.85);
}
float sl(vec2 o) { return luma(texture(uImg, vUv + o * uTexel).rgb); }
void main() {
  vec3 src = texture(uImg, vUv).rgb;
  vec3 col = (uLutOn == 1) ? applyLut(src) : src;
  vec3 m = (uMeasureLut == 1) ? col : src;
  float y = luma(m);
  if (uFalse == 1) col = falseColor(y);
  else if (uMono == 1) col = vec3(luma(col));
  if (uZebra == 1 && y >= uZebraLevel) {
    float s = mod(gl_FragCoord.x + gl_FragCoord.y + uPhase, 16.0);
    if (s < 6.0) col = vec3(0.05); else if (s < 8.0) col = vec3(1.0);
  }
  if (uPeak == 1) {
    float tl = sl(vec2(-1.0, -1.0)); float t = sl(vec2(0.0, -1.0)); float tr = sl(vec2(1.0, -1.0));
    float l = sl(vec2(-1.0, 0.0)); float r = sl(vec2(1.0, 0.0));
    float bl = sl(vec2(-1.0, 1.0)); float b = sl(vec2(0.0, 1.0)); float br = sl(vec2(1.0, 1.0));
    float gx = -tl - 2.0 * l - bl + tr + 2.0 * r + br;
    float gy = -tl - 2.0 * t - tr + bl + 2.0 * b + br;
    float mag = length(vec2(gx, gy));
    if (mag > uPeakThresh) col = mix(col, uPeakColor, clamp((mag - uPeakThresh) * 6.0 + 0.6, 0.0, 1.0));
  }
  fragColor = vec4(col, 1.0);
}`;

let gl = null; let prog = null; let texImg = null; let texLut = null; let vao = null;
const U = {};
let imgW = 0; let imgH = 0;
let lutState = { size: 2, dmin: [0, 0, 0], dmax: [1, 1, 1], loaded: false };
let phase = 0;
let dirty = true;

function initGL() {
  const c = $('#gl');
  gl = c.getContext('webgl2', { antialias: false, alpha: false, premultipliedAlpha: false });
  if (!gl) return false;
  const compile = (type, src) => {
    const s = gl.createShader(type);
    gl.shaderSource(s, src);
    gl.compileShader(s);
    if (!gl.getShaderParameter(s, gl.COMPILE_STATUS)) throw new Error('Shader: ' + gl.getShaderInfoLog(s));
    return s;
  };
  prog = gl.createProgram();
  gl.attachShader(prog, compile(gl.VERTEX_SHADER, VS));
  gl.attachShader(prog, compile(gl.FRAGMENT_SHADER, FS));
  gl.linkProgram(prog);
  if (!gl.getProgramParameter(prog, gl.LINK_STATUS)) throw new Error('Link: ' + gl.getProgramInfoLog(prog));
  const n = gl.getProgramParameter(prog, gl.ACTIVE_UNIFORMS);
  for (let i = 0; i < n; i++) {
    const info = gl.getActiveUniform(prog, i);
    U[info.name] = gl.getUniformLocation(prog, info.name);
  }
  vao = gl.createVertexArray();

  texImg = gl.createTexture();
  gl.activeTexture(gl.TEXTURE0);
  gl.bindTexture(gl.TEXTURE_2D, texImg);
  for (const [k, v] of [[gl.TEXTURE_MIN_FILTER, gl.LINEAR], [gl.TEXTURE_MAG_FILTER, gl.LINEAR],
    [gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE], [gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE]]) gl.texParameteri(gl.TEXTURE_2D, k, v);

  texLut = gl.createTexture();
  gl.activeTexture(gl.TEXTURE1);
  gl.bindTexture(gl.TEXTURE_3D, texLut);
  for (const [k, v] of [[gl.TEXTURE_MIN_FILTER, gl.LINEAR], [gl.TEXTURE_MAG_FILTER, gl.LINEAR],
    [gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE], [gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE], [gl.TEXTURE_WRAP_R, gl.CLAMP_TO_EDGE]]) gl.texParameteri(gl.TEXTURE_3D, k, v);
  uploadLut(null);

  gl.useProgram(prog);
  gl.uniform1i(U.uImg, 0);
  gl.uniform1i(U.uLut, 1);
  return true;
}

function uploadLut(l) {
  const size = l ? l.size : 2;
  const n = size * size * size;
  const rgba = new Float32Array(n * 4);
  if (l) {
    for (let i = 0; i < n; i++) {
      rgba[i * 4] = l.data[i * 3]; rgba[i * 4 + 1] = l.data[i * 3 + 1]; rgba[i * 4 + 2] = l.data[i * 3 + 2]; rgba[i * 4 + 3] = 1;
    }
  } else {
    let i = 0;
    for (let b = 0; b < 2; b++) for (let g = 0; g < 2; g++) for (let r = 0; r < 2; r++) { rgba[i++] = r; rgba[i++] = g; rgba[i++] = b; rgba[i++] = 1; }
  }
  gl.activeTexture(gl.TEXTURE1);
  gl.bindTexture(gl.TEXTURE_3D, texLut);
  gl.pixelStorei(gl.UNPACK_ALIGNMENT, 1);
  gl.texImage3D(gl.TEXTURE_3D, 0, gl.RGBA16F, size, size, size, 0, gl.RGBA, gl.FLOAT, rgba);
  lutState = { size, dmin: l ? l.dmin : [0, 0, 0], dmax: l ? l.dmax : [1, 1, 1], loaded: !!l };
  dirty = true;
}

function uploadFrame(src) {
  gl.activeTexture(gl.TEXTURE0);
  gl.bindTexture(gl.TEXTURE_2D, texImg);
  gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL, false);
  gl.pixelStorei(gl.UNPACK_PREMULTIPLY_ALPHA_WEBGL, false);
  gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, src);
  imgW = src.width; imgH = src.height;
  dirty = true;
}

function fit(vw, vh, iw, ih, sq) {
  if (!iw || !ih) return { x: 0, y: 0, w: vw, h: vh };
  const a = (iw * sq) / ih;
  let w = vw; let h = vw / a;
  if (h > vh) { h = vh; w = vh * a; }
  return { x: (vw - w) / 2, y: (vh - h) / 2, w, h };
}

function resizeCanvases() {
  const dpr = window.devicePixelRatio || 1;
  for (const c of [$('#gl'), $('#ov')]) {
    const w = Math.round(c.clientWidth * dpr); const h = Math.round(c.clientHeight * dpr);
    if (c.width !== w || c.height !== h) { c.width = w; c.height = h; }
  }
}

function render() {
  resizeCanvases();
  const c = $('#gl');
  gl.viewport(0, 0, c.width, c.height);
  gl.clearColor(0, 0, 0, 1);
  gl.clear(gl.COLOR_BUFFER_BIT);
  if (imgW) {
    const r = fit(c.width, c.height, imgW, imgH, squeeze());
    const x = Math.round(r.x); const y = Math.round(r.y); const w = Math.round(r.w); const h = Math.round(r.h);
    gl.viewport(x, c.height - y - h, w, h);
    gl.useProgram(prog);
    gl.bindVertexArray(vao);
    gl.activeTexture(gl.TEXTURE0); gl.bindTexture(gl.TEXTURE_2D, texImg);
    gl.activeTexture(gl.TEXTURE1); gl.bindTexture(gl.TEXTURE_3D, texLut);
    gl.uniform1f(U.uLutSize, lutState.size);
    gl.uniform3fv(U.uDomMin, lutState.dmin);
    gl.uniform3fv(U.uDomMax, lutState.dmax);
    gl.uniform1i(U.uLutOn, T.lutOn && lutState.loaded ? 1 : 0);
    gl.uniform1i(U.uMeasureLut, T.measureOnLut ? 1 : 0);
    gl.uniform1i(U.uZebra, T.zebra ? 1 : 0);
    gl.uniform1f(U.uZebraLevel, T.zebraLevel);
    gl.uniform1i(U.uFalse, T.falseColor ? 1 : 0);
    gl.uniform1i(U.uPeak, T.peaking ? 1 : 0);
    gl.uniform1f(U.uPeakThresh, peakThresh());
    gl.uniform3fv(U.uPeakColor, PEAK_COLORS[T.peakColor] || PEAK_COLORS[0]);
    gl.uniform1i(U.uMono, T.mono ? 1 : 0);
    gl.uniform2f(U.uTexel, 1 / imgW, 1 / imgH);
    phase = (phase + 1.5) % 16;
    gl.uniform1f(U.uPhase, phase);
    gl.drawArrays(gl.TRIANGLES, 0, 3);
  }
  drawOverlay();
}

function loop() {
  if (dirty && mode) { dirty = false; render(); }
  requestAnimationFrame(loop);
}

// ============================================================
//   Скоупы
// ============================================================

const scopeCanvas = document.createElement('canvas');
const scopeCtx = scopeCanvas.getContext('2d', { willReadFrequently: true });
const waveCanvas = document.createElement('canvas');
waveCanvas.width = 256; waveCanvas.height = 128;
const waveCtx = waveCanvas.getContext('2d');
let scopes = null;
let lastScope = 0;

function computeScopes(src) {
  const sw = 256;
  const sh = Math.max(16, Math.min(256, Math.round((256 * src.height) / src.width)));
  if (scopeCanvas.width !== sw || scopeCanvas.height !== sh) { scopeCanvas.width = sw; scopeCanvas.height = sh; }
  scopeCtx.drawImage(src, 0, 0, sw, sh);
  const px = scopeCtx.getImageData(0, 0, sw, sh).data;
  const lut = T.lutOn && T.measureOnLut ? cpuLut : null;
  const tmp = [0, 0, 0];
  const hr = new Uint32Array(256); const hg = new Uint32Array(256); const hb = new Uint32Array(256); const hy = new Uint32Array(256);
  const WH = 128;
  const counts = new Uint16Array(sw * WH);
  for (let yy = 0; yy < sh; yy++) {
    for (let x = 0; x < sw; x++) {
      const i = (yy * sw + x) * 4;
      let r = px[i]; let g = px[i + 1]; let b = px[i + 2];
      if (lut) {
        lutApply(lut, r / 255, g / 255, b / 255, tmp);
        r = Math.min(255, Math.max(0, (tmp[0] * 255) | 0));
        g = Math.min(255, Math.max(0, (tmp[1] * 255) | 0));
        b = Math.min(255, Math.max(0, (tmp[2] * 255) | 0));
      }
      const l = Math.min(255, Math.max(0, (0.2126 * r + 0.7152 * g + 0.0722 * b) | 0));
      hr[r]++; hg[g]++; hb[b]++; hy[l]++;
      const row = WH - 1 - (((l * (WH - 1)) / 255) | 0);
      counts[row * sw + x]++;
    }
  }
  const img = waveCtx.createImageData(sw, WH);
  const k = 10 / sh;
  for (let i = 0; i < counts.length; i++) {
    const n = counts[i];
    if (!n) continue;
    const v = 40 + 215 * Math.min(1, n * k);
    img.data[i * 4] = v * 0.8; img.data[i * 4 + 1] = v; img.data[i * 4 + 2] = v * 0.85; img.data[i * 4 + 3] = 235;
  }
  waveCtx.putImageData(img, 0, 0);
  scopes = { hr, hg, hb, hy };
}

// ============================================================
//   Оверлей
// ============================================================

function drawOverlay() {
  const c = $('#ov');
  const ctx = c.getContext('2d');
  const dpr = window.devicePixelRatio || 1;
  ctx.setTransform(1, 0, 0, 1, 0, 0);
  ctx.clearRect(0, 0, c.width, c.height);
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  const W = c.clientWidth; const H = c.clientHeight;
  if (!imgW) return;
  const img = fit(W, H, imgW, imgH, squeeze());

  // Рамка формата.
  let tg = { ...img };
  const ratio = FRAME_RATIOS[T.frame] || 0;
  ctx.lineWidth = 1.2;
  ctx.strokeStyle = 'rgba(255,255,255,.72)';
  ctx.font = '11px Segoe UI, sans-serif';
  if (ratio > 0) {
    const ia = img.w / img.h;
    if (ratio < ia) { const w = img.h * ratio; tg = { x: img.x + (img.w - w) / 2, y: img.y, w, h: img.h }; } else { const h = img.w / ratio; tg = { x: img.x, y: img.y + (img.h - h) / 2, w: img.w, h }; }
    ctx.fillStyle = 'rgba(0,0,0,.6)';
    ctx.fillRect(img.x, img.y, img.w, tg.y - img.y);
    ctx.fillRect(img.x, tg.y + tg.h, img.w, img.y + img.h - (tg.y + tg.h));
    ctx.fillRect(img.x, tg.y, tg.x - img.x, tg.h);
    ctx.fillRect(tg.x + tg.w, tg.y, img.x + img.w - (tg.x + tg.w), tg.h);
    ctx.strokeRect(tg.x, tg.y, tg.w, tg.h);
    ctx.fillStyle = 'rgba(255,255,255,.85)';
    ctx.fillText(FRAME_NAMES[T.frame], tg.x + 6, tg.y + 15);
  }
  if (T.grid >= 1) {
    ctx.beginPath();
    for (let i = 1; i <= 2; i++) {
      const x = tg.x + (tg.w * i) / 3; const y = tg.y + (tg.h * i) / 3;
      ctx.moveTo(x, tg.y); ctx.lineTo(x, tg.y + tg.h);
      ctx.moveTo(tg.x, y); ctx.lineTo(tg.x + tg.w, y);
    }
    ctx.stroke();
  }
  if (T.grid >= 2) {
    const cx = tg.x + tg.w / 2; const cy = tg.y + tg.h / 2;
    ctx.beginPath(); ctx.moveTo(cx - 12, cy); ctx.lineTo(cx + 12, cy); ctx.moveTo(cx, cy - 12); ctx.lineTo(cx, cy + 12); ctx.stroke();
  }
  if (T.grid >= 3) {
    ctx.strokeRect(tg.x + tg.w * 0.05, tg.y + tg.h * 0.05, tg.w * 0.9, tg.h * 0.9);
    ctx.strokeRect(tg.x + tg.w * 0.1, tg.y + tg.h * 0.1, tg.w * 0.8, tg.h * 0.8);
  }
  if (cam.recording) {
    ctx.lineWidth = 4; ctx.strokeStyle = '#e53935';
    ctx.strokeRect(img.x + 2, img.y + 2, img.w - 4, img.h - 4);
  }
  if (T.falseColor) drawFalseLegend(ctx, img);

  const uiOn = !$('#top').classList.contains('off');
  const inset = uiOn ? 80 : 0;
  const bw = 230; const bh = 118; const m = 12;
  if (scopes && T.hist) drawHistogram(ctx, inset + m, H - m - bh, bw, bh);
  if (scopes && T.wave) drawWaveform(ctx, W - inset - m - bw, H - m - bh, bw, bh);
}

function roundBox(ctx, x, y, w, h) {
  ctx.fillStyle = 'rgba(0,0,0,.65)';
  ctx.beginPath();
  ctx.roundRect(x, y, w, h, 8);
  ctx.fill();
}

function histPath(ctx, h, max, x, y, w, hh) {
  ctx.beginPath();
  ctx.moveTo(x, y + hh);
  for (let i = 0; i < 256; i++) ctx.lineTo(x + (w * i) / 255, y + hh - hh * Math.min(1, h[i] / max));
  ctx.lineTo(x + w, y + hh);
  ctx.closePath();
}

function drawHistogram(ctx, x, y, w, h) {
  roundBox(ctx, x, y, w, h);
  const ix = x + 6; const iy = y + 6; const iw = w - 12; const ih = h - 12;
  let max = 1;
  for (let i = 2; i <= 253; i++) max = Math.max(max, scopes.hr[i], scopes.hg[i], scopes.hb[i], scopes.hy[i]);
  ctx.save();
  ctx.globalCompositeOperation = 'lighter';
  for (const [arr, col] of [[scopes.hr, 'rgba(255,48,48,.55)'], [scopes.hg, 'rgba(48,255,80,.55)'], [scopes.hb, 'rgba(48,112,255,.55)']]) {
    ctx.fillStyle = col; histPath(ctx, arr, max, ix, iy, iw, ih); ctx.fill();
  }
  ctx.restore();
  ctx.fillStyle = 'rgba(255,255,255,.33)';
  histPath(ctx, scopes.hy, max, ix, iy, iw, ih); ctx.fill();
  if (scopes.hy[255] || scopes.hr[255] || scopes.hg[255] || scopes.hb[255]) { ctx.fillStyle = '#e53935'; ctx.fillRect(ix + iw - 3, iy, 3, ih); }
  if (scopes.hy[0]) { ctx.fillStyle = '#3070ff'; ctx.fillRect(ix, iy, 3, ih); }
}

function drawWaveform(ctx, x, y, w, h) {
  roundBox(ctx, x, y, w, h);
  const ix = x + 24; const iy = y + 6; const iw = w - 30; const ih = h - 12;
  ctx.imageSmoothingEnabled = true;
  ctx.drawImage(waveCanvas, ix, iy, iw, ih);
  ctx.strokeStyle = 'rgba(255,255,255,.25)'; ctx.lineWidth = 0.8;
  ctx.fillStyle = 'rgba(255,255,255,.85)'; ctx.font = '10px Segoe UI, sans-serif';
  for (const ire of [0, 25, 50, 75, 100]) {
    const yy = iy + ih - (ih * ire) / 100;
    ctx.beginPath(); ctx.moveTo(ix, yy); ctx.lineTo(ix + iw, yy); ctx.stroke();
    ctx.fillText(String(ire), x + 4, yy + 3.5);
  }
}

function drawFalseLegend(ctx, img) {
  const items = [['#730099', '0'], ['#0033ff', '2.5'], ['#4099ff', '10'], ['#00cc33', '40'], ['#ff73b3', '55'], ['#ffe600', '93'], ['#ff0000', '99']];
  const cw = 38; const ch = 17;
  let x = img.x + img.w / 2 - (cw * items.length) / 2;
  const y = img.y + 8;
  ctx.font = 'bold 10px Segoe UI, sans-serif'; ctx.textAlign = 'center';
  for (const [col, t] of items) {
    ctx.fillStyle = col; ctx.fillRect(x, y, cw - 2, ch);
    ctx.fillStyle = '#000'; ctx.fillText(t, x + cw / 2 - 1, y + ch - 5);
    x += cw;
  }
  ctx.textAlign = 'start';
}

// ============================================================
//   Источники кадров
// ============================================================

let fpsCount = 0; let fpsT0 = performance.now();

function onFrame(src) {
  uploadFrame(src);
  const now = performance.now();
  if ((T.hist || T.wave) && now - lastScope >= 66) { lastScope = now; computeScopes(src); }
  fpsCount++;
  if (now - fpsT0 >= 1000) { $('#fps').textContent = Math.round((fpsCount * 1000) / (now - fpsT0)) + ' fps'; fpsCount = 0; fpsT0 = now; }
}

async function pumpFrames(token) {
  let lastId = 0;
  while (token === session) {
    try {
      const r = await fetch('/api/frame?after=' + lastId, { cache: 'no-store' });
      if (token !== session) break;
      if (r.status === 200) {
        lastId = parseInt(r.headers.get('X-Frame') || '0', 10) || lastId + 1;
        const bmp = await createImageBitmap(await r.blob());
        if (token === session) onFrame(bmp);
        bmp.close();
      } else if (r.status !== 204) {
        await sleep(400);
      }
    } catch (e) {
      await sleep(600);
    }
  }
}

async function pollState(token) {
  while (token === session) {
    try {
      const s = await (await fetch('/api/state', { cache: 'no-store' })).json();
      if (token !== session) break;
      applyState(s.props || {}, !!s.recording, s.status, !!s.live);
    } catch (e) {
      setStatus('Программа-сервер не отвечает', false);
    }
    await sleep(600);
  }
}

function applyState(props, recording, status, live) {
  if (recording && !cam.recording) recStart = performance.now();
  cam.props = props;
  cam.recording = recording;
  setStatus(live ? (mode === 'demo' ? 'Демо-режим' : 'Wi-Fi · ' + currentHost()) : status, live);
  updateProps();
  updateRec();
  dirty = true;
}

function currentHost() { return localStorage.getItem('ip') || ''; }

function setStatus(text, live) {
  $('#status').textContent = text || '—';
  $('#dot').className = 'dot ' + (live ? 'live' : 'wait');
}

// ---------- Демо ----------

const DEMO_ISO = ['100', '125', '160', '200', '250', '320', '400', '500', '640', '800', '1000', '1250', '1600', '2000', '2500', '3200', '4000', '5000', '6400', '12800'];
const DEMO_TV = ['1/25', '1/30', '1/40', '1/50', '1/60', '1/80', '1/100', '1/125', '1/160', '1/200', '1/250', '1/500', '1/1000'];
const DEMO_AV = ['f1.4', 'f1.8', 'f2.0', 'f2.8', 'f4.0', 'f5.6', 'f8.0', 'f11', 'f16'];
const demoState = {
  props: {
    iso: { current: '400', options: DEMO_ISO },
    shutter: { current: '1/50', options: DEMO_TV },
    aperture: { current: 'f4.0', options: DEMO_AV },
    wb: { current: 'colortemp', options: Object.keys(WB_NAMES) },
    kelvin: { current: '5600', options: Array.from({ length: 76 }, (_, i) => String(2500 + i * 100)) },
  },
  recording: false,
};
const demoScene = document.createElement('canvas'); demoScene.width = 960; demoScene.height = 540;
const demoOut = document.createElement('canvas'); demoOut.width = 960; demoOut.height = 540;
let demoTimer = null;

function demoGain() {
  const p = demoState.props;
  const iso = parseFloat(p.iso.current) || 400;
  const tvParts = p.shutter.current.split('/');
  const tv = tvParts.length === 2 ? parseFloat(tvParts[0]) / parseFloat(tvParts[1]) : parseFloat(tvParts[0]);
  const av = parseFloat(p.aperture.current.replace(/^f/i, '')) || 4;
  const ev = Math.log2(iso / 400) + Math.log2(tv / (1 / 50)) - 2 * Math.log2(av / 4);
  return Math.pow(2, ev * 0.35);
}

function drawDemoScene(t) {
  const c = demoScene.getContext('2d'); const W = 960; const H = 540;
  const g = c.createLinearGradient(0, 0, 0, H); g.addColorStop(0, 'rgb(118,120,124)'); g.addColorStop(1, 'rgb(78,76,74)');
  c.fillStyle = g; c.fillRect(0, 0, W, H);
  const bars = ['rgb(150,150,150)', 'rgb(150,146,98)', 'rgb(100,140,142)', 'rgb(98,138,96)', 'rgb(140,96,136)', 'rgb(140,94,92)', 'rgb(96,98,140)'];
  const bw = (W * 0.6) / bars.length;
  bars.forEach((col, i) => { c.fillStyle = col; c.fillRect(40 + i * bw, 40, bw - 4, 190); });
  const steps = 11; const sw = (W - 80) / steps;
  for (let i = 0; i < steps; i++) { const v = Math.min(255, 20 + i * 23); c.fillStyle = `rgb(${v},${v},${v})`; c.fillRect(40 + i * sw, H - 110, sw - 3, 70); }
  c.fillStyle = 'rgb(160,132,116)'; c.beginPath(); c.arc(W * 0.78, 135, 70, 0, Math.PI * 2); c.fill();
  const bx = W * 0.5 + Math.cos(t * 0.9) * W * 0.3; const by = H * 0.55 + Math.sin(t * 1.3) * 60;
  const rg = c.createRadialGradient(bx - 18, by - 18, 0, bx - 18, by - 18, 70); rg.addColorStop(0, '#fff'); rg.addColorStop(1, 'rgb(120,118,112)');
  c.fillStyle = rg; c.beginPath(); c.arc(bx, by, 62, 0, Math.PI * 2); c.fill();
  c.fillStyle = 'rgb(210,210,205)'; c.font = 'bold 30px Segoe UI, sans-serif'; c.fillText('1333 MONITOR · DEMO', 40, H * 0.55 - 70);
  const f = Math.floor(t * 25);
  const tc = [Math.floor(f / 90000), Math.floor(f / 1500) % 60, Math.floor(f / 25) % 60, f % 25].map((v) => String(v).padStart(2, '0')).join(':');
  c.font = '22px Consolas, monospace'; c.fillText(tc, 40, H * 0.55 - 36);
}

function demoTick() {
  const t = performance.now() / 1000;
  drawDemoScene(t);
  const o = demoOut.getContext('2d');
  o.filter = `brightness(${demoGain().toFixed(3)})`;
  o.drawImage(demoScene, 0, 0);
  o.filter = 'none';
  const p = demoState.props;
  if (p.wb.current === 'colortemp') {
    const warm = Math.pow((parseFloat(p.kelvin.current) || 5600) / 5600, 0.8);
    o.globalCompositeOperation = 'multiply';
    o.fillStyle = `rgb(${Math.min(255, 255 * warm)},${255},${Math.min(255, 255 / warm)})`;
    o.fillRect(0, 0, 960, 540);
    o.globalCompositeOperation = 'source-over';
  }
  onFrame(demoOut);
}

// ============================================================
//   Управление
// ============================================================

function updateProps() {
  const box = $('#props');
  if (box.childElementCount !== PROPS.length) {
    box.innerHTML = '';
    for (const p of PROPS) {
      const b = document.createElement('button');
      b.className = 'prop'; b.dataset.key = p.key;
      b.onclick = () => showPropPicker(p);
      box.appendChild(b);
    }
  }
  for (const b of box.children) {
    const v = cam.props[b.dataset.key];
    b.textContent = propLabel(b.dataset.key, v ? v.current : null);
  }
}

function showPropPicker(p) {
  const v = cam.props[p.key];
  let opts = v && v.options ? v.options : [];
  if (!opts.length && p.key === 'kelvin') opts = Array.from({ length: 76 }, (_, i) => String(2500 + i * 100));
  if (!opts.length) { toast('Камера не прислала список значений. Проверь видеорежим и режим M.'); return; }
  openMenu(p.title, opts.map((o) => ({
    label: propLabel(p.key, o, true),
    on: v && String(v.current) === String(o),
    action: () => setProp(p.key, o),
  })), opts.length > 10);
}

function setProp(key, value) {
  if (mode === 'demo') {
    demoState.props[key].current = value;
    applyState(demoState.props, demoState.recording, 'Демо-режим', true);
    return;
  }
  if (cam.props[key]) cam.props[key].current = value;
  updateProps();
  fetch('/api/set', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ prop: key, value }) });
}

function toggleRec() {
  const on = !cam.recording;
  if (mode === 'demo') {
    demoState.recording = on;
    applyState(demoState.props, on, 'Демо-режим', true);
    return;
  }
  fetch('/api/rec', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ on }) });
}

function updateRec() {
  const el = $('#rec'); const btn = $('#recBtn');
  if (cam.recording) {
    const s = Math.floor((performance.now() - recStart) / 1000);
    const blink = Math.floor(performance.now() / 500) % 2 === 0;
    el.textContent = `${blink ? '●' : ' '} REC ${String(Math.floor(s / 3600)).padStart(2, '0')}:${String(Math.floor(s / 60) % 60).padStart(2, '0')}:${String(s % 60).padStart(2, '0')}`;
    el.classList.add('on');
    if (btn) { btn.textContent = 'STOP'; btn.classList.add('on'); }
  } else {
    el.textContent = 'STBY';
    el.classList.remove('on');
    if (btn) { btn.textContent = 'REC'; btn.classList.remove('on'); }
  }
}

// ---------- Панели инструментов ----------

const TOOLS = {
  LUT: { tap: () => onLutTap(), more: () => showLutMenu() },
  ZEBRA: { tap: () => toggle('zebra'), more: () => zebraSettings() },
  FALSE: { tap: () => toggle('falseColor') },
  PEAK: { tap: () => toggle('peaking'), more: () => peakSettings() },
  MONO: { tap: () => toggle('mono') },
  HIST: { tap: () => toggle('hist') },
  WAVE: { tap: () => toggle('wave') },
  GRID: { tap: () => { T.grid = (T.grid + 1) % GRID_NAMES.length; refreshTools(); } },
  FRAME: { tap: () => { T.frame = (T.frame + 1) % FRAME_NAMES.length; refreshTools(); } },
  DESQ: { tap: () => { T.squeezeIdx = (T.squeezeIdx + 1) % SQUEEZE.length; refreshTools(); } },
  FULL: { tap: () => toggleFullscreen() },
  EXIT: { tap: () => exitMonitor() },
};

function toggle(k) { T[k] = !T[k]; refreshTools(); }

function buildRails() {
  const left = $('#left'); const right = $('#right');
  left.innerHTML = ''; right.innerHTML = '';
  const rec = document.createElement('button');
  rec.id = 'recBtn'; rec.className = 'recbtn'; rec.textContent = 'REC'; rec.onclick = toggleRec;
  right.appendChild(rec);
  const add = (parent, id) => {
    const b = document.createElement('button');
    b.className = 'tool'; b.dataset.id = id;
    b.onclick = () => TOOLS[id].tap();
    b.oncontextmenu = (e) => { e.preventDefault(); if (TOOLS[id].more) TOOLS[id].more(); };
    let timer = null;
    b.onpointerdown = (e) => { if (e.pointerType === 'touch' && TOOLS[id].more) timer = setTimeout(() => { timer = null; TOOLS[id].more(); }, 550); };
    b.onpointerup = b.onpointerleave = () => { if (timer) { clearTimeout(timer); timer = null; } };
    if (TOOLS[id].more) b.title = 'ПКМ — настройки';
    parent.appendChild(b);
  };
  ['LUT', 'ZEBRA', 'FALSE', 'PEAK', 'MONO'].forEach((id) => add(left, id));
  ['HIST', 'WAVE', 'GRID', 'FRAME', 'DESQ', 'FULL', 'EXIT'].forEach((id) => add(right, id));
}

function refreshTools() {
  const lutShort = T.lutName === '' ? 'нет' : T.lutName === BUILTIN ? 'C-Log3' : T.lutName.replace(/\.cube$/i, '').slice(0, 9);
  const sub = {
    LUT: [T.lutOn, lutShort],
    ZEBRA: [T.zebra, Math.round(T.zebraLevel * 100) + '%'],
    FALSE: [T.falseColor, ''],
    PEAK: [T.peaking, PEAK_NAMES[T.peakColor].slice(0, 4)],
    MONO: [T.mono, ''],
    HIST: [T.hist, ''],
    WAVE: [T.wave, ''],
    GRID: [T.grid > 0, GRID_NAMES[T.grid]],
    FRAME: [T.frame > 0, FRAME_NAMES[T.frame]],
    DESQ: [T.squeezeIdx > 0, squeeze() === 1 ? '1×' : squeeze().toFixed(2) + '×'],
    FULL: [!!document.fullscreenElement, ''],
    EXIT: [false, ''],
  };
  for (const b of document.querySelectorAll('.tool')) {
    const [on, s] = sub[b.dataset.id];
    b.textContent = s ? `${b.dataset.id}\n${s}` : b.dataset.id;
    b.classList.toggle('on', !!on);
  }
  if (!T.hist && !T.wave) scopes = scopes && null;
  saveTools();
  dirty = true;
}

function toggleUi() {
  for (const el of document.querySelectorAll('.ui')) el.classList.toggle('off');
  dirty = true;
}

function toggleFullscreen() {
  if (document.fullscreenElement) document.exitFullscreen(); else document.documentElement.requestFullscreen().catch(() => {});
}

// ---------- LUT-меню ----------

async function listLuts() {
  try { return await (await fetch('/api/luts', { cache: 'no-store' })).json(); } catch (e) { return []; }
}

function onLutTap() {
  if (!T.lutName || !cpuLut) showLutMenu(); else toggle('lutOn');
}

async function showLutMenu() {
  const files = await listLuts();
  const items = [];
  items.push({ label: 'Без LUT', on: !T.lutOn, action: () => { T.lutOn = false; refreshTools(); } });
  items.push({ label: 'C-Log3 → Rec.709 (встроенный)', on: T.lutOn && T.lutName === BUILTIN, action: () => selectLut(BUILTIN) });
  for (const f of files) items.push({ label: f.replace(/\.cube$/i, ''), on: T.lutOn && T.lutName === f, action: () => selectLut(f) });
  items.push({ label: '＋  Загрузить .cube…', action: () => $('#lutFile').click() });
  items.push({ label: (T.measureOnLut ? '☑' : '☐') + '  Зебра / false color / скоупы — по LUT', action: () => toggle('measureOnLut') });
  if (files.length) items.push({ label: '🗑  Удалить LUT…', action: () => deleteLutMenu(files) });
  openMenu('LUT', items);
}

function deleteLutMenu(files) {
  openMenu('Удалить LUT', files.map((f) => ({
    label: f.replace(/\.cube$/i, ''),
    action: async () => {
      await fetch('/api/luts/' + encodeURIComponent(f), { method: 'DELETE' });
      if (T.lutName === f) { T.lutName = ''; T.lutOn = false; cpuLut = null; uploadLut(null); }
      refreshTools();
      toast('LUT удалён');
    },
  })));
}

async function selectLut(name, enable = true) {
  try {
    let lut;
    if (name === BUILTIN) lut = clog3Lut();
    else {
      const r = await fetch('/api/luts/' + encodeURIComponent(name), { cache: 'no-store' });
      if (!r.ok) throw new Error('файл не найден');
      lut = parseCube(name, await r.text());
    }
    cpuLut = lut; uploadLut(lut);
    T.lutName = name; T.lutOn = enable;
  } catch (e) {
    toast('LUT не загружен: ' + e.message);
    T.lutName = ''; T.lutOn = false; cpuLut = null; uploadLut(null);
  }
  refreshTools();
}

$('#lutFile').addEventListener('change', async (e) => {
  const f = e.target.files[0];
  e.target.value = '';
  if (!f) return;
  try {
    const text = await f.text();
    parseCube(f.name, text);
    const r = await fetch('/api/luts?name=' + encodeURIComponent(f.name), { method: 'POST', body: text });
    const j = await r.json();
    toast('LUT добавлен: ' + j.name.replace(/\.cube$/i, ''));
    await selectLut(j.name);
  } catch (err) {
    toast('Не удалось загрузить LUT: ' + err.message);
  }
});

// ---------- Настройки инструментов ----------

function zebraSettings() {
  openSlider('Зебра: порог', 50, 100, Math.round(T.zebraLevel * 100), (v) => v + '%', (v) => { T.zebraLevel = v / 100; T.zebra = true; refreshTools(); });
}

function peakSettings() {
  const items = PEAK_NAMES.map((n, i) => ({ label: n, on: i === T.peakColor, action: () => { T.peakColor = i; T.peaking = true; refreshTools(); } }));
  items.push({ label: 'Чувствительность…', action: () => openSlider('Чувствительность пикинга', 1, 10, T.peakSens, String, (v) => { T.peakSens = v; T.peaking = true; refreshTools(); }) });
  openMenu('Фокус-пикинг', items);
}

// ---------- Модальные окна ----------

function openMenu(title, items, grid) {
  const m = $('#modal');
  m.querySelector('.title').textContent = title;
  const body = m.querySelector('.body');
  body.innerHTML = '';
  const box = document.createElement('div');
  if (grid) box.className = 'grid';
  for (const it of items) {
    const b = document.createElement('button');
    b.className = 'item' + (it.on ? ' on' : '');
    b.textContent = it.label;
    b.onclick = () => { closeMenu(); it.action(); };
    box.appendChild(b);
  }
  body.appendChild(box);
  m.hidden = false;
  const on = box.querySelector('.on');
  if (on) on.scrollIntoView({ block: 'center' });
}

function openSlider(title, min, max, value, fmt, onChange) {
  const m = $('#modal');
  m.querySelector('.title').textContent = title;
  const body = m.querySelector('.body');
  body.innerHTML = '';
  const val = document.createElement('div'); val.className = 'val'; val.textContent = fmt(value);
  const inp = document.createElement('input'); inp.type = 'range'; inp.min = min; inp.max = max; inp.value = value;
  inp.oninput = () => { const v = parseInt(inp.value, 10); val.textContent = fmt(v); onChange(v); };
  const ok = document.createElement('button'); ok.className = 'ok'; ok.textContent = 'Готово'; ok.onclick = closeMenu;
  body.append(val, inp, ok);
  m.hidden = false;
}

function closeMenu() { $('#modal').hidden = true; }
$('#modal').addEventListener('click', (e) => { if (e.target.id === 'modal') closeMenu(); });

let toastTimer = null;
function toast(text) {
  let el = document.querySelector('.toast');
  if (!el) { el = document.createElement('div'); el.className = 'toast'; document.body.appendChild(el); }
  el.textContent = text;
  el.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { el.hidden = true; }, 3500);
}

// ============================================================
//   Экраны
// ============================================================

function showMonitor() {
  $('#connect').hidden = true;
  $('#monitor').hidden = false;
  imgW = 0; imgH = 0; scopes = null;
  cam = { props: {}, recording: false };
  for (const el of document.querySelectorAll('.ui')) el.classList.remove('off');
  updateProps(); updateRec(); refreshTools();
  dirty = true;
}

async function startWifi() {
  const host = $('#ip').value.trim();
  if (!host) { toast('Введи IP камеры'); $('#ip').focus(); return; }
  localStorage.setItem('ip', host);
  try {
    const r = await fetch('/api/connect', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ host }) });
    if (!r.ok) { toast('Неверный адрес камеры'); return; }
  } catch (e) {
    toast('Программа-сервер не отвечает. Перезапусти 1333-Monitor.exe');
    return;
  }
  mode = 'wifi';
  const token = ++session;
  showMonitor();
  setStatus('Подключаюсь к ' + host + '…', false);
  pumpFrames(token);
  pollState(token);
}

function startDemo() {
  mode = 'demo';
  ++session;
  showMonitor();
  applyState(demoState.props, demoState.recording, 'Демо-режим', true);
  clearInterval(demoTimer);
  demoTimer = setInterval(demoTick, 33);
}

function exitMonitor() {
  if (mode === 'wifi') fetch('/api/disconnect', { method: 'POST' }).catch(() => {});
  clearInterval(demoTimer); demoTimer = null;
  ++session;
  mode = null;
  if (document.fullscreenElement) document.exitFullscreen().catch(() => {});
  $('#monitor').hidden = true;
  $('#connect').hidden = false;
  refreshConnectState();
}

async function refreshConnectState() {
  try {
    const s = await (await fetch('/api/state', { cache: 'no-store' })).json();
    $('#connState').textContent = s.connected ? s.status : 'Не подключено';
    $('#dotConn').className = 'dot ' + (s.live ? 'live' : s.connected ? 'wait' : '');
  } catch (e) { /* ignore */ }
}

// ---------- Клавиатура ----------

document.addEventListener('keydown', (e) => {
  if (e.key === 'Escape') { closeMenu(); return; }
  if (!mode || !$('#modal').hidden || e.target.tagName === 'INPUT') return;
  const k = e.key.toLowerCase();
  if (k === 'r' && e.shiftKey) toggleRec();
  else if (e.ctrlKey || e.altKey || e.metaKey) return;
  else if (k === 'l' || k === 'д') onLutTap();
  else if (k === 'z' || k === 'я') toggle('zebra');
  else if (k === 'c' || k === 'с') toggle('falseColor');
  else if (k === 'p' || k === 'з') toggle('peaking');
  else if (k === 'm' || k === 'ь') toggle('mono');
  else if (k === 'g' || k === 'п') TOOLS.GRID.tap();
  else if (k === '9') TOOLS.FRAME.tap();
  else if (k === 'h' || k === 'р') toggleUi();
  else if (k === 'f' || k === 'а') toggleFullscreen();
});

// ============================================================
//   Старт
// ============================================================

$('#btnConnect').onclick = startWifi;
$('#btnDemo').onclick = startDemo;
$('#ip').value = localStorage.getItem('ip') || '';
$('#ip').addEventListener('keydown', (e) => { if (e.key === 'Enter') startWifi(); });
$('#ov').addEventListener('click', () => { if (mode) toggleUi(); });
document.addEventListener('fullscreenchange', () => { refreshTools(); dirty = true; });
window.addEventListener('resize', () => { dirty = true; });
setInterval(() => { if (mode) { updateRec(); if (cam.recording) dirty = true; } }, 500);
setInterval(() => { if (!mode) refreshConnectState(); fetch('/api/ping').catch(() => {}); }, 5000);

try {
  if (!initGL()) throw new Error('WebGL2 недоступен');
} catch (e) {
  document.body.innerHTML = '<div style="padding:40px;font:16px Segoe UI">Не удалось запустить графику: ' + e.message +
    '<br>Обнови драйвер видеокарты или открой программу в свежем Microsoft Edge / Google Chrome.</div>';
  throw e;
}
buildRails();
refreshTools();
if (T.lutName) selectLut(T.lutName, T.lutOn);
refreshConnectState();
requestAnimationFrame(loop);
