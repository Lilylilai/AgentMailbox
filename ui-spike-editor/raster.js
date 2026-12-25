import {
  frame,
  bitmap,
  decorate,
  pack,
  expand,
  image,
  base64,
  digest,
} from "./catalog.js";
import { resolveFont, planLayout } from "./registry.js";
import { newDraft, contentBlocks, density, sizes, paperSizes, defaultSize, bodyDefaults } from "./draft.js";
import { preview } from "./images.js";

const fraction = { left: 0, center: 0.5, right: 1 };
const segmenter = new Intl.Segmenter("zh", { granularity: "grapheme" });
// Legacy layouts have no typography marker. A wire block never supplies local numeric styles.
export function textMetrics(layout, type, remote = null) {
  if (layout.typography !== density) {
    const dots = type === "heading" ? Math.round(layout.size * 1.12) : layout.size;
    return {dots, leading: layout.leading ?? 1.65};
  }
  const key = remote?.text_size ?? defaultSize(type);
  if (Object.hasOwn(paperSizes,key) && ["paragraph","verse"].includes(type)) return paperSizes[key];
  if (!Object.hasOwn(sizes, key) || (key === "display" && type !== "heading"))
    throw Error("INVALID_FORMAT");
  if (remote || key !== "standard") return sizes[key];
  return {dots: layout.size, leading: layout.leading};
}
export function densityEstimate(draft, assets) {
  const l=draft.layout, b=frame(draft.document.border);
  const ctx=bitmap(1).getContext("2d");
  ctx.font=l.size+"px "+resolveFont(l.font_id).css;
  const columns=Math.floor((b.content_width_dots || 336)/ctx.measureText("信").width);
  const height=layoutOf(draft,assets);
  const baseline=layoutOf({...draft,layout:{...l,typography:null,size:22,leading:1.65}},assets);
  return {height, columns, percent:Math.round(1000*(baseline-height)/baseline)/10};
}

// Alpha is measured ink coverage: 0 = paper, 255 = black. This version uses
// one inclusive cutoff for every text run. Assets never pass through this gate.
export const GLYPH_COVERAGE = 64;
export const GLYPH_RENDERER = "device_native_text_3x_v2/coverage_threshold_v1";
export function thresholdAlpha(rgba, minimum = GLYPH_COVERAGE) {
  if (!Number.isInteger(minimum) || minimum < 1 || minimum > 255)
    throw Error("INVALID_COVERAGE");
  for (let i=3; i<rgba.length; i+=4) rgba[i] = rgba[i]>=minimum ? 255 : 0;
}

export function deviceProof(content, height) {
  const rows=height*3;
  if (content.length!==144*rows) throw Error("INVALID_RASTER");
  const padded=new Uint8Array(156*rows);
  for (let y=0; y<rows; y++)
    padded.set(content.subarray(144*y,144*(y+1)),156*y+6);
  return image(1248,rows,expand(padded,1248,rows));
}

// All boundaries are integral device coordinates. The only reduction is this
// explicitly rounded 2x2 alpha integral. Direct mode is an offline control.
function drawGlyphLine(op, out, strip, mask, minimum, audit, gray) {
  const direct=audit?.mode==="native_direct";
  const factor=direct ? 1 : 2;
  const size=Number(op.font.match(/([0-9.]+)px/)[1]);
  const top=3*(op.y-Math.ceil(1.5*size)), rows=3*Math.ceil(2*size);
  strip.height=rows*factor;
  const ink=strip.getContext("2d",{willReadFrequently:true});
  if (direct) {
    ink.font=op.font.replace(/[0-9.]+px/, (size*3)+"px");
    ink.fillText(op.text,op.x*3,op.y*3-top);
  } else {
    // Keep the font shaper's logical advances, including Latin kerning.
    // This transform rasterizes glyphs on the 2304 strip. It never scales an image.
    ink.setTransform(6,0,0,6,0,0);
    ink.font=op.font;
    ink.fillText(op.text,op.x,op.y-top/3);
  }
  if (audit?.mode==="coverage" && !audit.fontGray) {
    const c=bitmap(strip.width,strip.height), g=c.getContext("2d");
    g.fillStyle="white";
    g.fillRect(0,0,c.width,c.height);
    g.drawImage(strip,0,0);
    audit.fontGray=c.toDataURL();
  }
  const source=ink.getImageData(0,0,strip.width,strip.height);
  const data=direct ? source : ink.createImageData(1152,rows);
  if (!direct) {
    const src=source.data, stride=4*strip.width;
    for (let y=0;y<rows;y++) for (let x=0;x<1152;x++) {
      const j=2*y*stride+8*x+3;
      data.data[4*(1152*y+x)+3]=(src[j]+src[j+4]+src[j+stride]+src[j+stride+4]+2)>>2;
    }
  }
  mask.height=rows;
  const m=mask.getContext("2d");
  if (gray) {
    m.putImageData(data,0,0);
    gray.drawImage(mask,0,top);
  }
  thresholdAlpha(data.data,minimum);
  m.putImageData(data,0,0);
  // Identity transform, 1152 -> 1152, integer translation only.
  out.drawImage(mask,0,top);
}

