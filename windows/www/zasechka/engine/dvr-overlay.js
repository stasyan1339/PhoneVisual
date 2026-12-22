export function drawDvrVideo(ctx, source, sourceAspect) {
  const {width, height} = ctx.canvas;
  const ratio = sourceAspect === '4:3' ? 4 / 3 : sourceAspect === '16:9' ? 16 / 9 : source.width / source.height;
  const videoWidth = Math.min(width, height * ratio);
  const videoHeight = videoWidth / ratio;
  ctx.fillStyle = '#000';
  ctx.fillRect(0, 0, width, height);
  ctx.drawImage(source, (width - videoWidth) / 2, (height - videoHeight) / 2, videoWidth, videoHeight);
}

export function createDvrOverlay(width, height, overlay) {
  const canvas = new OffscreenCanvas(width, height);
  const ctx = canvas.getContext('2d');
  const unit = Math.max(1, Math.min(width / 640, height / 360));
  const margin = 12 * unit;
  const padding = 8 * unit;
  const lineHeight = 17 * unit;
  const maxWidth = width - 2 * margin;

  function receiverPanel(rows) {
    const boxHeight = rows.length * lineHeight + 2 * padding;
    const y = margin;
    let boxWidth = 0;
    for (const [text, emphasis] of rows) {
      ctx.font = (emphasis ? '700 ' : '500 ') + 13 * unit + 'px sans-serif';
      boxWidth = Math.max(boxWidth, ctx.measureText(text).width + 2 * padding);
    }
    ctx.fillStyle = '#10191fee';
    ctx.fillRect(margin, y, Math.min(maxWidth, boxWidth), boxHeight);
    ctx.fillStyle = '#58e3cf';
    ctx.fillRect(margin, y, 2 * unit, boxHeight);
    ctx.textBaseline = 'middle';
    rows.forEach(([text, emphasis], index) => {
      ctx.font = (emphasis ? '700 ' : '500 ') + 13 * unit + 'px sans-serif';
      ctx.fillStyle = emphasis ? '#b1f5ea' : '#f1f7f8';
      ctx.fillText(text, margin + padding, y + padding + (index + 0.5) * lineHeight, maxWidth - 2 * padding);
    });
  }

  receiverPanel([
    [overlay.receiver.title, true],
    [overlay.receiver.stats, false],
    [overlay.receiver.signal, false],
  ]);
  if (overlay.race) {
    const { pilot, clock, laps, format, leader } = overlay.race;
    const entries = [pilot, clock, ...laps, format, leader];
    const y = height - 23 * unit;
    const separator = '  ·  ';
    ctx.font = '600 ' + 13 * unit + 'px sans-serif';
    const available = width - 2 * padding;
    const total = ctx.measureText(entries.join(separator)).width;
    const scale = Math.min(1, available / Math.max(total, 1));
    ctx.fillStyle = '#10191fee';
    ctx.fillRect(0, y, width, height - y);
    ctx.fillStyle = '#58e3cf83';
    ctx.fillRect(0, y, width, unit);
    ctx.save();
    ctx.translate((width - total * scale) / 2, y + (height - y) / 2);
    ctx.scale(scale, scale);
    ctx.textBaseline = 'middle';
    let x = 0;
    for (const [index, entry] of entries.entries()) {
      ctx.fillStyle = index === 1 || index === entries.length - 1 ? '#b1f5ea' : '#f1f7f8';
      const text = entry + (index < entries.length - 1 ? separator : '');
      ctx.fillText(text, x, 0);
      x += ctx.measureText(text).width;
    }
    ctx.restore();
  }
  return canvas;
}
