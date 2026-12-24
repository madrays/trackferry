import { chromium } from 'playwright';

// 默认的无界面 Chromium 在 Apple 芯片上使用 SwiftShader。只在探测到硬件合成时启用 Metal。
export async function launchBrowser() {
  if (process.platform !== 'darwin' || process.arch !== 'arm64') return chromium.launch();
  let browser;
  try {
    browser = await chromium.launch({ args: ['--use-angle=metal', '--enable-gpu'] });
    const session = await browser.newBrowserCDPSession();
    const { gpu } = await session.send('SystemInfo.getInfo');
    await session.detach();
    if (gpu.featureStatus.gpu_compositing === 'enabled' && gpu.auxAttributes.glRenderer.includes('Metal Renderer')) return browser;
  } catch (error) {
    console.warn('探测 Metal 失败，使用默认渲染方式', error.message);
  }
  await browser?.close();
  return chromium.launch();
}

// 同一演示服只并行两个独立的只读会话，写入和交互仍串行。
export async function inPairs(items, check) {
  for (let i = 0; i < items.length; i += 2) await Promise.all(items.slice(i, i + 2).map(check));
}