// Both the length meter and the final plate use this semantic layout. No DOM capture.
export function layoutOf(draft, assets, draw = false, incoming = null, trace = null, nativeThreshold = null, audit = null) {
  const doc = draft.document,
    l = draft.layout,
    b = frame(doc.border);
  const tight=l.typography===density && Object.values(paperSizes).find(s=>s.dots===l.size);
  const edge=tight && b==="none" ? tight.edge : 24;
  const inset = b.paper_insets || { left: 24, top: edge, bottom: edge };
  const width = b.content_width_dots || 336,
    font = resolveFont(l.font_id);
  const ctx = bitmap(1).getContext("2d"),
    ops = [],
    pins = [],
    blocks = [],
    typography = [];
  let y = inset.top,
    row;
  function flush() {
    if (!row) return;
    let x = inset.left + Math.round((width - row.width) * fraction[row.align]);
    for (const item of row.items) {
      ops.push({ x, y: y + item.top, source: item.source });
      x += item.w + 4;
    }
    y += row.height;
    row = null;
  }
  for (const block of incoming ?? contentBlocks(doc)) {
    if (block.type === "sticker") {
      const id = block.asset_id,
        style = l.images[id],
        a = assets.get(incoming ? block : id);
      if (!a) throw Error("草稿素材缺失，请重新选图");
      const pin = a.binding,
        p = pin?.print_style;
      const source = pin ? image(a.w, a.h, a.gray) : preview(a, style, width);
      const w = source.width,
        top = p?.margin_top_dots ?? 8,
        bottom = p?.margin_bottom_dots ?? 8;
      const align = p?.alignment;
      if (
        !p ||
        p.layout === "block" ||
        (row && (row.align !== align || row.width + 4 + w > width))
      )
        flush();
      if (!pin) {
        ops.push({
          x: inset.left + Math.round(((width - w) * style.position) / 100),
          y: y + top,
          source,
        });
        y += top + source.height + bottom;
      } else {
        row ??= { items: [], align, width: 0, height: 0 };
        row.width += w + (row.items.length ? 4 : 0);
        row.height = Math.max(row.height, top + source.height + bottom);
        row.items.push({ source, top, w });
        if (p.layout === "block") flush();
        pins.push({ ...pin, placement: block.slot });
      }
      blocks.push({ ...block, asset_id: pin?.asset_id || id });
      continue;
    }
    flush();
    blocks.push(block);
    if (block.type === "divider" || block.type === "spacer") {
      if (block.type === "divider") ops.push({ rule: true, y: y+10 });
      y += block.type === "spacer" && l.typography === density ?
        (tight ? tight.blank : Math.ceil(l.size*l.leading)) : 22;
      continue;
    }
    if(tight && blocks.length>1 && ["signature","paragraph","verse"].includes(block.type)
        && !["spacer","sticker"].includes(blocks.at(-2).type)) y+=tight.gap;
    const head = block.type === "heading";
    const {dots:size, leading} = textMetrics(l,block.type,incoming ? block : null);
    if (l.typography === density)
      typography.push({index:blocks.length-1,type:block.type,dots:size,leading});
    const line = Math.ceil(size * leading),
      align = head
        ? "center"
        : block.type === "signature"
          ? "right"
          : l.alignment ||
            (["card", "poem"].includes(doc.template_id) ? "center" : "left");
    ctx.font = (head ? "600 " : "") + size + "px " + font.css;
    const emit = (text,wrapped=false) => {
      const x =
        inset.left +
        Math.round((width - ctx.measureText(text).width) * fraction[align]);
      const baseline=y + Math.floor((line - size) / 2) + size - 2;
      if(trace) trace.push({text,wrapped,type:block.type,x,y,line,size,baseline,width});
      ops.push({
        x,
        y: baseline,
        text,
        font: ctx.font,
      });
      y += line;
    };
    let lastPara=false;
    for (const para of block.lines || (block.text || "").split("\n")) {
      if(tight && block.type==="paragraph") {
        if(!para) { y+=tight.blank; lastPara=false; continue; }
        if(lastPara) y+=tight.gap;
        lastPara=true;
      }
      let text = "";
      for (const { segment } of segmenter.segment(para)) {
        if (text && ctx.measureText(text + segment).width > width) {
          const parts = [...segmenter.segment(text)].map((s) => s.segment);
          const keep =
            /^[，。！？、：；）】》”’…,.!?]/u.test(segment) ||
            /[（【《“‘]$/u.test(text);
          const last = keep && parts.length > 1 ? parts.pop() : "";
          emit(parts.join(""),true);
          text = last;
        }
        text += segment;
      }
      emit(text);
    }
  }
  flush();
  const plan = planLayout(b, () => y - inset.top),
    height = Math.max(plan.total - 2*(24-edge), b.minimum_canvas_height_dots || 0);
  if (!draw) return height;
  if (height > 16384) throw Error("请分段导出，纸长超过 16384 点");
  // Replay one set of logical line breaks, baselines and asset positions.
  function paint(scale,threshold) {
    const canvas = bitmap(384*scale, height*scale),
      out = canvas.getContext("2d");
    const physical=scale===3;
    const direct=audit?.mode==="native_direct";
    const strip=physical ? bitmap(direct ? 1152 : 2304,1) : null;
    const mask=physical ? bitmap(1152,1) : null;
    const gray=physical && audit ? bitmap(1152,height*3).getContext("2d") : null;
    // A borderless dense page reserves 14/16 points at both ends, not 24.
    // Preserve the original clipping contract for pre-freeze legacy reviews.
    const bottom=b.paper_insets?.bottom ?? (incoming && !l.typography ? 24 : edge);
    for (const context of gray ? [out, gray] : [out]) {
      context.imageSmoothingEnabled=false;
      context.fillStyle="white";
      context.fillRect(0,0,canvas.width,canvas.height);
      context.save();
      context.beginPath();
      context.rect(inset.left*scale,inset.top*scale,width*scale,(height-inset.top-bottom)*scale);
      context.clip();
      context.fillStyle="black";
    }
    for (const op of ops) {
      if (op.rule) out.fillRect(inset.left*scale,op.y*scale,width*scale,2*scale);
      else if (op.source) out.drawImage(op.source,op.x*scale,op.y*scale,
        op.source.width*scale,op.source.height*scale);
      else if (physical) drawGlyphLine(op,out,strip,mask,threshold,audit,gray);
      else {
        out.font=op.font;
        out.fillText(op.text,op.x,op.y);
      }
    }
    if (gray) audit.gray=gray.canvas.toDataURL();
    out.restore();
    // Only border assets and legacy geometry still use logical coordinates.
    out.scale(scale,scale);
    decorate(canvas, b, height);
    if (incoming && doc.legacyBorder !== "none") {
      out.lineWidth=2;
      if (doc.legacyBorder === "tile") out.setLineDash([6, 5]);
      out.strokeRect(9, 9, 366, height-18);
    }
    // Text is already exactly black or transparent. Keep original photo handling.
    const result=pack(canvas,false,128);
    canvas.width = 0;
    return result;
  }
  const bytes = paint(1,128);
  // Fast editing stays logical. Bound the physical readback to the C2 raster limit.
  if (nativeThreshold !== null && height > 4481) throw Error("超出设备点阵预算，请分段");
  const native = nativeThreshold === null ? null : paint(3,nativeThreshold);
  return {
    height,
    bytes, native,
    canvas: image(384, height, expand(bytes, 384, height)),
    blocks,
    layout: {
      layout_version: "thermal-1",
      ...(l.typography===density ? {typography:density, text_metrics:typography} : {}),
      template_id: doc.template_id,
      renderer_id: native ? GLYPH_RENDERER : "layout_384",
      ...(native ? {coverage_threshold:nativeThreshold} : {}),
      threshold: 128,
      font_status: font.missing ? "fallback" : font.source_type==="imported" ? "FontFace.loaded" : "system",
      font_id: font.font_id,
      size: l.size,
      leading: l.leading ?? 1.65,
      alignment:
        l.alignment ||
        (["card", "poem"].includes(doc.template_id) ? "center" : "left"),
      border_id: doc.border,
      border_version: b.version || "none",
      stickers: pins,
      images: l.images,
      body_present: !!doc.slots.body.trim(),
    },
  };
}
export async function plate(record) {
  const { draft } = record;
  for (const [, asset] of record.assets)
    if (
      asset.binding &&
      (await digest(pack(image(asset.w, asset.h, asset.gray), true))) !==
        asset.binding.bitmap_hash
    )
      throw Error("表情版本损坏，请重新选择");
  const { height, bytes, native, blocks, layout } = layoutOf(
    draft,
    new Map(record.assets),
    true, null, null, GLYPH_COVERAGE,
  );
  return {
    canvas: deviceProof(native,height),
    request: {
      intent: crypto.randomUUID(),
      height,
      packed: base64(bytes), native: base64(native),
      layout,
      blocks,
    },
  };
}

