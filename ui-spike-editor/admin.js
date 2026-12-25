import {
  defaults,
  bind,
  current,
  revision,
  saveSlot,
  image,
  bitmap,
  pack,
  expand,
} from "./catalog.js";
import { fonts, stickerCatalog } from "./registry.js";
import { draftStore } from "./draft.js";

const $ = (id) => document.getElementById(id);
const form = $("adminForm");
const field = (name) => form.elements.namedItem(name);
const label = (name, title, html) =>
  "<label>" + title + html.replace("NAME", 'name="' + name + '"') + "</label>";
const select = (name, title, options) =>
  label(
    name,
    title,
    "<select NAME>" +
      options
        .map(([id, s]) => '<option value="' + id + '">' + s + "</option>")
        .join("") +
      "</select>",
  );
const number = (name, title, min, max, step = 1) =>
  label(
    name,
    title,
    '<input NAME required type="number" min="' +
      min +
      '" max="' +
      max +
      '" step="' +
      step +
      '">',
  );
const check = (name, title) =>
  label(name, title, '<input NAME type="checkbox">');
const align = select("alignment", "对齐", [
  ["left", "居左"],
  ["center", "居中"],
  ["right", "居右"],
]);
const fill = (values) =>
  Object.entries(values).forEach(([key, v]) => {
    const f = field(key);
    if (f) {
      if (f.type === "checkbox") f.checked = v;
      else f.value = v;
    }
  });
const read = (keys) =>
  Object.fromEntries(
    keys.map((k) => {
      const f = field(k);
      return [
        k,
        f.type === "checkbox"
          ? f.checked
          : f.type === "number" || k === "recommended_width_dots"
            ? Number(f.value)
            : f.value,
      ];
    }),
  );
