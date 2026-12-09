/* ══════════════════════════════════════════════════════════
   color-picker.js — 曲线颜色选择面板
   ──────────────────────────────────────────────────────────
   为什么不直接用 <input type="color">（用户 2026-10-19）：
   WebView 里它弹的是系统 Material 取色对话框 —— 灰色方块 + 白底，
   跟本 App 的深色卡片语言完全两个世界，而且只有 8 个固定色。
   电脑上位机那套「标准色 + 色盘 + RGB」是对的，但切换生硬。

   这里改成自绘底部抽屉：
     · 三档 —— 标准色（6×8 常用色 + 系列色 + 灰阶）/ 色盘（HSV 环 + SV 方）/ RGB
     · 选色即生效：曲线、读数、chips 同帧跟着变，没有「确定」这一步
     · 动画只碰 transform / opacity（不触发布局），抽屉回弹、页签滑块、
       色块按压三条曲线统一 cubic-bezier(.22,1,.36,1)
     · 支持下拉关闭、系统返回键关闭（History 垫一层）、Esc（桌面预览用）

   依赖：无。样式在 app.css「曲线颜色」一节。
   ══════════════════════════════════════════════════════════ */

/* ── 颜色换算 ───────────────────────────────────────────── */
const clamp = (v, a, b) => Math.min(b, Math.max(a, v));

