import { borders, bind, bitmap, decorate } from "./catalog.js";
import { stickerCatalog } from "./registry.js";

function thumbnail(item, insert, full) {
  const { asset_id, w, h, gray, label } = item;
  const button = document.createElement("button");
  button.setAttribute("aria-label", "插入" + label);
  button.disabled = full;
  const canvas = document.createElement("canvas");
  canvas.width = w;
  canvas.height = h;
  const ctx = canvas.getContext("2d");
  const image = ctx.createImageData(w, h);
  for (let i = 0; i < gray.length; i++) {
    image.data.fill(gray[i], i * 4, i * 4 + 3);
    image.data[i * 4 + 3] = 255;
  }
  ctx.putImageData(image, 0, 0);
  button.append(canvas, label);
  button.onclick = () => insert(asset_id, item);
  return button;
}

export function setupMaterials({
  photos,
  insert,
  clear,
  full,
  choose,
  active,
  uses,
}) {
  const $ = (id) => document.getElementById(id);
  const drawer = $("drawer");
  const tabs = Array.from(drawer.querySelectorAll("[role=tab]"));
  function select(tab) {
    for (const button of tabs) {
      const active = button === tab;
      button.setAttribute("aria-selected", active);
      button.tabIndex = active ? 0 : -1;
      $(button.dataset.panel).hidden = !active;
    }
    tab.focus();
  }
  for (const [i, tab] of tabs.entries()) {
    tab.onclick = () => select(tab);
    tab.onkeydown = (e) => {
      if (!["ArrowLeft", "ArrowRight"].includes(e.key)) return;
      e.preventDefault();
      select(
        tabs[
          (i + (e.key === "ArrowRight" ? 1 : -1) + tabs.length) % tabs.length
        ],
      );
    };
  }
  for (const b of borders.values()) {
    const button = document.createElement("button"),
      c = bitmap(384, 240);
    decorate(c, b);
    button.dataset.variant = b.variant;
    button.dataset.id = b.border_id;
    button.append(c, b.title_zh);
    button.onclick = () => {
      choose(b.border_id);
      drawer.close();
    };
    $("borderGrid").append(button);
  }
  $("noBorder").onclick = () => {
    clear();
    drawer.close();
  };
  drawer.querySelector(".dismiss").onclick = () => drawer.close();
  drawer.onclick = (e) => {
    if (e.target === drawer && e.clientY < drawer.getBoundingClientRect().top)
      drawer.close();
  };
  drawer.onclose = () => {
    $("photoGrid").replaceChildren();
    $("stickerGrid").replaceChildren();
  };
  function place(id, asset) {
    drawer.close();
    insert(id, asset);
  }
  $("materials").onclick = () => {
    const items = photos();
    $("photoHint").textContent = full()
      ? "已放入 3 张，请先删除一张。"
      : items.length
        ? "点按可再次插入当前稿件或手动存稿中的图片"
        : "已插入的图片会随草稿一起保存。";
    $("photoGrid").replaceChildren(
      ...items.map((item) => thumbnail(item, place, full())),
    );
    $("noBorder").textContent = (active() === "none" ? "✓ " : "") + "无边框";
    $("noBorder").setAttribute("aria-pressed", active() === "none");
    for (const btn of $("borderGrid").children)
      btn.setAttribute("aria-pressed", btn.dataset.id === active());
    const grid = $("stickerGrid");
    grid.replaceChildren();
    for (const slot of stickerCatalog.filter((s) => s.enabled)) {
      const host = document.createElement("div");
      grid.append(host);
      bind(slot.slot_id)
        .then((a) => {
          const count = uses(slot.slot_id);
          host.replaceWith(
            thumbnail(
              {
                ...a,
                asset_id: "s_" + crypto.randomUUID(),
                label: slot.display_name,
              },
              place,
              full() || count >= a.binding.print_style.max_uses_per_document,
            ),
          );
        })
        .catch(() => {
          host.textContent = "素材缺失";
        });
    }
    drawer.showModal();
    select(tabs[0]);
  };
}
