// Bound the source before decoding. Signature and chunk checks are followed by a real bitmap decode.
function dimensions(bytes) {
  const view = new DataView(bytes.buffer);
  const tag = (offset) =>
    String.fromCharCode(...bytes.subarray(offset, offset + 4));
  const uint24 = (i) => view.getUint32(i - 1, true) >>> 8;
  if (
    view.getUint32(0) === 0x89504e47 &&
    view.getUint32(4) === 0x0d0a1a0a &&
    tag(12) === "IHDR"
  ) {
    for (let i = 8; i + 12 <= bytes.length; i += 12 + view.getUint32(i)) {
      if (tag(i + 4) === "acTL") throw Error("animated");
    }
    return [view.getUint32(16), view.getUint32(20)];
  }
  if (tag(0) === "RIFF" && tag(8) === "WEBP") {
    let size;
    for (let i = 12; i + 8 <= bytes.length; ) {
      let len = view.getUint32(i + 4, true);
      const chunk = tag(i);
      if (
        chunk === "ANIM" ||
        chunk === "ANMF" ||
        (chunk === "VP8X" && bytes[i + 8] & 2)
      )
        throw Error("animated");
      if (chunk === "VP8X") checkSize([uint24(i + 12) + 1, uint24(i + 15) + 1]);
      if (chunk === "VP8 ")
        size = [
          view.getUint16(i + 14, true) & 16383,
          view.getUint16(i + 16, true) & 16383,
        ];
      if (chunk === "VP8L") {
        const bits = view.getUint32(i + 9, true);
        size = [1 + (bits & 16383), 1 + ((bits >>> 14) & 16383)];
      }
      i += 8 + len + (len % 2);
    }
    if (size) return size;
  }
  if (view.getUint16(0) === 0xffd8) {
    for (let i = 2; bytes[i] === 255; ) {
      while (bytes[i] === 255) i++;
      const marker = bytes[i++];
      if (marker === 0xda || marker === 0xd9) break;
      const len = view.getUint16(i);
      if (len < 2) break;
      if ([0xc0, 0xc1, 0xc2].includes(marker))
        return [view.getUint16(i + 5), view.getUint16(i + 3)];
      i += len;
    }
  }
  throw Error("format");
}
function checkSize([w, h]) {
  if (!w || !h || w * h > 16000000 || Math.max(w, h) > 8192)
    throw Error("size");
}

function surface(w, h) {
  const canvas = document.createElement("canvas");
  canvas.width = w;
  canvas.height = h;
  return canvas.getContext("2d", { willReadFrequently: true });
}
export async function readImage(file) {
  if (file.size > 8 * 1024 * 1024) throw Error("size");
  const bytes = new Uint8Array(await file.arrayBuffer());
  checkSize(dimensions(bytes));
  const bitmap = await createImageBitmap(file);
  try {
    const { width, height } = bitmap;
    checkSize([width, height]);
    const scale = Math.min(1, 672 / Math.max(width, height));
    const w = Math.max(1, Math.round(width * scale)),
      h = Math.max(1, Math.round(height * scale));
    const ctx = surface(w, h);
    ctx.fillStyle = "white";
    ctx.fillRect(0, 0, w, h);
    ctx.drawImage(bitmap, 0, 0, w, h);
    const pixels = ctx.getImageData(0, 0, w, h).data;
    const gray = new Uint8Array(w * h);
    for (let i = 0; i < gray.length; i++) {
      const offset = i * 4;
      gray[i] = Math.round(
        0.299 * pixels[offset] +
          0.587 * pixels[offset + 1] +
          0.114 * pixels[offset + 2],
      );
    }
    return { w, h, gray };
  } finally {
    bitmap.close();
  }
}