export function normalizeHex(v) {
  if (typeof v !== 'string') return null;
  let s = v.trim().replace(/^#/, '');
  if (/^[0-9a-f]{3}$/i.test(s)) s = s.split('').map(c => c + c).join('');
  if (!/^[0-9a-f]{6}$/i.test(s)) return null;
  return '#' + s.toLowerCase();
}

export function hexToRgb(hex) {
  const s = (normalizeHex(hex) || '#000000').slice(1);
  return {
    r: parseInt(s.slice(0, 2), 16),
    g: parseInt(s.slice(2, 4), 16),
    b: parseInt(s.slice(4, 6), 16),
  };
}

export function rgbToHex(r, g, b) {
  const h = n => clamp(Math.round(n), 0, 255).toString(16).padStart(2, '0');
  return '#' + h(r) + h(g) + h(b);
}

export function rgbToHsv(r, g, b) {
  r /= 255; g /= 255; b /= 255;
  const mx = Math.max(r, g, b), mn = Math.min(r, g, b), d = mx - mn;
  let h = 0;
  if (d) {
    if (mx === r) h = ((g - b) / d) % 6;
    else if (mx === g) h = (b - r) / d + 2;
    else h = (r - g) / d + 4;
    h *= 60;
    if (h < 0) h += 360;
  }
  return { h, s: mx ? d / mx : 0, v: mx };
}

export function hsvToRgb(h, s, v) {
  h = ((h % 360) + 360) % 360;
  const c = v * s, x = c * (1 - Math.abs((h / 60) % 2 - 1)), m = v - c;
  let r = 0, g = 0, b = 0;
  if (h < 60) { r = c; g = x; }
  else if (h < 120) { r = x; g = c; }
  else if (h < 180) { g = c; b = x; }
  else if (h < 240) { g = x; b = c; }
  else if (h < 300) { r = x; b = c; }
  else { r = c; b = x; }
  return { r: Math.round((r + m) * 255), g: Math.round((g + m) * 255), b: Math.round((b + m) * 255) };
}

function hsvToHex(h, s, v) {
  const c = hsvToRgb(h, s, v);
  return rgbToHex(c.r, c.g, c.b);
}

/** 在给定底色上选黑/白文字（预览条、色块角标用） */
function inkFor(r, g, b) {
  const y = 0.2126 * r + 0.7152 * g + 0.0722 * b;
  return y > 150 ? 'rgba(9,14,22,.86)' : 'rgba(255,255,255,.96)';
}

/* ── 标准色板 ─────────────────────────────────────────────
   6 行 × 8 列：亮/柔/深三档各 16 色，覆盖曲线常用的冷暖全段。
   比系统对话框的 8 色丰富得多，也跟电脑上位机的标准色盘对齐。 */
const STD_ROWS = [
  ['#ef4444', '#f97316', '#f59e0b', '#eab308', '#84cc16', '#22c55e', '#10b981', '#14b8a6'],
  ['#06b6d4', '#0ea5e9', '#3b82f6', '#6366f1', '#8b5cf6', '#a855f7', '#d946ef', '#ec4899'],
  ['#f87171', '#fb923c', '#fbbf24', '#facc15', '#a3e635', '#4ade80', '#34d399', '#2dd4bf'],
  ['#22d3ee', '#38bdf8', '#60a5fa', '#818cf8', '#a78bfa', '#c084fc', '#e879f9', '#f472b6'],
  ['#dc2626', '#ea580c', '#d97706', '#ca8a04', '#65a30d', '#16a34a', '#059669', '#0d9488'],
  ['#0891b2', '#0284c7', '#2563eb', '#4f46e5', '#7c3aed', '#9333ea', '#c026d3', '#db2777'],
];
const GRAYS = ['#ffffff', '#e5e7eb', '#9ca3af', '#6b7280', '#4b5563', '#374151', '#1f2937', '#111827', '#000000', '#0b0e14'];

/* ── 单例状态 ───────────────────────────────────────────── */
let el = null;                                   // 缓存的 DOM 引用
const S = {
  open: false,
  hex: '#22c55e',
  /** 打开面板时的颜色：取消（✕ / 点遮罩 / 返回键 / 下拉）用它回滚 */
  startHex: '#22c55e',
  hsv: { h: 142, s: 0.77, v: 0.77 },
  tab: 'std',
  opts: null,
  hist: false,                                   // 是否垫过一层 history
};

let emitRaf = 0;
let pendingEmit = false;

/** 把选中色推给业务方；一帧最多一次，拖动色盘不会把主线程刷爆 */
function emit() {
  pendingEmit = true;
  if (emitRaf) return;
  emitRaf = requestAnimationFrame(() => {
    emitRaf = 0;
    if (!pendingEmit) return;
    pendingEmit = false;
    try { S.opts?.onInput?.(S.hex); } catch (e) { console.error('[color]', e); }
  });
}

function flushEmit() {
  if (!pendingEmit) return;
  pendingEmit = false;
  if (emitRaf) { cancelAnimationFrame(emitRaf); emitRaf = 0; }
  try { S.opts?.onInput?.(S.hex); } catch (e) { console.error('[color]', e); }
}

/* ══════════════ DOM ══════════════ */
function build() {
  const host = document.createElement('div');
  host.className = 'cp-host';
  host.innerHTML = `
    <div class="cp-scrim"></div>
    <section class="cp-sheet" role="dialog" aria-modal="true" aria-label="选择曲线颜色" aria-hidden="true">
      <div class="cp-grab"><i></i></div>

      <header class="cp-hd">
        <span class="cp-dot"></span>
        <div class="cp-hd-txt">
          <b class="cp-title">选择颜色</b>
          <i class="cp-hexlabel">#22C55E</i>
        </div>
        <button class="cp-x" type="button" aria-label="关闭">
          <svg viewBox="0 0 24 24"><path d="M6.5 6.5l11 11M17.5 6.5l-11 11"/></svg>
        </button>
      </header>

      <div class="cp-preview">
        <span class="cp-prev-hex">#22C55E</span>
        <span class="cp-prev-rgb">34, 197, 94</span>
      </div>

      <div class="cp-tabs" role="tablist">
        <span class="cp-tab-ind"></span>
        <button class="cp-tab is-on" type="button" data-tab="std" role="tab">标准色</button>
        <button class="cp-tab" type="button" data-tab="wheel" role="tab">色盘</button>
        <button class="cp-tab" type="button" data-tab="rgb" role="tab">RGB</button>
      </div>

      <div class="cp-body">
        <div class="cp-pane is-on" data-pane="std">
          <div class="cp-group-t">曲线系列</div>
          <div class="cp-sw series" data-box="series"></div>
          <div class="cp-group-t">常用色</div>
          <div class="cp-sw" data-box="std"></div>
          <div class="cp-group-t">灰阶</div>
          <div class="cp-sw gray" data-box="gray"></div>
        </div>

        <div class="cp-pane" data-pane="wheel">
          <div class="cp-wheel-wrap">
            <canvas class="cp-wheel"></canvas>
            <div class="cp-hsv">
              <span>H<b class="cp-h">0°</b></span>
              <span>S<b class="cp-s">0%</b></span>
              <span>V<b class="cp-v">0%</b></span>
            </div>
          </div>
        </div>

        <div class="cp-pane" data-pane="rgb">
          ${['r', 'g', 'b'].map(ch => `
            <div class="cp-slider" data-ch="${ch}">
              <span>${ch.toUpperCase()}</span>
              <input class="cp-range" type="range" min="0" max="255" step="1" aria-label="${ch.toUpperCase()} 通道" />
              <input class="cp-num" type="text" inputmode="numeric" maxlength="3" autocomplete="off" aria-label="${ch.toUpperCase()} 数值" />
            </div>`).join('')}
          <div class="cp-hexrow">
            <span>HEX</span>
            <input class="cp-hexinp" type="text" maxlength="7" spellcheck="false" autocomplete="off" aria-label="十六进制颜色" />
          </div>
          <p class="cp-tip">拖动滑杆或直接输入数值，曲线会立刻跟着变色。</p>
        </div>
      </div>

      <footer class="cp-ft">
        <button class="btn ghost cp-reset" type="button">恢复默认</button>
        <button class="btn primary cp-done" type="button">保存</button>
      </footer>
    </section>`;
  document.body.appendChild(host);

  const q = s => host.querySelector(s);
  const refs = {
    host,
    scrim: q('.cp-scrim'),
    sheet: q('.cp-sheet'),
    grab: q('.cp-grab'),
    hd: q('.cp-hd'),
    dot: q('.cp-dot'),
    title: q('.cp-title'),
    hexLabel: q('.cp-hexlabel'),
    preview: q('.cp-preview'),
    prevHex: q('.cp-prev-hex'),
    prevRgb: q('.cp-prev-rgb'),
    tabs: q('.cp-tabs'),
    ind: q('.cp-tab-ind'),
    body: q('.cp-body'),
    wheel: q('.cp-wheel'),
    wheelWrap: q('.cp-wheel-wrap'),
    hsvH: q('.cp-h'),
    hsvS: q('.cp-s'),
    hsvV: q('.cp-v'),
    seriesBox: q('[data-box="series"]'),
    stdBox: q('[data-box="std"]'),
    grayBox: q('[data-box="gray"]'),
    hexInp: q('.cp-hexinp'),
    reset: q('.cp-reset'),
    done: q('.cp-done'),
    close: q('.cp-x'),
    panes: [...host.querySelectorAll('.cp-pane')],
  };

  refs.stdBox.innerHTML = STD_ROWS.flat().map(c => chipHtml(c)).join('');
  refs.grayBox.innerHTML = GRAYS.map(c => chipHtml(c)).join('');

  bind(refs);
  return refs;
}

function chipHtml(c) {
  return `<button class="cp-chip" type="button" data-hex="${c}" style="--c:${c}" aria-label="${c}"></button>`;
}

/* ══════════════ 事件绑定 ══════════════ */
function bind(r) {
  /* 点遮罩关闭：必须用 click 而不是 pointerdown ——
     pointerdown 当场把遮罩移除，随后的 pointerup/click 就落到下面整页上，
     会把设置页的开关/按钮也点一遍（用户 2026-10-19 反馈误触）。 */
  r.scrim.addEventListener('click', e => {
    e.preventDefault();
    e.stopPropagation();
    closeSheet({ commit: false });
  });
  r.close.addEventListener('click', () => closeSheet({ commit: false }));
  r.done.addEventListener('click', () => closeSheet({ commit: true }));
  r.reset.addEventListener('click', () => {
    const fb = normalizeHex(S.opts?.fallback || '');
    if (fb) setHex(fb);
  });

  r.tabs.addEventListener('click', e => {
    const b = e.target.closest('.cp-tab');
    if (!b || b.dataset.tab === S.tab) return;
    setTab(b.dataset.tab);
  });

  /* 色块：事件委托（两组共 60+ 个，别逐个挂） */
  r.host.addEventListener('click', e => {
    const chip = e.target.closest('.cp-chip');
    if (!chip) return;
    setHex(chip.dataset.hex);
  });

  /* 色盘 */
  bindWheel(r);

  /* 面板滚动：底边渐隐提示 */
  r.panes.forEach(p => p.addEventListener('scroll', () => updateScrollHint(p), { passive: true }));

  /* RGB 滑杆 + 数值 */
  r.sheet.querySelectorAll('.cp-slider').forEach(row => {
    const ch = row.dataset.ch;
    const range = row.querySelector('.cp-range');
    const num = row.querySelector('.cp-num');
    range.addEventListener('input', () => setChannel(ch, +range.value));
    num.addEventListener('input', () => {
      const v = num.value.trim();
      if (!/^\d{1,3}$/.test(v)) return;
      const n = clamp(+v, 0, 255);
      if (n !== +v) num.value = String(n);
      setChannel(ch, n);
    });
    num.addEventListener('blur', () => {
      if (!/^\d{1,3}$/.test(num.value.trim())) num.value = String(hexToRgb(S.hex)[ch]);
    });
  });

  /* HEX 输入：允许不带 #、允许 3 位缩写 */
  r.hexInp.addEventListener('input', () => {
    const n = normalizeHex(r.hexInp.value);
    if (n && n !== S.hex) setHex(n);
  });
  r.hexInp.addEventListener('blur', () => {
    r.hexInp.value = S.hex.toUpperCase();
  });

  /* 下拉关闭（只挂手柄 + 标题区，正文滚动不受影响） */
  const dragStart = e => {
    if (!S.open) return;
    /* 标题栏里的 ✕ 是按钮：不参与下拉手势，否则 pointer capture 会把 click 吃掉 */
    if (e.target.closest('button')) return;
    drag = { y: e.clientY, dy: 0, t: performance.now(), id: e.pointerId };
    r.sheet.classList.add('drag');
    try { e.currentTarget.setPointerCapture(e.pointerId); } catch {}
  };
  const dragMove = e => {
    if (!drag || e.pointerId !== drag.id) return;
    const dy = e.clientY - drag.y;
    drag.dy = dy;
    r.sheet.style.transform = `translateY(${dy < 0 ? dy * 0.22 : dy}px)`;
    /* 越往下拉，遮罩越淡 —— 手感上「已经在关」 */
    const k = clamp(dy / 320, 0, 1);
    r.scrim.style.opacity = String(1 - k * 0.7);
  };
  const dragEnd = e => {
    if (!drag || e.pointerId !== drag.id) return;
    const dy = drag.dy, dt = Math.max(1, performance.now() - drag.t), vy = dy / dt;
    drag = null;
    r.sheet.classList.remove('drag');
    r.scrim.style.opacity = '';
    if (dy > 110 || vy > 0.7) closeSheet({ commit: false });
    else r.sheet.style.transform = '';
  };
  for (const h of [r.grab, r.hd]) {
    h.addEventListener('pointerdown', dragStart);
    h.addEventListener('pointermove', dragMove);
    h.addEventListener('pointerup', dragEnd);
    h.addEventListener('pointercancel', dragEnd);
  }

  window.addEventListener('resize', () => {
    if (!S.open) return;
    layoutTabInd();
    sizeWheel();
    sync();
    updateScrollHints();
  });

  window.addEventListener('keydown', e => {
    if (S.open && e.key === 'Escape') closeSheet({ commit: false });
  });

  /* 系统返回键：打开时垫一层 history，返回 = 关抽屉而不是退出 App */
  window.addEventListener('popstate', () => {
    if (S.open) closeSheet({ viaPop: true, commit: false });
    else S.hist = false;
  });
}

let drag = null;

/* ══════════════ 色盘（HSV 环 + SV 方） ══════════════ */
const W = { size: 0, dpr: 1, ring: null };

function sizeWheel() {
  const r = el;
  /* 宽受抽屉内边距限制，高受面板可视高度限制 —— 短屏（≤680px）时不按宽算，
     否则色盘会比 .cp-body 高，H/S/V 读数被裁掉。 */
  const byW = (r.sheet.clientWidth || 360) - 56;
  const byH = (r.body.clientHeight || 300) - 34;
  const avail = Math.min(byW, 258, byH);
  const size = Math.max(120, Math.round(avail));
  const dpr = Math.min(3, window.devicePixelRatio || 1);
  if (W.size === size && W.dpr === dpr && r.wheel.width) return;
  W.size = size; W.dpr = dpr; W.ring = null;
  r.wheel.style.width = size + 'px';
  r.wheel.style.height = size + 'px';
  r.wheel.width = Math.round(size * dpr);
  r.wheel.height = Math.round(size * dpr);
  drawWheel();
}

function ringCanvas() {
  const { size, dpr } = W;
  const c = document.createElement('canvas');
  c.width = c.height = Math.round(size * dpr);
  const x = c.getContext('2d');
  x.setTransform(dpr, 0, 0, dpr, 0, 0);
  const R = size / 2, thick = Math.max(15, size * 0.088);
  /* 半径内缩 0.5px：外缘正好贴画布边时抗锯齿会被裁出一道细缝 */
  const rr = R - thick / 2 - 0.5;
  x.lineWidth = thick;
  x.lineCap = 'butt';
  for (let h = 0; h < 360; h++) {
    x.beginPath();
    /* 相邻弧多叠 1.1°：只叠 0.75° 时在 180° 附近会看到一道抗锯齿细缝 */
    x.arc(R, R, rr, (h - 1.1) * Math.PI / 180, (h + 1.1) * Math.PI / 180);
    x.strokeStyle = `hsl(${h},100%,50%)`;
    x.stroke();
  }
  /* 环内缘一道极淡的描边，让环与 SV 方之间有层次 */
  const rin = R - thick - 3;
  x.beginPath();
  x.arc(R, R, rin, 0, Math.PI * 2);
  x.strokeStyle = 'rgba(255,255,255,.10)';
  x.lineWidth = 1;
  x.stroke();
  return c;
}

function drawWheel() {
  if (!el) return;
  const cv = el.wheel;
  if (!W.size) return;
  const { size, dpr } = W;
  const ctx = cv.getContext('2d');
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  ctx.clearRect(0, 0, size, size);

  if (!W.ring) W.ring = ringCanvas();
  ctx.drawImage(W.ring, 0, 0, size, size);

  const R = size / 2;
  const thick = Math.max(15, size * 0.088);
  const rin = R - thick - 3;
  const half = (rin / Math.SQRT2) * 0.94;      // 方内接于内圆
  const x0 = R - half, y0 = R - half, side = half * 2;
  const h = S.hsv.h;

  /* 饱和度：左白 → 右纯色 */
  const g1 = ctx.createLinearGradient(x0, 0, x0 + side, 0);
  g1.addColorStop(0, '#ffffff');
  g1.addColorStop(1, `hsl(${h},100%,50%)`);
  roundRect(ctx, x0, y0, side, side, Math.max(6, size * 0.035));
  ctx.fillStyle = g1;
  ctx.fill();
  /* 明度：上透明 → 下黑 */
  const g2 = ctx.createLinearGradient(0, y0, 0, y0 + side);
  g2.addColorStop(0, 'rgba(0,0,0,0)');
  g2.addColorStop(1, '#000000');
  ctx.fillStyle = g2;
  ctx.fill();

  /* SV 手柄 */
  const sx = x0 + S.hsv.s * side;
  const sy = y0 + (1 - S.hsv.v) * side;
  ctx.beginPath();
  ctx.arc(sx, sy, 7, 0, Math.PI * 2);
  ctx.strokeStyle = 'rgba(0,0,0,.35)';
  ctx.lineWidth = 4;
  ctx.stroke();
  ctx.strokeStyle = '#fff';
  ctx.lineWidth = 2.5;
  ctx.stroke();

  /* 色相手柄：环上一个小圆，填当前纯色 */
  const a = h * Math.PI / 180;
  const hx = R + Math.cos(a) * (R - thick / 2);
  const hy = R + Math.sin(a) * (R - thick / 2);
  ctx.beginPath();
  ctx.arc(hx, hy, Math.max(6, thick / 2 - 4), 0, Math.PI * 2);
  ctx.fillStyle = `hsl(${h},100%,50%)`;
  ctx.fill();
  ctx.strokeStyle = 'rgba(0,0,0,.28)';
  ctx.lineWidth = 4;
  ctx.stroke();
  ctx.strokeStyle = '#fff';
  ctx.lineWidth = 2.5;
  ctx.stroke();
}

function roundRect(ctx, x, y, w, h, r) {
  r = Math.min(r, w / 2, h / 2);
  ctx.beginPath();
  ctx.moveTo(x + r, y);
  ctx.arcTo(x + w, y, x + w, y + h, r);
  ctx.arcTo(x + w, y + h, x, y + h, r);
  ctx.arcTo(x, y + h, x, y, r);
  ctx.arcTo(x, y, x + w, y, r);
  ctx.closePath();
}

function bindWheel(r) {
  let mode = null;
  const pos = e => {
    const b = r.wheel.getBoundingClientRect();
    return { x: e.clientX - b.left, y: e.clientY - b.top };
  };
  const apply = e => {
    const { x, y } = pos(e);
    const size = W.size, R = size / 2;
    const thick = Math.max(15, size * 0.088);
    const rin = R - thick - 3;
    const half = (rin / Math.SQRT2) * 0.94;
    if (mode === 'hue') {
      const ang = Math.atan2(y - R, x - R) * 180 / Math.PI;
      S.hsv.h = (ang + 360) % 360;
    } else if (mode === 'sv') {
      S.hsv.s = clamp((x - (R - half)) / (half * 2), 0, 1);
      S.hsv.v = 1 - clamp((y - (R - half)) / (half * 2), 0, 1);
    }
    S.hex = hsvToHex(S.hsv.h, S.hsv.s, S.hsv.v);
    sync();
    emit();
  };
  r.wheel.addEventListener('pointerdown', e => {
    e.preventDefault();
    const { x, y } = pos(e);
    const R = W.size / 2;
    const thick = Math.max(15, W.size * 0.088);
    const rin = R - thick - 3;
    const d = Math.hypot(x - R, y - R);
    mode = d >= rin - 2 ? 'hue' : 'sv';
    try { r.wheel.setPointerCapture(e.pointerId); } catch {}
    apply(e);
  });
  r.wheel.addEventListener('pointermove', e => { if (mode) { e.preventDefault(); apply(e); } });
  const end = () => { mode = null; };
  r.wheel.addEventListener('pointerup', end);
  r.wheel.addEventListener('pointercancel', end);
}

/* ══════════════ 状态 → UI ══════════════ */
function setHex(hex, { keepHsv = false } = {}) {
  const n = normalizeHex(hex);
  if (!n) return;
  if (n === S.hex) { sync(); return; }
  S.hex = n;
  if (!keepHsv) S.hsv = rgbToHsv(...Object.values(hexToRgb(n)));
  sync();
  emit();
}

function setChannel(ch, v) {
  const c = hexToRgb(S.hex);
  c[ch] = clamp(Math.round(v), 0, 255);
  setHex(rgbToHex(c.r, c.g, c.b));
}

function setTab(name, instant) {
  S.tab = name;
  el.host.querySelectorAll('.cp-tab').forEach(b => b.classList.toggle('is-on', b.dataset.tab === name));
  el.panes.forEach(p => p.classList.toggle('is-on', p.dataset.pane === name));
  layoutTabInd(instant);
  if (name === 'wheel') { sizeWheel(); drawWheel(); }
  requestAnimationFrame(updateScrollHints);
}

/** 还有内容在视口下面时才挂 is-more（底边渐隐），滚到底自动摘掉 */
function updateScrollHint(p) {
  if (!p) return;
  p.classList.toggle('is-more', p.scrollHeight - p.scrollTop - p.clientHeight > 4);
}
function updateScrollHints() {
  if (!el) return;
  el.panes.forEach(p => updateScrollHint(p));
}

function layoutTabInd(instant) {
  const b = el.tabs.querySelector('.cp-tab.is-on');
  if (!b) return;
  if (instant) el.ind.style.transition = 'none';
  el.ind.style.width = b.offsetWidth + 'px';
  el.ind.style.transform = `translateX(${b.offsetLeft}px)`;
  if (instant) requestAnimationFrame(() => { el.ind.style.transition = ''; });
}

function sync() {
  if (!el) return;
  const { r, g, b } = hexToRgb(S.hex);
  const upper = S.hex.toUpperCase();
  const rgbCss = (o) => `rgb(${o.r},${o.g},${o.b})`;

  el.sheet.style.setProperty('--c', S.hex);
  el.dot.style.background = S.hex;
  el.preview.style.background = S.hex;
  el.preview.style.color = inkFor(r, g, b);
  el.hexLabel.textContent = upper;
  el.prevHex.textContent = upper;
  el.prevRgb.textContent = `${r}, ${g}, ${b}`;

  /* 三个通道：滑杆底色 = 该通道 0→255 的渐变（保留其余两通道当前值） */
  el.sheet.querySelectorAll('.cp-slider').forEach(row => {
    const ch = row.dataset.ch;
    const lo = { r, g, b }, hi = { r, g, b };
    lo[ch] = 0; hi[ch] = 255;
    const range = row.querySelector('.cp-range');
    const num = row.querySelector('.cp-num');
    range.style.setProperty('--tr', `linear-gradient(90deg, ${rgbCss(lo)}, ${rgbCss(hi)})`);
    if (document.activeElement !== range) range.value = String({ r, g, b }[ch]);
    if (document.activeElement !== num) num.value = String({ r, g, b }[ch]);
  });

  if (document.activeElement !== el.hexInp) el.hexInp.value = upper;

  el.hsvH.textContent = Math.round(S.hsv.h) + '°';
  el.hsvS.textContent = Math.round(S.hsv.s * 100) + '%';
  el.hsvV.textContent = Math.round(S.hsv.v * 100) + '%';

  el.host.querySelectorAll('.cp-chip').forEach(c => {
    c.classList.toggle('on', c.dataset.hex.toLowerCase() === S.hex);
  });

  drawWheel();
}

/* ══════════════ 打开 / 关闭 ══════════════ */
export function openColorPicker(opts = {}) {
  if (!el) el = build();
  S.opts = opts;
  S.hex = normalizeHex(opts.color) || '#22c55e';
  S.startHex = S.hex;                            // 取消时回滚到这里
  S.hsv = rgbToHsv(...Object.values(hexToRgb(S.hex)));
  S.open = true;

  el.title.textContent = opts.title || '选择颜色';
  el.seriesBox.innerHTML = (opts.series || []).map(s =>
    `<button class="cp-chip" type="button" data-hex="${s.color}" style="--c:${s.color}" title="${s.name}" aria-label="${s.name}"></button>`
  ).join('');

  setTab('std', true);
  sync();

  el.scrim.classList.add('on');
  el.sheet.classList.remove('drag');
  el.sheet.style.transform = '';
  el.sheet.setAttribute('aria-hidden', 'false');
  /* 先让浏览器记住「在屏幕外」这一帧，再加 .on，transition 才会真正跑 */
  void el.sheet.offsetHeight;
  el.sheet.classList.add('on');

  if (!S.hist) {
    try { history.pushState({ cp: 1 }, ''); S.hist = true; } catch {}
  }
  requestAnimationFrame(() => { sizeWheel(); layoutTabInd(); sync(); updateScrollHints(); });
}

/**
 * 关闭面板。
 * commit=true  ：点「保存」——保留当前颜色，由业务方落盘
 * commit=false ：✕ / 点遮罩 / 返回键 / 下拉 / Esc ——把颜色回滚到打开时的值，不落盘
 * 选色过程中曲线和大数字卡会实时预览（这是刻意保留的即时反馈），
 * 但只有「保存」才写进配置。
 */
function closeSheet({ viaPop = false, commit = true } = {}) {
  if (!S.open) return;
  S.open = false;

  if (commit) {
    flushEmit();
  } else {
    /* 取消：先掐掉还没发出去的一帧，再把颜色退回 startHex，
       走同一条 onInput 通道让曲线 / 大数字卡 / 色块一起回滚 */
    pendingEmit = false;
    if (emitRaf) { cancelAnimationFrame(emitRaf); emitRaf = 0; }
    if (S.startHex && S.startHex !== S.hex) {
      S.hex = S.startHex;
      S.hsv = rgbToHsv(...Object.values(hexToRgb(S.hex)));
      try { S.opts?.onInput?.(S.hex); } catch (e) { console.error('[color]', e); }
    }
  }

  const cb = S.opts?.onClose;
  el.sheet.classList.remove('on');
  el.scrim.classList.remove('on');
  el.sheet.classList.remove('drag');
  el.sheet.style.transform = '';
  el.sheet.setAttribute('aria-hidden', 'true');
  if (!viaPop && S.hist) {
    S.hist = false;
    try { history.back(); } catch {}
  } else if (viaPop) {
    S.hist = false;
  }
  try { cb?.(commit ? S.hex : S.startHex, commit); } catch (e) { console.error('[color]', e); }
}
