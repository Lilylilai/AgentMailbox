import { draftStore } from "./draft.js";
import { stickerCatalog, fonts, resolveFont } from "./registry.js";

const originals = "design/original-stickers-v0.1/print-v1/",
  frames = "design/original-borders-v0.1/";
const suffix = {
  wronged: "aggrieved",
  hooray: "cheer",
  goodnight: "good-night",
  "head-pat": "pat",
};
const widths = [96, 144, 192];
export const borders = new Map();
export const defaults = {};
export const bitmap = (w, h = w) =>
  Object.assign(document.createElement("canvas"), { width: w, height: h });
export const base64 = (bytes) => {
  let text = "";
  for (let i = 0; i < bytes.length; i += 8192)
    text += String.fromCharCode(...bytes.subarray(i, i + 8192));
  return btoa(text);
};
export const unpack64 = (s) => Uint8Array.from(atob(s), (c) => c.charCodeAt(0));
export async function digest(bytes) {
  const hash = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(hash), (b) =>
    b.toString(16).padStart(2, "0"),
  ).join("");
}
export function pack(canvas, binary = false, threshold = 128) {
  const { width: w, height: h } = canvas;
  const data = canvas.getContext("2d").getImageData(0, 0, w, h).data,
    bytes = new Uint8Array((w * h) / 8);
  for (let i = 0; i < w * h; i++) {
    const v = data[4 * i];
    if (
      binary &&
      ((v !== 0 && v !== 255) ||
        data[4 * i + 3] !== 255 ||
        data[4 * i + 1] !== v ||
        data[4 * i + 2] !== v)
    )
      throw Error("非黑白母版");
    // Grayscale luminance over white, including alpha for transparent sources.
    const a = data[4*i+3];
    const light = 299*v + 587*data[4*i+1] + 114*data[4*i+2];
    if (binary ? v === 0 : light*a + 255000*(255-a) < threshold*255000) bytes[i >> 3] |= 128 >> i % 8;
  }
  return bytes;
}
export function image(w, h, gray) {
  const canvas = bitmap(w, h),
    ctx = canvas.getContext("2d"),
    pixels = ctx.createImageData(w, h);
  for (let i = 0; i < gray.length; i++) {
    pixels.data.fill(gray[i], 4 * i, 4 * i + 3);
    pixels.data[4 * i + 3] = 255;
  }
  ctx.putImageData(pixels, 0, 0);
  return canvas;
}
export function expand(bytes, w, h = w) {
  if (bytes.length * 8 !== w * h) throw Error("素材数据缺失");
  return Uint8Array.from({ length: w * h }, (_, i) =>
    bytes[i >> 3] & (128 >> i % 8) ? 0 : 255,
  );
}
async function png(path, w, h, expected) {
  const buffer = await (await fetch(path)).arrayBuffer();
  if (expected && (await digest(buffer)) !== expected)
    throw Error("素材校验失败");
  const src = await createImageBitmap(
    new Blob([buffer], { type: "image/png" }),
  );
  if (src.width !== w || src.height !== h) throw Error("素材尺寸错误");
  const c = bitmap(w, h);
  c.getContext("2d").drawImage(src, 0, 0);
  src.close();
  pack(c, true);
  return c;
}
export const current = (slot) =>
  slot.revisions.find((r) => r.revision_id === slot.current_revision_id);
