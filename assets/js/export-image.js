/* ══════════════════════════════════════════════════════════
   export-image.js — 曲线图片导出（版式 · 朝向 · 图例）
   ──────────────────────────────────────────────────────────
   一次导出 = 一张合成图：
     表头（品牌 / 导出时间 / 标题 / 设备 / 数据范围）
     曲线本体（chart.renderOffscreen 按本图宽度重绘，不是截屏缩放）
     图例（色块 + 代号 + 末值 + 单位，列数按实测文字宽度算）

   ★ 朝向（用户 2026-10-31 要求）：竖屏导出竖图、横屏导出横图。
        portrait  360×640 → ×3 = 1080×1920  (9:16)
        landscape 640×360 → ×3 = 1920×1080 (16:9)
     横图不是把竖图拉宽：表头压成两行、图例摊成一行、曲线区吃到
     74% 的高度 —— 横向多出来的宽度全给曲线（同一段时间窗口内
     采样点铺得更开，可读性来自这里）。

   ⚠ 逻辑尺寸必须贴近手机（≈360 宽）：图表刻度字号是固定 px 的，
     直接按 1080 逻辑宽画会让字小到看不见 —— 靠 scale 放大才既保版式又出高清图。
   ⚠ 本模块不碰 DOM（只读 chart 实例与传入的文案），
     所以预览页（docs/preview-export.html）能跑出和 App 里**一模一样**的图。
   ══════════════════════════════════════════════════════════ */

import { fmtTime } from './chart.js';

const FONT_SANS = '-apple-system, "PingFang SC", "Noto Sans CJK SC", "Microsoft YaHei", sans-serif';
const FONT_MONO = 'ui-monospace, SFMono-Regular, Menlo, Consolas, monospace';

/* 两种版式的版式参数。
   fs = 曲线刻度字号倍数（横图更宽，同样的字号相对更小 → 抬 5%） */
export const EXPORT_PRESETS = {
  portrait:  { w: 360, h: 640, pad: 12, scale: 3, fs: 1 },
  landscape: { w: 640, h: 360, pad: 14, scale: 3, fs: 1.05 },
};

/** 当前朝向：只认视口长宽比（WebView / 浏览器 / 分屏都成立） */
export function exportOrientation() {
  return (window.innerWidth > window.innerHeight) ? 'landscape' : 'portrait';
}

/* 把主题里的半透明色（--tip-bg 是 50% 透明）抬到接近实色。
   屏幕上的浮层底下有曲线在动、半透明更好看；导出是**静图**，浮层压在细密的曲线/面积上
   半透明会糊成一片，数字读不清 —— 所以出图时抬到 .9。hex / 关键字原样返回。 */
function raiseAlpha(color, a = .9) {
  const m = /^rgba?\(([^)]+)\)$/i.exec(String(color).trim());
  if (!m) return color;
  const p = m[1].split(',').map(x => x.trim());
  return `rgba(${p[0]},${p[1]},${p[2]},${a})`;
}

/* ══════════ 主入口 ══════════
   o = {
     chart      : Chart 实例（取 store / colors / renderOffscreen）
     series     : 可见系列数组（调用方已按 showSmall 过滤）
     orientation: 'portrait' | 'landscape'（缺省按视口判）
     title, device, range, points, view   : 表头文案
     theme      : { bg, tx, tx2, tx3, line, tipBg, statBg, statHd, statLine, statTx, statTx3 }
     tip        : false = 不把读数浮层画进图里
     panels     : [{ spec, theme }] 额外画进图的浮层（测量窗 / 统计窗），
                  版式由 chart._paintPanel 负责；spec 见那里的注释
   } → HTMLCanvasElement */
