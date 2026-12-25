// Only platform defaults ship. A family label is not evidence of CJK coverage.
const system = {
  font_id: "sans-serif",
  display_name: "系统默认",
  css_stack: ["sans-serif"],
  native_stack: ["Typeface.DEFAULT"],
  source_type: "system",
  license: "设备系统提供，未分发字体文件",
  fallback: { css: "sans-serif", native: "Typeface.SANS_SERIF" },
  supported_scripts: ["Hans", "Latn"], // requested scripts, resolved per glyph on device
};
export const fonts = [
  system,
  ...[
    ["serif", "系统衬线"],
    ["monospace", "系统等宽"],
  ].map(([id, name]) => ({
    ...system,
    font_id: id,
    display_name: name,
    css_stack: [id],
    native_stack: ["Typeface." + id.toUpperCase()],
  })),
];
export function resolveFont(id) {
  const found = fonts.find((f) => f.font_id === id && !f.unavailable);
  const font = found || system;
  return {
    ...font,
    missing: !!id && id !== "system" && !found,
    css: [...font.css_stack, font.fallback.css].join(", "),
    native: [...font.native_stack, font.fallback.native],
  };
}

export const stickerCatalog = [];
export function clearBorder(draft) {
  draft.document.border = "none";
  delete draft.layout.border;
  delete draft.layout.ink;
}

const parts = new Map([
  ["full_modular", ["top", "bottom", "left", "right"]],
  ["corners", ["top_left", "top_right", "bottom_left", "bottom_right"]],
  ["top_bottom", ["top", "bottom"]],
]);
const isId = (id) => typeof id === "string" && /^[A-Za-z0-9_-]{1,96}$/.test(id);
const dots = (n) => Number.isSafeInteger(n) && n >= 0 && n <= 65535;

// 384 dots, 24-dot outer margin on each side. Never scale a decoration to paper length.
// measure receives the reduced line width and must include images and line wrapping.
export function planLayout(border, measure) {
  let width = 336,
    fixed = 48,
    repeat = 0;
  if (border !== "none") {
    const {
      border_id,
      variant,
      components,
      content_insets: inset,
      top_height_dots: top,
      bottom_height_dots: bottom,
      rail_repeat_length: step,
    } = border;
    const keys = parts.get(variant);
    if (
      !isId(border_id) ||
      border_id === "none" ||
      !keys ||
      !keys.every((key) => isId(components?.[key]?.asset_id)) ||
      ![
        inset?.left,
        inset?.right,
        inset?.top,
        inset?.bottom,
        top,
        bottom,
        step,
      ].every(dots) ||
      !top ||
      !bottom ||
      (variant === "full_modular") !== step > 0
    )
      throw Error("Invalid modular border");
    width -= inset.left + inset.right;
    if (width < 1) throw Error("No space for content");
    fixed += top + bottom + inset.top + inset.bottom;
    repeat = step;
  }
  const height = Math.ceil(measure(width));
  if (!Number.isSafeInteger(height) || height < 0)
    throw Error("Invalid content height");
  const span =
    height +
    (border === "none"
      ? 0
      : border.content_insets.top + border.content_insets.bottom);
  return {
    width,
    height,
    total: fixed + height,
    railTiles: repeat ? Math.floor(span / repeat) : 0,
    railClip: repeat ? span % repeat : 0,
  };
}