import { initialize, pinRemoteLayout, bind, borders, current, defaults } from "./catalog.js";
import { fonts, stickerCatalog } from "./registry.js";

export async function renderIncoming(e,legacy=false) {
    const stickers = e.blocks.filter(b => b.type === "sticker");
    const {style, assets} = await pinRemoteLayout(e.template_id,
      stickers.map(b => ({key: b.asset_id, width:({S:96,M:144,L:192,hero:192})[b.size]})));
    // The envelope references exact stable IDs, never aliases or draft image keys.
    const pinned = new Map();
    stickers.forEach((block, i) => {
      const asset = assets[i];
      if (asset.binding.asset_id !== block.asset_id) throw Error("表情编号不匹配");
      pinned.set(block, asset);
    });
    // Modular frames must constrain wrapping before either raster is painted.
    // Keep the historical solid/dashed strokes exclusively for old envelopes.
    const lineBorder = e.border === "fine" || e.border === "tile";
    const doc = {template_id:e.template_id, border:lineBorder ? "none" : e.border,
      legacyBorder:lineBorder ? e.border : "none", slots:{body:" "}};
    // Before enqueue pins existed, review used the historical local template instead.
    const draft = {document:doc, layout:{...style,...(legacy?{}:bodyDefaults()),images:{}}};
    const mode=!legacy && /^mailbox\.density\.v1\.(micro|dense)$/.test(e.sender_hint)
      ? e.sender_hint.split(".").at(-1) : null;
    const renderBlocks=mode ? e.blocks.map(b=>["paragraph","verse"].includes(b.type) && b.text_size==="compact"
      ? {...b,text_size:mode} : b) : e.blocks;
    const body=renderBlocks.find(b=>b.type==="paragraph" || b.type==="verse");
    const profile=({...sizes,...paperSizes})[body?.text_size];
    if(profile && !legacy) Object.assign(draft.layout,{size:profile.dots,leading:profile.leading});
    const {bytes,native,height,layout} = layoutOf(draft, pinned, true, renderBlocks, null, legacy ? null : GLYPH_COVERAGE);
    layout.border_id = e.border;
    layout.body_present = e.blocks.some(b => b.text?.trim() || b.lines?.some(l => l.trim()));
    if (!layout.body_present && !assets.length) throw Error("投递缺少正文，请拒收。");
    return {height,packed:base64(bytes),layout,...(native ? {native:base64(native)} : {})};
}

