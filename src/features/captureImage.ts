import { loadImage } from '../services/imageValidation';
export { validateImage } from '../services/imageValidation';

export const fixtures = [
  { id: 'cabinet', name: '机柜外观', url: '/demo-media/cabinet.svg' },
  { id: 'indicators', name: '指示灯正常', url: '/demo-media/indicators.svg' },
  { id: 'panel', name: '控制面板', url: '/demo-media/panel.svg' },
  { id: 'indicators-abnormal', name: '指示灯异常', url: '/demo-media/indicators-abnormal.svg' },
] as const;

export function canvasBlob(canvas: HTMLCanvasElement, type = 'image/png'): Promise<Blob> {
  return new Promise((resolve, reject) => canvas.toBlob(blob => blob ? resolve(blob) : reject(new Error('图片处理失败，请重试。')), type, 0.92));
}

export async function loadFixture(id: string) {
  const fixture = fixtures.find(item => item.id === id);
  if (!fixture) throw new Error('演示素材不存在。');
  // Only bundled, allow-listed SVGs enter the canvas. User SVGs are never accepted.
  const image = await loadImage(fixture.url);
  const canvas = document.createElement('canvas');
  canvas.width = image.naturalWidth;
  canvas.height = image.naturalHeight;
  const context = canvas.getContext('2d');
  if (!context) throw new Error('浏览器无法处理图片，请使用文件上传。');
  context.drawImage(image, 0, 0);
  const blob = await canvasBlob(canvas);
  return { blob, width: canvas.width, height: canvas.height, name: `${fixture.name}（演示素材）.png` };
}
