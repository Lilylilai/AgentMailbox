import {
  newDraft, bodyDefaults, density, sizes, paperSizes,
  templates,
  migrateDraft,
  projectContent,
  stickers,
  estimate,
  draftStore,
} from "./draft.js";
import { deviceProof, GLYPH_COVERAGE, densityEstimate, textMetrics, layoutOf } from "./raster.js";
import { defaults, frame, decorate, image, unpack64 } from "./catalog.js";
import { fonts, resolveFont, clearBorder } from "./registry.js";
import { setupMaterials } from "./materials.js";
import { importFont, deleteFont } from "./catalog.js";
import { readImage, mountImage } from "./images.js";

export function startEditor(accountName, receiveCustom) {
  const $ = (id) => document.getElementById(id);
  const paper = $("paper"),
    roll = paper.closest(".roll");
  const fields = Array.from(paper.querySelectorAll("[data-slot]"));
  const android = location.origin === "https://appassets.androidplatform.net";
  $("diagnostics").hidden = !android;
  let draft = newDraft();
  function applyDefaults() {
    const kind = draft.document.template_id;
    Object.assign(
      draft.layout,
      {
        font_id: "system",
        size: draft.layout.size,
        leading: draft.layout.leading,
        alignment: ["poem", "card"].includes(kind) ? "center" : "left",
      },
      defaults[kind],
    );
  }
  applyDefaults();
  let text = $("bodytext");
  const assets = new Map();
  const past = [],
    future = [];
  let selected,
    canvases = new Map(),
    composing = false,
    lastGroup = "",
    lastTime = 0;
  let saved,
    revision = 0;

  // Measure only committed ink. Placeholder text and editing touch areas have no print height.
  function measure(field, value, width) {
    const mirror = document.createElement("div");
    const style = getComputedStyle(field);
    Object.assign(mirror.style, {
      position: "absolute",
      visibility: "hidden",
      top: "0",
      left: "0",
      width: width + "px",
      font: style.font,
      lineHeight: style.lineHeight,
      whiteSpace: "pre-wrap",
      overflowWrap: "anywhere",
    });
    mirror.textContent = value + "\u200b";
    paper.append(mirror);
    const height = mirror.offsetHeight;
    mirror.remove();
    return height;
  }
  // Native textareas preserve the IME and caret. This inline proof uses the print raster.
  const proof=$("densityCanvas"), toggle=$("densityProof");
  toggle.onclick=()=>{
    proof.hidden=!proof.hidden;
    toggle.setAttribute("aria-expanded",String(!proof.hidden));
    toggle.textContent=proof.hidden?"查看排版 · 1248 点":"收起排版 · 1248 点";
    if(proof.hidden) proof.replaceChildren();
    else {
      fit();
      proof.scrollIntoView({block:"nearest"});
    }
  };
  function fit() {
    if (!roll.clientWidth) return;
    const gutter = parseFloat(getComputedStyle(roll).paddingLeft);
    const scale = Math.min(1, (roll.clientWidth - 2 * gutter) / 384);
    paper.style.setProperty("--touch", Math.ceil(44 / scale) + "px");
    const top = roll.scrollTop;
    if (!CSS.supports("field-sizing", "content")) {
      for (const field of fields) {
        if (field.hidden) continue;
        field.style.height = "auto";
        field.style.height = field.scrollHeight + "px";
      }
    }
    paper.style.transform = "scale(" + scale + ")";
    $("sheet").style.width = 384 * scale + "px";
    $("sheet").style.height = Math.ceil(paper.offsetHeight * scale) + "px";
    roll.scrollTop = top;
    const doc = draft.document;
    const border = frame(doc.border);
    const c = $("decoration");
    if (c.height !== paper.offsetHeight || c.dataset.id !== doc.border) {
      c.dataset.id = doc.border;
      c.height = border === "none" ? 0 : Math.min(32000, paper.offsetHeight);
      if (c.height) decorate(c, border);
    }
    const {height, columns, percent} = densityEstimate(draft, assets);
    if (!proof.hidden && !composing) {
      const scroll=proof.scrollTop;
      try {
        const rendered=layoutOf(draft,assets,true,null,null,GLYPH_COVERAGE);
        proof.replaceChildren(deviceProof(rendered.native,rendered.height));
      }
      catch(error) { proof.textContent=error.message; }
      proof.scrollTop=scroll;
    }
    const { chars, mm, warning } = estimate(doc, height);
    const l=draft.layout;
    const choices={...sizes,...paperSizes};
    const label=Object.keys(choices).find(k => k!=="display" &&
      choices[k].dots===l.size && choices[k].leading===l.leading);
    const ratio=percent<0 ? "多用 "+(-percent)+"%" : "节省 "+percent+"%";
    $("density").textContent=(l.typography!==density?"旧稿":label||"自定义")+
      " · "+l.size+" 点 / "+l.leading.toFixed(2)+" · 约 "+columns+" 字/行";
    $("saving").textContent=chars||doc.stickers.length ?
      "1248 点 C2 约 "+(height*3*25.4/300).toFixed(1)+" mm · 比 22 点 / 1.65 "+ratio : "";
    $("longLetter").hidden=doc.template_id!=="letter";
    $("length").textContent =
      chars || doc.stickers.length ? "逻辑约 " + mm + " mm" : "待填写";
    $("charCount").textContent =
      chars + (doc.template_id === "note" ? " 字" : " 字 · 含题署");
    $("warning").textContent = warning;
    $("emptyBody").hidden = !!doc.slots.body.trim();
    $("preset").disabled = !!doc.slots.title;
    $("cite").disabled = !!doc.slots.sender || !accountName();
    const attribution = doc.template_id === "poem" ? "作者" : "寄信人";
    $("cite").textContent = accountName()
      ? "引用" + attribution + " · " + accountName()
      : "暂无启用的助手账户";
  }
  const resize = new ResizeObserver(fit);
  resize.observe(roll);
  resize.observe(paper);

  function controls() {
    $("undo").disabled = !past.length || composing;
    $("redo").disabled = !future.length || composing;
  }
  let priorSelection;
  function snapshot() {
    return {
      draft: structuredClone(draft),
      selected,
      field: text.dataset.slot,
      start: priorSelection?.[0] ?? text.selectionStart,
      end: priorSelection?.[1] ?? text.selectionEnd,
      top: roll.scrollTop,
    };
  }
  function collect() {
    const live = new Set(Object.keys(draft.layout.images));
    for (const item of [...past, ...future]) {
      for (const id of Object.keys(item.draft.layout.images)) live.add(id);
    }
    for (const id of assets.keys()) if (!live.has(id)) assets.delete(id);
  }
  function changed() {
    revision++;
    $("message").textContent = "";
    controls();
    collect();
    scheduleRecovery();
  }
  function change(action, group = "") {
    const now = performance.now();
    if (!group || group !== lastGroup || now - lastTime > 600) {
      past.push(snapshot());
      if (past.length > 24) past.shift();
    }
    future.length = 0;
    lastTime = now;
    lastGroup = group;
    action();
    changed();
  }
  function travel(from, to) {
    if (!from.length || composing) return;
    lastGroup = "";
    to.push(snapshot());
    const item = from.pop();
    draft = item.draft;
    selected = item.selected;
    render();
    text = fields.find((f) => f.dataset.slot === item.field);
    if (fields.includes(document.activeElement) && !text.hidden)
      text.focus({ preventScroll: true });
    text.setSelectionRange(item.start, item.end);
    roll.scrollTop = item.top;
    changed();
  }
  $("undo").onclick = () => travel(past, future);
  $("redo").onclick = () => travel(future, past);
  for (const field of fields) {
    const key = field.dataset.slot;
    field.onfocus = () => {
      text = field;
      requestAnimationFrame(revealCaret);
    };
    field.onpointerdown = () => {
      lastGroup = "";
    };
    field.onbeforeinput = () => {
      if (!composing)
        priorSelection = [field.selectionStart, field.selectionEnd];
    };
    field.onkeydown = (e) => {
      if (e.isComposing || !(e.ctrlKey || e.metaKey)) return;
      const k = e.key.toLowerCase();
      if (k !== "z" && k !== "y") return;
      e.preventDefault();
      $(k === "y" || e.shiftKey ? "redo" : "undo").click();
    };
    function input() {
      text = field;
      if (!composing && field.value !== draft.document.slots[key]) {
        change(() => {
          draft.document.slots[key] = field.value;
        }, "typing-" + key);
      }
      if (!composing) priorSelection = undefined;
      fit();
      revealCaret();
    }
    field.addEventListener("compositionstart", () => {
      priorSelection = [field.selectionStart, field.selectionEnd];
      composing = true;
      lastGroup = "";
      controls();
    });
    field.addEventListener("compositionend", () => {
      composing = false;
      input();
      lastGroup = "";
      controls();
    });
    field.oninput = input;
    field.onblur = () => {
      if (!composing && field.value !== draft.document.slots[key]) input();
      lastGroup = "";
    };
    field.onkeyup = revealCaret;
  }
  function revealCaret() {
    if (
      document.activeElement !== text ||
      text.selectionStart !== text.selectionEnd
    )
      return;
    const scale = paper.getBoundingClientRect().width / 384;
    const line = measure(
      text,
      text.value.slice(0, text.selectionEnd),
      text.clientWidth,
    );
    const bottom = text.getBoundingClientRect().top + line * scale;
    const top = bottom - parseFloat(getComputedStyle(text).lineHeight) * scale;
    const box = roll.getBoundingClientRect();
    if (bottom > box.bottom - 6) roll.scrollTop += bottom - box.bottom + 6;
    else if (top < box.top + 6) roll.scrollTop += top - box.top - 6;
    const content = roll.closest(".content");
    const safeTop = document
      .querySelector(".tools")
      .getBoundingClientRect().bottom;
    const safeBottom = content.getBoundingClientRect().bottom;
    if (box.bottom > safeBottom)
      content.scrollTop += box.bottom - safeBottom + 2;
    else if (box.top < safeTop) content.scrollTop -= safeTop - box.top + 2;
  }
  window.addEventListener("resize", () =>
    requestAnimationFrame(() => {
      fit();
      revealCaret();
    }),
  );

  function selectedBlock() {
    return stickers(draft.document).find((b) => b.asset_id === selected);
  }
  function imageControls() {
    const images = stickers(draft.document);
    $("imageTools").hidden = !images.length;
    $("import").disabled = loading || images.length >= 3;

    if (!images.length) return;
    if (!selectedBlock()) selected = images[0].asset_id;
    $("width").max = images.some(
      (b) => b.asset_id !== selected && b.size === "hero",
    )
      ? 60
      : 90;
    $("imageList").replaceChildren(
      ...images.map(
        (b, i) =>
          new Option("图片 " + (i + 1) + " / " + images.length, b.asset_id),
      ),
    );
    $("imageList").value = selected;
    const fixed = !!assets.get(selected)?.binding;
    for (const id of ["mode", "width", "position"])
      $(id).parentElement.hidden = fixed;
    $("imageHelp").textContent = fixed
      ? "使用插入时的固定打印样式"
      : "横拖图片可移位，纵滑可滚动纸面。";
    const style = draft.layout.images[selected];
    $("slot").value = selectedBlock().slot;
    for (const id of ["mode", "cut", "position", "width"])
      $(id).value = style[id];
    $("widthLabel").value = style.width + "%";
    $("cutLabel").hidden = fixed || style.mode === "gray";
    $("cutValue").value = style.cut;
  }
  function drawImages() {
    for (const canvas of canvases.values()) canvas.dispose();
    canvases = new Map();
    $("above").style.textAlign = $("below").style.textAlign = "";
    $("above").replaceChildren();
    $("below").replaceChildren();
    imageControls();
    for (const block of stickers(draft.document)) {
      const id = block.asset_id;
      const host = $(block.slot === "above_body" ? "above" : "below");
      const asset = assets.get(id);
      if (asset.binding) {
        const p = asset.binding.print_style;
        const button = document.createElement("button");
        if (p.layout === "inline") host.style.textAlign = p.alignment;
        button.className = "pinned";
        button.style.cssText =
          "display:" +
          (p.layout === "inline" ? "inline-block" : "block") +
          ";margin:" +
          p.margin_top_dots +
          "px " +
          (p.alignment === "right" ? 0 : "auto") +
          " " +
          p.margin_bottom_dots +
          "px " +
          (p.alignment === "left" ? 0 : "auto");
        button.append(image(asset.w, asset.h, asset.gray));
        button.onclick = () => {
          selected = id;
          imageControls();
        };
        host.append(button);
        canvases.set(id, {
          dispose() {},
          reveal: () => button.scrollIntoView({ block: "nearest" }),
        });
        continue;
      }
      const canvas = mountImage(
        host,
        assets.get(id),
        draft.layout.images[id],
        () => {
          selected = id;
          imageControls();
        },
        (position) => {
          if (
            !draft.layout.images[id] ||
            draft.layout.images[id].position === position
          )
            return;
          change(() => {
            draft.layout.images[id].position = position;
          });
          imageControls();
        },
        frame(draft.document.border).content_width_dots || 336,
      );
      canvases.set(id, canvas);
    }
    fit();
  }
  function appearance() {
    const { layout } = draft;
    const font = resolveFont(layout.font_id);
    const b = frame(draft.document.border),
      i = b.paper_insets;
    paper.style.padding = i
      ? [i.top, i.right, i.bottom, i.left].map((n) => n + "px").join(" ")
      : "24px";
    paper.style.minHeight = (b.minimum_canvas_height_dots || 0) + "px";
    for (const field of fields) {
      const role={title:"heading",sender:"signature",recipient:"salutation",body:"paragraph"}[field.dataset.slot];
      const {dots,leading}=textMetrics(layout,role);
      field.style.fontSize=dots+"px";
      field.style.lineHeight=Math.ceil(dots*leading)+"px";
    }
    $("bodytext").style.textAlign = layout.alignment || "";
    const choice = $("fontChoice");
    choice.replaceChildren(...fonts.map(f => {
      const item = new Option(f.display_name,f.font_id);
      item.disabled = !!f.unavailable;
      return item;
    }));
    choice.value = layout.font_id = font.font_id;
    $("font").textContent = font.display_name;
    $("fontSource").textContent = font.source_type==="system" ? "系统 · "+font.font_id : "本机导入";
    $("fontSample").style.fontFamily = font.css;
    $("fontDelete").disabled = font.source_type!=="imported";
    if(font.missing || fonts.some(f=>f.unavailable)) $("fontInfo").textContent="字体不可用，请重新选择。缺失的草稿字体按系统默认显示。";
    paper.style.fontFamily = font.css;
    paper.style.fontSize = layout.size + "px";
    const preset=Object.entries({...sizes,...paperSizes}).find(([key,v])=>
      key!=="compact" && key!=="display" && v.dots===layout.size && v.leading===layout.leading);
    $("paperDensity").value=preset?.[0]||"";
    $("size").max = Math.max(28,layout.size);
    $("size").value = $("sizeLabel").value = layout.size;
    fit();
  }
  function render() {
    const doc = draft.document;
    const activeFields = templates[doc.template_id].fields;
    paper.dataset.kind = doc.template_id;
    for (const field of fields) {
      const key = field.dataset.slot;
      field.hidden = !activeFields.includes(key);
      if (field.value !== doc.slots[key]) field.value = doc.slots[key];
      if (key === "sender") {
        const label = doc.template_id === "poem" ? "作者" : "寄信人";
        field.placeholder = "点击编辑" + label;
        field.setAttribute("aria-label", label + "，可选");
      }
    }
    $("preset").hidden = doc.template_id !== "letter";
    $("cite").hidden = !activeFields.includes("sender");
    for (const button of $("templates").children) {
      const active = button.dataset.template === doc.template_id;
      button.setAttribute("aria-pressed", active);
      button.classList.toggle("selected", active);
    }
    appearance();
    drawImages();
  }
  for (const button of $("templates").children)
    button.onclick = () => {
      if (composing || button.dataset.template === draft.document.template_id)
        return;
      change(() => {
        draft.document.template_id = button.dataset.template;
        applyDefaults();
      });
      render();
      roll.scrollTop = 0;
    };
  $("styleToggle").onclick = () => {
    $("styles").hidden = !$("styles").hidden;
    $("styleToggle").setAttribute("aria-expanded", !$("styles").hidden);
    if (!$("styles").hidden) $("styles").scrollIntoView({ block: "nearest" });
  };
  function fillEmpty(key, value) {
    if (composing || !value || draft.document.slots[key]) return;
    change(() => {
      draft.document.slots[key] = value;
    });
    render();
    $("styleToggle").click();
    fields.find((f) => f.dataset.slot === key).focus();
  }
  $("preset").onclick = () => fillEmpty("title", "A LETTER FOR YOU");
  $("cite").onclick = () => fillEmpty("sender", accountName());
  function chooseFont(id) {
    change(()=>{draft.layout.font_id=id;});
    render();
  }
  $("fontChoice").onchange = e => chooseFont(e.target.value);
  $("fontPick").hidden = !android;
  $("fontDelete").onclick = async () => {
    try {
      await deleteFont(draft.layout.font_id);
      chooseFont("sans-serif");
      $("fontInfo").textContent="已删除，使用该字体的模板请重新选择。";
    } catch { $("fontInfo").textContent="删除失败，请检查存储空间。"; }
  };
  $("longLetter").onclick = () => {
    if(composing || draft.document.template_id!=="letter") return;
    change(()=>Object.assign(draft.layout,bodyDefaults()));
    appearance();
    $("message").textContent="紧凑长信 · 标题 22 点，正文 18 点，署名 16 点";
  };
  $("paperDensity").onchange=e=>{
    if(composing) return;
    const {dots,leading}=({...sizes,...paperSizes})[e.target.value];
    change(()=>Object.assign(draft.layout,{typography:density,size:dots,leading}));
    appearance();
  };
  $("size").oninput = (e) => {
    change(() => {
      const n=e.target.valueAsNumber;
      draft.layout.size = n;
      if(n<16) draft.layout.typography=density;
      if (draft.layout.typography===density) {
        draft.layout.leading = n===13 ? 1.26 : n===14 ? 1.30 : n===16 ? sizes.compact.leading :
          n===22 ? sizes.large.leading : sizes.standard.leading;
      }
    }, "size");
    appearance();
  };
  function closePanel() {
    if (document.querySelector("dialog[open]"))
      document.querySelector("dialog[open]").close();
    else if (!$("edit").hidden && !$("styles").hidden) $("styleToggle").click();
    else return false;
    return true;
  }
  window.closeEditorPanel = closePanel;
  document.addEventListener("keydown", (e) => {
    if (e.key === "Escape" && !e.isComposing && closePanel())
      e.preventDefault();
  });

  setupMaterials({
    full: () => loading || stickers(draft.document).length >= 3,
    active: () => draft.document.border,
    choose(id) {
      change(() => {
        draft.document.border = id;
      });
      render();
    },
    uses: (id) =>
      record().assets.filter(([, a]) => a.binding?.slot_id === id).length,
    photos() {
      const items = new Map();
      for (const [key, asset] of [
        ...record().assets,
        ...(saved?.assets || []),
      ]) {
        if (asset.binding) continue;
        const id = key.replace(/^(img_.{43}|tmp_.{36})_[12]$/, "$1");
        if (!items.has(id))
          items.set(id, {
            ...asset,
            asset_id: id,
            label: "图片 " + (items.size + 1),
          });
      }
      return [...items.values()];
    },
    insert: (id, asset) => importImage(async () => [id, asset]),
    clear() {
      if (
        draft.document.border !== "none" ||
        draft.layout.border ||
        draft.layout.ink != null
      ) {
        change(() => clearBorder(draft));
        render();
      }
    },
  });
  $("import").onclick = () => {
    if (composing || loading || stickers(draft.document).length >= 3) return;
    $("drawer").close();
    if (android) {
      flushRecovery();
      location.assign("/pick");
    } else $("file").click();
  };
  let loading = false;
  // The APK never grants the WebView read access to a content URI or local path.
  if (android) {
    $("file").remove();
    window.addEventListener("message", (event) => {
      if (!event.isTrusted || event.source || typeof event.data !== "string")
        return;
      if (event.ports.length) return;
      let input;
      try {
        input = JSON.parse(event.data);
      } catch {
        $("message").textContent = "无法识别本机图片";
        return;
      }
      if (input.custom) {
        receiveCustom({ ...input, gray: unpack64(input.gray) });
        return;
      }
      importImage(async () => {
        const { id, w, h, gray } = input;
        if (
          !/^img_[A-Za-z0-9_-]{43}$/.test(id) ||
          !Number.isInteger(w) ||
          !Number.isInteger(h) ||
          w < 1 ||
          h < 1 ||
          w > 672 ||
          h > 672
        )
          throw Error("format");
        const bytes = Uint8Array.from(atob(gray), (c) => c.charCodeAt(0));
        if (bytes.length !== w * h) throw Error("format");
        return [id, { w, h, gray: bytes }];
      });
    });
  } else {
    $("file").onchange = () => {
      const file = $("file").files[0];
      $("file").value = "";
      if (file)
        importImage(async () => [
          "tmp_" + crypto.randomUUID(),
          await readImage(file),
        ]);
    };
  }

  async function importImage(read) {
    if (loading || composing || stickers(draft.document).length >= 3) return;
    loading = true;
    $("import").disabled = true;
    const atStart = revision;
    try {
      const [base, asset] = await read();
      const id = [base, base + "_1", base + "_2"].find(
        (k) => !draft.layout.images[k],
      );
      if (revision !== atStart || composing) {
        $("message").textContent = "稿件已更改，请重新选图。";
        return;
      }
      assets.set(id, asset);
      change(() => {
        selected = id;
        const images = stickers(draft.document);
        images.push({
          type: "sticker",
          asset_id: id,
          slot: "above_body",
          size: "L",
        });
        draft.layout.images[id] = {
          width: 60,
          mode: "gray",
          position: 50,
          cut: 128,
        };
      });
      drawImages();
      canvases.get(selected).reveal();
      $("imageTools").scrollIntoView({ block: "nearest" });
    } catch (error) {
      $("message").textContent =
        error.message === "size"
          ? "图片上限 8 MiB、1600 万像素，单边 8192。"
          : "请选择有效的静态 PNG、JPEG 或 WebP。";
    } finally {
      loading = false;
      imageControls();
    }
  }
  $("imageList").onchange = () => {
    selected = $("imageList").value;
    canvases.get(selected).reveal();
    imageControls();
  };
  $("delete").onclick = () => {
    change(() => {
      delete draft.layout.images[selected];
      draft.document.stickers = stickers(draft.document).filter(
        (b) => b.asset_id !== selected,
      );
    });
    drawImages();
  };
  $("slot").onchange = () => {
    change(() => {
      selectedBlock().slot = $("slot").value;
    });
    drawImages();
    canvases.get(selected).reveal();
  };
  for (const id of ["width", "position", "mode", "cut"])
    $(id).oninput = (e) => {
      const style = draft.layout.images[selected];
      change(() => {
        style[id] = id === "mode" ? e.target.value : e.target.valueAsNumber;
        if (id === "width") {
          selectedBlock().size =
            style.width <= 20
              ? "S"
              : style.width <= 35
                ? "M"
                : style.width <= 60
                  ? "L"
                  : "hero";
        }
      }, selected + id);
      canvases.get(selected).update(style, id === "position");
      imageControls();
      fit();
    };
  function record() {
    return {
      draft: {
        ...structuredClone(draft),
        layout: {
          ...structuredClone(draft.layout),
          layout_version: "thermal-1",
        },
      },
      assets: stickers(draft.document).map(({ asset_id }) => [
        asset_id,
        assets.get(asset_id),
      ]),
    };
  }

  let timer,
    dirty = false,
    writing = Promise.resolve();
  function scheduleRecovery() {
    dirty = true;
    clearTimeout(timer);
    timer = setTimeout(flushRecovery, 250);
  }
  function flushRecovery() {
    if (!dirty) return;
    dirty = false;
    clearTimeout(timer);
    const copy = record();
    writing = writing
      .then(() => draftStore(copy, "working"))
      .catch(() => {
        dirty = true;
        $("message").textContent = "自动保存失败，请检查本机空间后手动存稿。";
      });
  }
  document.addEventListener("visibilitychange", () => {
    if (document.hidden) flushRecovery();
  });
  window.addEventListener("pagehide", flushRecovery);

  function restore(copy, initial = false) {
    if (!copy || composing) return;
    let migrated;
    try {
      migrated = migrateDraft(copy.draft);
      frame(migrated.document.border);
    } catch {
      $("message").textContent = "草稿版本无法识别或素材缺失，请保留原稿。";
      return;
    }
    const byId = new Map(copy.assets || []);
    if (
      stickers(migrated.document).some(
        (b) =>
          !byId.get(b.asset_id)?.gray ||
          !migrated.layout.images[b.asset_id] ||
          (b.asset_id.startsWith("s_") && !byId.get(b.asset_id)?.binding),
      )
    ) {
      $("message").textContent = "草稿素材缺失，请重新选图。";
      return;
    }
    const apply = () => {
      for (const [id, asset] of byId) assets.set(id, asset);
      draft = migrated;
    };
    if (initial) apply();
    else change(apply);
    render();
    roll.scrollTop = 0;
    if(resolveFont(copy.draft.layout.font_id).missing) {
      $("message").textContent="草稿字体缺失，已使用系统默认，历史电子档不变。";
      return;
    }
    $("message").textContent = initial
      ? "已恢复最近编辑。"
      : "已恢复上次草稿，可撤销。";
  }
  $("restore").onclick = () => restore(saved);
  $("draft").onclick = async () => {
    if (composing) return;
    const atStart = revision;
    const copy = record();
    $("draft").disabled = true;
    clearTimeout(timer);
    dirty = false;
    const commit = writing.then(() => draftStore(copy));
    writing = commit.catch(() => {
      dirty = true;
    });
    try {
      await commit;
      saved = copy;
      $("restore").disabled = false;
      $("message").textContent =
        revision === atStart
          ? "草稿已保存在本机。"
          : "已保存，后续修改尚未保存。";
    } catch {
      $("message").textContent = "保存失败，请检查本机存储空间与权限。";
    } finally {
      $("draft").disabled = false;
    }
  };
  $("draft").disabled = true;
  Promise.all([draftStore(), draftStore(undefined, "working")])
    .then(([manual, working]) => {
      saved = manual;
      $("restore").disabled = !saved;
      if (!revision && !composing) restore(working || manual, true);
    })
    .catch(() => {
      $("message").textContent = "本机草稿读取失败。";
    })
    .finally(() => {
      $("draft").disabled = false;
    });
  render();
  return {
    fit,
    async installFont(data) {
      try {
        chooseFont(await importFont(unpack64(data)));
        $("fontInfo").textContent="已保存在本机。";
      } catch(e) { $("fontInfo").textContent="字体导入失败，请检查格式、数量与空间。"; }
    },
    record() {
      if (composing || loading) throw Error("请先完成输入或选图");
      return record();
    },
    flushRecovery,
    applyDefaults() {
      change(applyDefaults);
      render();
    },
    references(id) {
      return [record(), saved].filter((c) =>
        c?.assets.some(([, a]) => a.binding?.revision_id === id),
      ).length;
    },
  };
}