// Runs on a separate, app-assets-only document. No host management port.
export async function lookup(request) {
  if (request.envelope) return renderIncoming(request.envelope);
  if (request.asset_id) {
    const {w,gray,binding:b}=await bind(request.asset_id,{remote:true,thumbnail:true,width:request.size});
    if(b.asset_id!==request.asset_id || w!==request.size) throw Error("素材不可用");
    return {packed:base64(pack(image(w,w,gray),true)),revision:b.revision_id,hash:b.content_hash};
  }
  let items=[];
  switch(request.kind) {
    case "stickers":
      items=stickerCatalog.filter(s=>s.enabled && s.allow_remote_use).map(s=>({
        id:s.asset_id,display_name:s.display_name,aliases:s.slot_id==="mailbox.sticker.confused" && current(s).source_type==="built_in"
          ? [...new Set([...s.remote_aliases,"？？？"])] : s.remote_aliases,category:s.category,
        tags:[s.category,s.category==="dog"?"狗":"猫"],revision:current(s).revision_id,
        recommended_width_dots:s.print_style.recommended_width_dots,has_thumbnail:true
      }));break;
    case "borders":
      items=[...borders.values()].map(b=>({id:b.border_id,display_name:b.title_zh,
        revision:b.version,category:b.category,content_insets:b.content_insets,tags:[b.selection]}));break;
    case "fonts":
      items=fonts.filter(f=>!f.unavailable).map(f=>({id:f.font_id,display_name:f.display_name,
        category:f.source_type,revision:f.font_id,tags:[f.source_type]}));break;
    case "templates":
      for(const [id,display_name] of Object.entries({note:"纸条",letter:"信件",poem:"诗歌",card:"卡片"})) {
        const style=defaults[id]||{};
        if(resolveFont(style.font_id).missing) continue;
        items.push({id,display_name,category:"template",tags:[id],
          revision:await digest(new TextEncoder().encode(JSON.stringify(style)))});
      }
      break;
    default: throw Error("未知目录");
  }
  return {items:items.map(item=>({allow_remote_use:true,has_thumbnail:false,...item}))};
}