function preprocess(src, w) {
  const side =
    (Math.min(src.width, src.height) * Number($("crop").value)) / 100;
  const c = bitmap(w),
    ctx = c.getContext("2d");
  ctx.drawImage(
    src,
    ((src.width - side) * $("cropX").value) / 100,
    ((src.height - side) * $("cropY").value) / 100,
    side,
    side,
    0,
    0,
    w,
    w,
  );
  const pixels = ctx.getImageData(0, 0, w, w);
  let black = 0,
    edges = 0;
  for (let i = 0; i < w * w; i++) {
    const dark = pixels.data[4 * i] < Number($("threshold").value);
    if (dark) black++;
    if (i % w && dark !== (pixels.data[4 * i - 4] === 0)) edges++;
    pixels.data.fill(dark ? 0 : 255, i * 4, i * 4 + 3);
  }
  ctx.putImageData(pixels, 0, 0);
  return { canvas: c, bytes: pack(c, true), ratio: black / w / w, edges };
}
export function setupAdmin(editor) {
  let slot,
    source,
    filename,
    files,
    restore,
    valid,
    epoch = 0;
  const selector = $("slotSelect"),
    kind = $("templateSelect");
  function list() {
    selector.replaceChildren(
      ...stickerCatalog.map((s) => new Option(s.display_name, s.slot_id)),
    );
  }
  function showTemplate() {
    slot = null;
    epoch++;
    form.innerHTML =
      '<div class="two">' +
      select(
        "font_id",
        "纸面字体",
        fonts.filter(f=>!f.unavailable).map((f) => [f.font_id, f.display_name]),
      ) +
      align +
      number("size", "本机正文字号 · 点", 16, 28) +
      number("leading", "行距 · 倍", 1.1, 2.5, 0.05) +
      "</div>";
    fill(
      defaults[kind.value] || {
        font_id: "system",
        size: 18,
        leading: 1.5,
        alignment: ["card", "poem"].includes(kind.value) ? "center" : "left",
      },
    );
    const choice=field("font_id");
    const original=defaults[kind.value]?.font_id;
    choice.value=!original || original==="system" ? "sans-serif" : original;
    const sample=document.createElement("p");
    form.append(sample);
    choice.required=true;
    choice.onchange=()=>{
      sample.textContent=choice.value ? "读者，今天也有信吗？ Mailbox 123" : "字体不可用，请重新选择";
      sample.style.fontFamily=choice.value;
    };
    choice.onchange();
    $("sample").hidden = true;
  }
  async function showSlot() {
    const token = ++epoch;
    slot = structuredClone(
      stickerCatalog.find((s) => s.slot_id === selector.value),
    );
    source = files = null;
    restore = false;
    $("sample").hidden = false;
    $("processing").hidden = true;
    $("adminMessage").textContent = "";
    const preview = $("sizes");
    preview.replaceChildren();
    form.innerHTML =
      '<div class="two">' +
      label("display_name", "名称", '<input NAME maxlength="24" required>') +
      label("aliases", "别名 · 逗号分隔", '<input NAME maxlength="180">') +
      check("enabled", "启用槽位") +
      check("allow_remote_use", "允许远端使用") +
      select(
        "recommended_width_dots",
        "打印宽度",
        [96, 144, 192].map((w) => [w, w + " 点"]),
      ) +
      align +
      select("layout", "布局", [
        ["block", "独占一行"],
        ["inline", "同排表情"],
      ]) +
      number("max_uses_per_document", "每稿上限", 1, 3) +
      number("margin_top_dots", "上留白", 0, 64) +
      number("margin_bottom_dots", "下留白", 0, 64) +
      check("allow_remote_size_override", "允许远端调宽") +
      "</div>" +
      label("asset_id", "远端表情编号 · 长按复制", '<input NAME readonly>') +
      label("current_revision_id", "当前版本", '<input NAME readonly>');
    fill({
      ...slot,
      ...slot.print_style,
      aliases: slot.remote_aliases.join(", "),
    });
    $("references").textContent = slot.revisions
      .map(
        (r) =>
          (current(slot) === r ? "当前 · " : "旧版 · ") +
          r.revision_id.slice(-10) +
          " · " +
          editor.references(r.revision_id) +
          " 份草稿",
      )
      .join("\n");
    await refreshWidth(token);
  }
  async function refreshWidth(token) {
    const preview = $("sizes");
    const r = restore ? slot.revisions[0] : current(slot);
    const w = Number(field("recommended_width_dots").value);
    preview.replaceChildren();
    if (r.source_type === "local_custom")
      preview.append(image(w, w, expand(r.canonical[w], w)));
    else {
      const a = await bind(slot.slot_id, {
        includeDisabled: true,
        width: w,
        builtIn: restore,
      });
      if (epoch === token) preview.append(image(w, w, a.gray));
    }
  }
  function refresh() {
    if (!source) return;
    files = {};
    valid = true;
    const grid = $("sizes");
    grid.replaceChildren();
    for (const w of [96, 144, 192]) {
      const result = preprocess(source, w);
      files[w] = result.bytes;
      const item = document.createElement("div");
      const ok =
        result.ratio >= 0.005 && result.ratio <= 0.65 && result.edges >= w / 2;
      valid &&= ok;
      item.append(
        result.canvas,
        w +
          " 点 · 黑 " +
          (100 * result.ratio).toFixed(1) +
          "%" +
          (ok ? "" : " · 请调整"),
      );
      grid.append(item);
    }
    $("adminMessage").textContent = valid
      ? "请检查线条和五官，保存后生成新版本。"
      : "过黑、过淡或细节过少，请调整。";
  }
  $("processing").oninput = refresh;
  $("replace").onclick = () => {
    editor.flushRecovery();
    location.assign("/custom");
  };
  $("resetBuiltIn").onclick = async () => {
    restore = true;
    source = files = null;
    $("processing").hidden = true;
    await refreshWidth(++epoch);
    $("adminMessage").textContent = "将恢复内置原图，点击保存生效。";
  };
  selector.onchange = showSlot;
  kind.onchange = showTemplate;
  $("adminTab").onchange = () => {
    const style = $("adminTab").value === "style";
    kind.hidden = !style;
    selector.hidden = style;
    $("adminMessage").textContent = "";
    if (style) showTemplate();
    else showSlot();
  };
  $("manage").onclick = () => {
    list();
    $("adminTab").value = "slots";
    $("adminTab").onchange();
    $("admin").showModal();
  };
  form.onchange = (e) => {
    if (slot && !files && e.target.name === "recommended_width_dots")
      refreshWidth(++epoch);
  };
  form.onsubmit = (e) => e.preventDefault();
  $("saveAdmin").onclick = async () => {
    if (!form.reportValidity()) return;
    const save = $("saveAdmin");
    save.disabled = true;
    try {
      if (!slot) {
        const id = kind.value,
          style = read(["font_id", "alignment", "size", "leading"]);
        await draftStore({ ...defaults, [id]: style }, "styles");
        defaults[id] = style;
        if (editor.record().draft.document.template_id === id)
          editor.applyDefaults();
      } else {
        const next = structuredClone(slot);
        Object.assign(
          next,
          read(["display_name", "enabled", "allow_remote_use"]),
        );
        next.remote_aliases = field("aliases")
          .value.split(/[,，]/)
          .map((s) => s.trim())
          .filter(Boolean);
        next.print_style = read(Object.keys(slot.print_style));
        if (restore) next.current_revision_id = next.built_in_revision_id;
        if (files) {
          if (!valid) throw Error("请先检查黑色覆盖率与细节");
          const rev = await revision(next, files, filename);
          next.revisions.push(rev);
          next.current_revision_id = rev.revision_id;
        }
        await saveSlot(next);
      }
      $("admin").close();
      $("accountMessage").textContent = "本机设置已保存。";
    } catch (e) {
      $("adminMessage").textContent = e.message || "保存失败，请检查空间";
    } finally {
      save.disabled = false;
    }
  };
  return (data) => {
    if (!$("admin").open || !slot) return;
    epoch++;
    source = image(data.w, data.h, data.gray);
    filename = data.filename;
    restore = false;
    $("processing").hidden = false;
    refresh();
  };
}