export function buildExportImage(o) {
  const chart = o.chart;
  const orient = o.orientation || exportOrientation();
  const pre = EXPORT_PRESETS[orient] || EXPORT_PRESETS.portrait;
  const W = pre.w, H = pre.h, P = pre.pad, S = o.scale || pre.scale;
  const th = o.theme || {};
  const bg  = th.bg  || '#0e1319';
  const tx  = th.tx  || '#e6edf5';
  const tx2 = th.tx2 || '#9fb0c4';
  const tx3 = th.tx3 || '#5d6b80';
  const line = th.line || '#22303f';

  const cv = document.createElement('canvas');
  cv.width = Math.round(W * S);
  cv.height = Math.round(H * S);
  const c = cv.getContext('2d');
  c.setTransform(S, 0, 0, S, 0, 0);
  c.fillStyle = bg; c.fillRect(0, 0, W, H);

  /* ── 文本工具：一套 measure / fit / draw，保证「量出来的宽」就是「画出来的宽」── */
  const setFont = (size, s = {}) => {
    c.font = `${s.weight || 400} ${size}px ${s.mono ? FONT_MONO : FONT_SANS}`;
  };
  const measure = (str, s = {}) => { setFont(s.size ?? 10, s); return c.measureText(str).width; };
  const txt = (str, x, y, s = {}) => {
    setFont(s.size ?? 10, s);
    c.fillStyle = s.color || tx2;
    c.textAlign = s.align || 'left';
    c.textBaseline = 'alphabetic';
    c.fillText(str, x, y);
  };
  /* 放不下先缩字号（到 8px 为止），再不行截断加省略号 ——
     长 SN / 长标题 / 长设备串不顶出画面，也不挤掉别的字段 */
  const fitText = (str, x, y, s, maxW) => {
    if (!str) return;
    let size = s.size ?? 10;
    while (size > 8 && measure(str, { ...s, size }) > maxW) size -= 0.5;
    let out = str;
    if (measure(out, { ...s, size }) > maxW) {
      out = out.slice(0, -1);
      while (out.length > 2 && measure(out + '…', { ...s, size }) > maxW) out = out.slice(0, -1);
      out += '…';
    }
    txt(out, x, y, { ...s, size });
  };
  const hr = (y) => {
    c.strokeStyle = line; c.lineWidth = 1;
    c.beginPath(); c.moveTo(P, y); c.lineTo(W - P, y); c.stroke();
  };

  const avail = W - P * 2;

  /* ── 表头文案 ── */
  const d = new Date(), p2 = n => String(n).padStart(2, '0');
  const stampStr = `导出 ${d.getFullYear()}-${p2(d.getMonth() + 1)}-${p2(d.getDate())} `
                 + `${p2(d.getHours())}:${p2(d.getMinutes())}:${p2(d.getSeconds())}`;
  const titleStr = o.title || '实时测试曲线';
  const devStr = o.device || '';
  const metaStr = [o.range, o.points != null ? `${Number(o.points).toLocaleString('en-US')} 点` : '',
                   o.view].filter(Boolean).join(' · ');

  /* ── 表头：横屏两行（标题与设备同排）、竖屏四行 ── */
  let head;
  if (orient === 'landscape') {
    txt('RK Metter', P, 21, { size: 17, color: tx, weight: 700 });
    txt(stampStr, W - P, 20, { size: 9.5, color: tx3, align: 'right', mono: true });

    const titleW = measure(titleStr, { size: 14, weight: 600 });
    fitText(titleStr, P, 41, { size: 14, color: tx, weight: 600 }, avail);
    /* 设备串挂右侧：留给它的宽度 = 总宽 - 标题 - 一段安全间距 */
    const room = avail - titleW - 20;
    if (devStr && room >= 96) {
      fitText(devStr, W - P, 41, { size: 10, color: tx2, align: 'right' }, room);
      txt(metaStr, P, 57, { size: 9.5, color: tx3, mono: true });
    } else {
      /* 设备串太长 / 根本没有：第三行放设备，范围信息靠右 */
      const metaW = measure(metaStr, { size: 9.5, mono: true });
      txt(metaStr, P, 57, { size: 9.5, color: tx3, mono: true });
      if (devStr) fitText(devStr, W - P, 57, { size: 9.5, color: tx2, align: 'right' }, avail - metaW - 20);
    }
    head = 64;
  } else {
    txt('RK Metter', P, 22, { size: 16, color: tx, weight: 700 });
    txt(stampStr, W - P, 21, { size: 9, color: tx3, align: 'right', mono: true });
    fitText(titleStr, P, 43, { size: 13, color: tx, weight: 600 }, avail);
    fitText(devStr, P, 60, { size: 9.5, color: tx2 }, avail);
    fitText(metaStr, P, 77, { size: 9, color: tx3, mono: true }, avail);
    head = 86;
  }
  hr(head - 4);

  /* ── 图例版式：列数由**实测**文字宽度决定 ──
     cell = 色块 + 代号 + 末值（紧跟在代号后，不右推到列尾 —— 右推会在宽图里
     拉出一条几十像素的空沟，读的时候眼睛要横跨半个画面才配得上代号和数值）。
     列距 = 可用宽度 / 列数，所以 1 行能放下就摊满整行；竖图按宽度折成 2–3 列。 */
  const LG = { sw: 10, swGap: 6, codeGap: 8, rowH: 18, gap: 14, size: 9.5, vSize: 10.5 };
  /* 图例数值只保留 3 位小数：曲线图例是「读数一眼扫过去」，
     5 位小数（20.04903V）在该字号下会挤成一串、也读不出精度意义 ——
     需要全精度看曲线上的读数浮层 / CSV。 */
  const legendVal = (v, s) => {
    if (v == null || !isFinite(v)) return '—';
    return v.toFixed(Math.min(s.digits ?? 3, 3)) + s.unit;
  };
  const store = chart.store;
  const n = store ? store.size : 0;
  const items = (o.series || []).map(s => {
    const val = n ? legendVal(store.at(n - 1, s.id), s) : '—';
    return {
      code: s.code,
      val,
      color: chart._color ? chart._color(s) : s.color,
      cw: measure(s.code, { size: LG.size }),
      vw: measure(val, { size: LG.vSize, mono: true }),
    };
  });
  const cellMax = items.length
    ? Math.max(...items.map(it => LG.sw + LG.swGap + it.cw + LG.codeGap + it.vw))
    : 0;
  const nItems = items.length;
  /* 一行能塞下的最大列数（按实测 cell 宽算） */
  const maxCols = nItems
    ? Math.max(1, Math.min(nItems, Math.floor((avail + LG.gap) / (cellMax + LG.gap))))
    : 1;
  /* ⚠ 直接取 maxCols 会把 11 条排成 5/5/1 —— 最后一行吊着一个孤儿项，看着像没画完。
     先算最少要几行，再按行数反推列数（ceil(n/rows)）把每一项摊匀：11 条 → 4/4/3。 */
  const minRows = Math.max(1, Math.ceil(nItems / maxCols));
  const cols = nItems ? Math.max(1, Math.min(maxCols, Math.ceil(nItems / minRows))) : 1;
  const rows = Math.max(1, Math.ceil(nItems / cols));
  /* 3 行以上行距收一档（18 → 16.5px）：图例最多有 11 条（全系列全开），
     行距不收紧就要从曲线上再挖 6px 出去。10.5px 字配 16.5px 行距仍是 1.57 倍行高。 */
  const rowH = rows >= 3 ? 16.5 : LG.rowH;
  const footH = rowH * rows + 14;

  /* ── 曲线本体 ── */
  const chartH = H - head - footH;
  /* 浮层（测量窗 / 统计窗）主题：半透明底抬到 .9 再画，静图上才读得清数字 */
  const panelTheme = {
    bg: raiseAlpha(th.statBg || 'rgba(13,18,27,.5)', .9),
    hd: raiseAlpha(th.statHd || 'rgba(13,18,27,.8)', .95),
    line: th.statLine || line,
    tx: th.statTx || tx,
    tx2: th.statTx3 || tx3,
    tx3: th.statTx3 || tx3,
  };
  const chartCv = chart.renderOffscreen(W, chartH, S, bg, {
    tip: o.tip !== false,
    fontScale: pre.fs,
    tipTheme: {
      bg: raiseAlpha(th.tipBg || 'rgba(14,20,29,.5)', .9),
      line, tx, tx3,
    },
    panels: (o.panels || []).map(p => ({ spec: p.spec || p, theme: p.theme || panelTheme })),
  });
  c.drawImage(chartCv, 0, head, W, chartH);

  /* ── 图例 ── */
  hr(H - footH + 2);
  const colW = items.length ? avail / cols : avail;
  items.forEach((it, i) => {
    const x = P + (i % cols) * colW;
    const y = H - footH + 14 + ((i / cols) | 0) * rowH + 3;
    c.fillStyle = it.color;
    c.fillRect(x, y - 7, LG.sw, 3);
    txt(it.code, x + LG.sw + LG.swGap, y, { size: LG.size, color: tx3 });
    txt(it.val, x + LG.sw + LG.swGap + it.cw + LG.codeGap, y, { size: LG.vSize, color: tx, mono: true });
  });

  return cv;
}

/** 表头时间区间文案（CSV / 图片共用一套格式） */
export function rangeText(store) {
  const [a, b] = store.timeRange();
  return `${fmtTime(a)} ~ ${fmtTime(b)}`;
}
