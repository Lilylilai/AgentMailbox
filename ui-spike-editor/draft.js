import { clearBorder, resolveFont } from "./registry.js";

export const templates = {
  note: { fields: ["body"], chars: 200, mm: 120 },
  letter: { fields: ["title", "recipient", "body", "sender"], chars: 1000, mm: 300 },
  poem: { fields: ["title", "body", "sender"], chars: 600, mm: 300 },
  card: { fields: ["title", "body", "sender"], chars: 300, mm: 180 },
};

export const density = "thermal-density-1";
export const paperSizes = {
  dense: {dots:14, leading:1.30, edge:16, gap:3, blank:9},
  micro: {dots:13, leading:1.26, edge:14, gap:2, blank:7},
};
export const sizes = {
  compact: {dots:16, leading:1.45},
  standard: {dots:18, leading:1.50},
  large: {dots:22, leading:1.45},
  display: {dots:28, leading:1.35},
};
export function defaultSize(type) {
  if (type === "heading") return "large";
  if (type === "signature" || type === "date") return "compact";
  return "standard";
}
export function bodyDefaults() {
  return {typography:density, size:sizes.standard.dots, leading:sizes.standard.leading};
}

export function newDraft() {
  return {
    version: 2,
    document: {
      template_id: "letter", border: "none",
      slots: { title: "", recipient: "", body: "", sender: "" },
      stickers: [],
    },
    layout: { font_id: "system", ...bodyDefaults(), images: {} },
  };
}
export const stickers = doc => doc.stickers;
export const body = doc => doc.slots.body;

// Inactive slots survive switching templates but never enter the output or budget.
export function contentBlocks(doc) {
  const fields = templates[doc.template_id].fields;
  const blocks = [];
  const optional = (slot, type) => {
    const text = doc.slots[slot];
    if (fields.includes(slot) && text.trim()) blocks.push({ type, text });
  };
  optional("title", "heading");
  optional("recipient", "salutation");
  blocks.push(...stickers(doc).filter(b => b.slot === "above_body"));
  const text = body(doc);
  if (text.trim()) {
    const lines = text.split("\n");
    if (doc.template_id === "poem") blocks.push({ type: "verse", lines });
    else for (const line of lines) {
      blocks.push(line ? { type: "paragraph", text: line } : { type: "spacer" });
    }
  }
  blocks.push(...stickers(doc).filter(b => b.slot === "below_body"));
  optional("sender", "signature");
  return blocks;
}

// Content projection only. No envelope, hash, preview or print authorization in WebView.
export function projectContent(doc) {
  if (!body(doc).trim() || doc.border !== "none") return null;
  return { template_id: doc.template_id, border: "none", blocks: contentBlocks(doc) };
}

export function migrateDraft(old) {
  const draft = newDraft();
  const { document: doc, layout } = old;
  const { template_id, blocks } = doc;
  if (!Object.hasOwn(templates, template_id)) throw Error("Unknown template");
  draft.document.template_id = template_id;
  draft.layout.images = structuredClone(layout.images);
  // Missing profile identifies old drafts, including those with a custom leading.
  if (layout.typography !== density) delete draft.layout.typography;
  draft.layout.size = layout.size;
  draft.layout.leading = layout.leading ?? (layout.typography === density ? 1.5 : 1.65);
  draft.layout.font_id = resolveFont(layout.font_id).font_id;
  if (old.version === 2) {
    draft.document.slots = structuredClone(doc.slots);
    draft.document.stickers = structuredClone(doc.stickers);
  } else if (old.version == null && Array.isArray(blocks)) {

    const read = type => blocks.find(b => b.type === type)?.text || "";
    const text = blocks.filter(b => ["paragraph", "verse", "spacer"].includes(b.type))
      .map(b => b.lines ? b.lines.join("\n") : b.text || "").join("\n");
    draft.document.slots = {
      title: read("heading"),
      recipient: read("salutation"),
      body: text,
      sender: read("signature"),
    };
    draft.document.stickers = structuredClone(blocks.filter(b => b.type === "sticker"));
  } else throw Error("Unknown draft version");
  clearBorder(draft);
  if (old.version===2 && layout.layout_version==="thermal-1") {
    Object.assign(draft.layout,{layout_version:layout.layout_version,alignment:layout.alignment});
    draft.document.border=doc.border;
  }
  return draft;
}

export function estimate(doc, height) {
  const limit = templates[doc.template_id];
  const mm = (height * 25.4) / 203;
  let chars = 0,
    lines = 0,
    verse = 0;
  for (const block of contentBlocks(doc)) {
    const rows = block.lines || (block.text ? block.text.split("\n") : []);
    if (block.lines) verse += rows.length;
    lines += rows.length;
    for (const row of rows) chars += Array.from(row.normalize("NFC")).length;
  }
  const warnings = [];
  if (mm > limit.mm) warnings.push("预计超过 " + limit.mm + " mm");
  else if (mm >= 200) warnings.push("长纸条");
  if (chars > limit.chars) warnings.push("超过 " + limit.chars + " 字");
  if (lines > 80 || verse > 60) warnings.push("行数超限");
  if (doc.template_id === "card" && stickers(doc).length > 2)
    warnings.push("卡片超过 2 图");
  return {
    chars,
    mm: Math.ceil(mm),
    warning: warnings.length ? "△ " + warnings.join(" · ") + "，仍可存稿" : "",
  };
}

// A single IndexedDB record commits text, layout and referenced thumbnails together.
export async function draftStore(record, key = "latest") {
  const db = await new Promise((resolve, reject) => {
    const open = indexedDB.open("mailbox-ui-spike", 1);
    open.onupgradeneeded = () => open.result.createObjectStore("drafts");
    open.onsuccess = () => resolve(open.result);
    open.onerror = () => reject(open.error);
  });
  try {
    return await new Promise((resolve, reject) => {
      const tx = db.transaction("drafts", record ? "readwrite" : "readonly");
      const store = tx.objectStore("drafts");
      const request = record
        ? store.put(record, key)
        : store.get(key);
      // Explicit save is one commit for the manual and restart snapshots.
      if (record && key === "latest") store.put(record, "working");
      tx.oncomplete = () => resolve(request.result);
      tx.onabort = () => reject(tx.error);
    });
  } finally {
    db.close();
  }
}
