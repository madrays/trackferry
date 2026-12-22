import { fillsFnosApp } from './fnos-rules.ts';

const key = 'tf.fnos';
const url = new URL(location.href);
let entry = false;
try {
  if (url.searchParams.has('fnos')) sessionStorage.setItem(key, '1');
  entry = sessionStorage.getItem(key) === '1';
} catch { entry = url.searchParams.has('fnos'); }
if (url.searchParams.has('fnos')) {
  url.searchParams.delete('fnos');
  history.replaceState(history.state, '', url.pathname + url.search + url.hash);
}

// 只在打开和转屏时看：弹出键盘也会让网页变矮，那时顶栏不能跳。
function settle() {
  const wide = innerWidth > innerHeight;
  const sides = [screen.width, screen.height];
  const screenHeight = wide ? Math.min(...sides) : Math.max(...sides);
  document.documentElement.classList.toggle('in-fnos', fillsFnosApp({ entry, ua: navigator.userAgent, screenHeight, height: innerHeight }));
}
settle();
addEventListener('orientationchange', () => setTimeout(settle, 300));
