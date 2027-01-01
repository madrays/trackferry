/** 读静止轮廓。圆角按图片比例裁切，缩放时不用再叠一层带圆角的图。 */
export function coverFrame(el: Element) {
  const { left, top, width, height } = el.getBoundingClientRect();
  const style = getComputedStyle(el);
  const r = style.borderTopLeftRadius;
  const radius = r.endsWith('%') ? r : 100 * parseFloat(r) / width + '%';
  const clipPath = style.clipPath === 'none' ? `inset(0 round ${radius})` : style.clipPath;
  return { left, top, width, height, clipPath };
}

type Frame = ReturnType<typeof coverFrame>;

/** 相对原图左上角移动，保持等比缩放。 */
export function coverPose(rect: Frame, origin: Frame) {
  const x = rect.left - origin.left, y = rect.top - origin.top;
  return { transform: `translate(${x}px, ${y}px) scale(${rect.width / origin.width})`, clipPath: rect.clipPath };
}