const bayer = [0, 8, 2, 10, 12, 4, 14, 6, 3, 11, 1, 9, 15, 7, 13, 5];
export function preview(asset, style, span=336) {
  const { w, h, gray } = asset;
  const source = surface(w, h);
  const input = source.createImageData(w, h);
  for (let i = 0; i < gray.length; i++) {
    input.data.fill(gray[i], 4 * i, 4 * i + 3);
    input.data[i * 4 + 3] = 255;
  }
  source.putImageData(input, 0, 0);
  const ratio = Math.min((span * style.width) / 100 / w, 360 / h);
  const width = Math.max(1, Math.round(w * ratio)),
    height = Math.max(1, Math.round(h * ratio));
  const ctx = surface(width, height);
  ctx.drawImage(source.canvas, 0, 0, width, height);
  if (style.mode === "gray") return ctx.canvas;
  const pixels = ctx.getImageData(0, 0, width, height);
  for (let y = 0; y < height; y++) {
    for (let x = 0; x < width; x++) {
      const offset = (y * width + x) * 4;
      const delta =
        style.mode === "dither" ? (bayer[4 * (y % 4) + (x % 4)] - 7.5) * 16 : 0;
      pixels.data.fill(
        pixels.data[offset] < style.cut + delta ? 0 : 255,
        offset,
        offset + 3,
      );
    }
  }
  ctx.putImageData(pixels, 0, 0);
  return ctx.canvas;
}

// Keep each interactive surface short. The DOM handles vertical placement and scrolling.
export function mountImage(host, asset, style, select, move, span=336) {
  const node = document.createElement("canvas");
  host.append(node);
  const bitmap = preview(asset, style, span);
  let range = span - bitmap.width;
  const canvas = new fabric.Canvas(node, {
    width: span,
    height: bitmap.height,
    enableRetinaScaling: false,
    selection: false,
    enablePointerEvents: true,
    allowTouchScrolling: true,
    renderOnAddRemove: false,
  });
  const photo = new fabric.FabricImage(bitmap, {
    left: Math.round((range * style.position) / 100),
    top: 0,
    originX: "left",
    originY: "top",
    lockMovementY: true,
    hasControls: false,
    hasBorders: false,
    objectCaching: false,
  });
  canvas.add(photo);
  // Give vertical gestures to the roll, including when they start on a photo.
  // Keep the same Fabric surface and constrain horizontal drags in logical paper units.
  const target = canvas.upperCanvasEl;
  target.style.touchAction = "pan-y";
  let drag;
  const point = (e) => (e.clientX - target.getBoundingClientRect().left) *
    span / target.getBoundingClientRect().width;
  function handle(e) {
    e.stopImmediatePropagation();
    if (e.type === "pointerdown") {
      if (!e.isPrimary || e.button !== 0) return;
      select();
      const x = point(e);
      if (x < photo.left || x > photo.left + photo.width) return;
      drag = { id: e.pointerId, x, left: photo.left };
      target.setPointerCapture(e.pointerId);
      return;
    }
    if (!drag || e.pointerId !== drag.id) return;
    if (e.type === "pointercancel" || e.type === "lostpointercapture") {
      photo.left = drag.left;
      drag = null;
    } else {
      photo.left = Math.max(0, Math.min(range, drag.left + point(e) - drag.x));
      if (e.type === "pointerup") {
        drag = null;
        move(Math.round(photo.left * 100 / range));
      }
    }
    photo.setCoords();
    canvas.renderAll();
  }
  for (const kind of ["pointerdown", "pointermove", "pointerup", "pointercancel", "lostpointercapture"])
    target.addEventListener(kind, handle, true);
  canvas.renderAll();
  return {
    dispose: () => canvas.dispose(),
    reveal: () => node.scrollIntoView({ block: "nearest" }),
    update(next, positionOnly) {
      if (!positionOnly) {
        const result = preview(asset, next, span);
        range = span - result.width;
        photo.setElement(result);
        if (canvas.height !== result.height)
          canvas.setDimensions({ width: span, height: result.height });
      }
      photo.set({ left: Math.round((range * next.position) / 100) });
      photo.setCoords();
      canvas.renderAll();
    },
  };
}