if (typeof document!=="undefined" && document.documentElement.hasAttribute("data-mailbox-render")) {
  window.addEventListener("message",async event=>{
    if(!event.isTrusted || event.source || event.ports.length!==1) return;
    const reply=event.ports[0];
    try {
      await initialize();
      reply.postMessage(JSON.stringify(await lookup(JSON.parse(event.data))));
    } catch(error) {
      reply.postMessage(JSON.stringify({error:/素材|表情|上限/.test(error.message)?"ASSET_MISSING":"UNAVAILABLE"}));
    }
  },{once:true});
}

// Read-only comparison. No draft store writes and no dispatch until the normal confirmation.
export const sampleText = `阅读清单
一、先翻阅目录，标记想了解的问题。阅读正文时，记下每一节最重要的观点，并记录对应页码，便于回查。
二、选择一个案例，试着用自己的话概括。遇到生词时可以先记录上下文，读完这一段再查词典。
三、整理本周的阅读笔记，列出仍需讨论的问题。最后留一行空白，用来填写下次的阅读计划。`;
export function comparison(key) {
  const draft=newDraft();
  const {layout,document:{slots}}=draft;
  if(key==="A") {
    delete layout.typography;
    Object.assign(layout,{size:22,leading:1.65});
  } else if(key==="C") Object.assign(layout,{size:16,leading:sizes.compact.leading});
  else if(key!=="B") throw Error("未知校样");
  const trace=[];
  slots.body=sampleText;
  const bodyHeight=layoutOf(draft,new Map(),false,null,trace)-48;
  const full=trace.filter(r=>r.wrapped);
  const count=full.map(r=>Array.from(r.text).length);
  const lo=Math.min(...count), hi=Math.max(...count);
  const range=lo===hi ? String(lo) : lo+"–"+hi;
  const bodyMm=(bodyHeight*3*25.4/300).toFixed(1);
  slots.title=key+"  /  "+({A:"原版",B:"标准",C:"紧凑"})[key]+"  "+layout.size+" 点 × "+layout.leading.toFixed(2);
  slots.sender="正文 "+bodyHeight+" 点 · "+bodyMm+" mm\n满行 "+range+" 字（含标点）";
  return {draft,assets:[],trace,bodyHeight,range,bodyMm};
}