export async function revision(slot, files, filename) {
  const id = crypto.randomUUID();
  const hashes = {};
  for (const w of widths) {
    expand(files[w], w);
    hashes[w] = await digest(files[w]);
  }
  return {
    slot_id: slot.slot_id,
    revision_id: id,
    content_hash: await digest(
      new TextEncoder().encode(JSON.stringify(hashes)),
    ),
    source_type: "local_custom",
    source_filename: filename,
    canonical: files,
    hashes,
    created_at: new Date().toISOString(),
    previous_revision_id: slot.current_revision_id,
  };
}
function builtIn(item) {
  const id = "mailbox.sticker." + (suffix[item.state] || item.state);
  const rev = item.asset_id + "@" + item.resource_version;
  const canonical = Object.fromEntries(
    item.rasters.map((r) => [r.width_dots, r]),
  );
  return {
    slot_id: id,
    asset_id: item.asset_id,
    display_name: item.name,
    remote_aliases: [item.state],
    category: item.subject,
    enabled: true,
    allow_remote_use: true,
    current_revision_id: rev,
    built_in_revision_id: rev,
    print_style: {
      recommended_width_dots: item.recommended_width_dots,
      alignment: "center",
      layout: "block",
      margin_top_dots: 8,
      margin_bottom_dots: 8,
      max_uses_per_document: 3,
      allow_remote_size_override: false,
    },
    revisions: [
      {
        slot_id: id,
        revision_id: rev,
        content_hash: item.master_sha256,
        source_type: "built_in",
        source_filename: item.master,
        canonical,
        created_at: "2026-01-01",
        previous_revision_id: null,
      },
    ],
  };
}
// Same private IndexedDB origin as drafts. No provider filenames or URLs.
const installed = new Map();
async function prepareFont(bytes) {
  if (!(bytes instanceof Uint8Array) || bytes.length < 12 || bytes.length > 8*1024*1024)
    throw Error("字体文件大小无效");
  const header = new DataView(bytes.buffer,bytes.byteOffset).getUint32(0);
  if (![0x00010000,0x4f54544f].includes(header)) throw Error("仅支持 TTF / OTF");
  const id = "font_" + await digest(bytes);
  const face = new FontFace(id, bytes);
  try { await face.load(); } catch { throw Error("此字体无法解析"); }
  return {id,face,bytes};
}
function register({id,face,bytes}) {
  document.fonts.add(face);
  installed.set(id,{face,bytes});
  fonts.push({font_id:id, display_name:"导入字体 " + id.slice(5,13), source_type:"imported",
    css_stack:[id],native_stack:[],fallback:{css:"sans-serif",native:"Typeface.SANS_SERIF"}});
}
export async function importFont(bytes) {
  const font = await prepareFont(bytes);
  if (!installed.has(font.id)) {
    if (installed.size >= 6) throw Error("最多保存六款导入字体");
    await draftStore([...installed.values()].map(v=>v.bytes).concat([bytes]),"fonts");
    register(font);
  }
  return font.id;
}
export async function deleteFont(id) {
  if (!installed.has(id)) throw Error("只能删除导入字体");
  await draftStore([...installed].filter(([key])=>key!==id).map(([,v])=>v.bytes),"fonts");
  document.fonts.delete(installed.get(id).face);
  installed.delete(id);
  fonts.splice(fonts.findIndex(f=>f.font_id===id),1);
}
export async function initialize() {
  for (const bytes of (await draftStore(undefined,"fonts")) || []) {
    try { register(await prepareFont(bytes)); }
    catch { fonts.push({font_id:"missing_"+fonts.length,display_name:"导入字体不可用 · 解析失败",unavailable:true}); }
  }
  const [a, b, saved, styles] = await Promise.all([
    fetch(originals + "manifest.json").then((r) => r.json()),
    fetch(frames + "manifest.json").then((r) => r.json()),
    draftStore(undefined, "slots"),
    draftStore(undefined, "styles"),
  ]);
  Object.assign(defaults, styles);
  for (const item of a.assets) {
    const slot = builtIn(item);
    const old = saved?.find((s) => s.slot_id === slot.slot_id);
    stickerCatalog.push(old || slot);
  }
  for (const bdr of b.borders) {
    borders.set(bdr.border_id, bdr);
    await Promise.all(
      Object.values(bdr.components).map(async (p) => {
        p.image = await png(
          frames + p.thermal_png,
          p.width_dots,
          p.height_dots,
        );
      }),
    );
  }
}
const normalize = (s) => s.trim().normalize("NFKC").toLowerCase();
export async function saveSlot(slot) {
  const list = stickerCatalog.map((s) =>
    s.slot_id === slot.slot_id ? slot : s,
  );
  const aliases = list.flatMap((s) =>
    [s.slot_id, s.asset_id, ...s.remote_aliases].map(normalize),
  );
  if (
    !slot.display_name.trim() ||
    aliases.some((s) => !s || s.length > 64) ||
    new Set(aliases).size !== aliases.length
  )
    throw Error("请填写名称，别名不能重复或占用已有编号。");
  const p = slot.print_style;
  if (
    !widths.includes(p.recommended_width_dots) ||
    !["left", "center", "right"].includes(p.alignment) ||
    !["inline", "block"].includes(p.layout) ||
    ![p.margin_top_dots, p.margin_bottom_dots].every(
      (v) => Number.isInteger(v) && v >= 0 && v <= 64,
    ) ||
    ![1, 2, 3].includes(p.max_uses_per_document) ||
    !current(slot)
  )
    throw Error("打印样式或版本无效");
  await draftStore(list, "slots");
  stickerCatalog.splice(0, list.length, ...list);
}
// Private resolver only. The API does not grant catalog management or accept style objects.
export async function bind(
  key,
  {
    remote = false,
    width,
    uses = 0,
    thumbnail = false,
    includeDisabled = false,
    builtIn = false,
  } = {},
) {
  const slot = stickerCatalog.find((s) =>
    [s.slot_id, s.asset_id, ...s.remote_aliases]
      .map(normalize)
      .includes(normalize(key)),
  );
  if (
    !slot ||
    (!slot.enabled && (!includeDisabled || remote)) ||
    (remote && !slot.allow_remote_use)
  )
    throw Error("素材不可用");
  const style = { ...slot.print_style };
  if (uses >= style.max_uses_per_document) throw Error("已到本稿使用上限");
  if (
    width &&
    widths.includes(width) &&
    (!remote || thumbnail || style.allow_remote_size_override)
  )
    style.recommended_width_dots = width;
  const w = style.recommended_width_dots,
    r = builtIn ? slot.revisions[0] : current(slot),
    file = r.canonical[w];
  const bytes =
    r.source_type === "built_in"
      ? pack(await png(originals + file.path, w, w, file.png_sha256), true)
      : file;
  const hash = await digest(bytes);
  if (r.hashes && hash !== r.hashes[w]) throw Error("素材损坏");
  return {
    w,
    h: w,
    gray: expand(bytes, w),
    binding: {
      slot_id: slot.slot_id,
      asset_id: slot.asset_id,
      revision_id: r.revision_id,
      content_hash: r.content_hash,
      bitmap_hash: hash,
      print_style: style,
    },
  };
}
export function frame(id) {
  if (id === "none") return "none";
  if (!borders.has(id)) throw Error("边框素材缺失");
  return borders.get(id);
}
export function decorate(c, b, logicalHeight = c.height) {
  if (b === "none") return;
  const ctx = c.getContext("2d"),
    h = logicalHeight;
  if (h < b.minimum_canvas_height_dots) throw Error("纸长不足");
  ctx.save();
  ctx.globalCompositeOperation = "multiply";
  for (const [key, p] of Object.entries(b.components)) {
    const w = p.width_dots,
      n = p.height_dots,
      x = key.endsWith("right") ? 384 - w : 0;
    if (!p.rail_slices)
      ctx.drawImage(p.image, x, key.startsWith("bottom") ? h - n : 0);
    else {
      const {
        leading_dots: l,
        repeat_dots: r,
        trailing_dots: t,
      } = p.rail_slices;
      let y = b.components.top.height_dots;
      const end = h - b.components.bottom.height_dots - t;
      function slice(start, len) {
        if (len) ctx.drawImage(p.image, 0, start, w, len, x, y, w, len);
        y += len;
      }
      slice(0, l);
      while (y < end) slice(l, Math.min(r, end - y));
      slice(l + r, t);
    }
  }
  ctx.restore();
}

// Private to the review page. Never publish catalog access on Window or MCP.
// Capture the whole batch synchronously, before the first PNG decode can yield to a rename.
export async function pinRemoteLayout(template, requests) {
  if (
    !["note", "letter", "poem", "card"].includes(template) ||
    requests.length > (template === "card" ? 2 : 3)
  )
    throw Error("模板或素材数量错误");
  const style = structuredClone(
    defaults[template] || {
      font_id: "system",
      size: 22,
      leading: 1.65,
      alignment: ["card", "poem"].includes(template) ? "center" : "left",
    },
  );
  if (resolveFont(style.font_id).missing) throw Error("模板字体不可用，请在本机重新选择");
  const jobs = requests.map(({ key, width }) =>
    bind(key, { remote: true, width }),
  );
  const assets = await Promise.all(jobs);
  for (const { binding: p } of assets)
    if (
      assets.filter((a) => a.binding.slot_id === p.slot_id).length >
      p.print_style.max_uses_per_document
    )
      throw Error("已到本稿使用上限");
  return { template_id: template, style, assets };
}
