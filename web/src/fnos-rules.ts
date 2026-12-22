// 飞牛 App 1.36 起，应用入口可以铺满整个屏幕，只在右上角留一个菜单（fnos-app/app/ui/config 的
// feature.app）。这时顶栏要让开状态栏和那个菜单。飞牛没有告诉网页「现在是铺满的」，只能自己认。

/** 飞牛 App 里的网页视图，而不是普通浏览器：安卓带 wv 或 Version/4.0，iOS 不带 Safari。 */
export function isWebView(ua: string): boolean {
  if (/Android/.test(ua)) return /; wv\)|Version\/4\.0 Chrome\//.test(ua);
  return /iPhone|iPad|iPod|Macintosh/.test(ua) && /AppleWebKit/.test(ua) && !/Safari\/|Chrome\//.test(ua);
}

/**
 * 从飞牛 App 的应用入口打开、并且铺满了屏幕。旧版 App 自己有一条导航栏，网页比屏幕矮一截
 * （状态栏加导航栏，至少 90），那时不用再让。
 */
export function fillsFnosApp(o: { entry: boolean; ua: string; screenHeight: number; height: number }): boolean {
  return o.entry && isWebView(o.ua) && o.screenHeight - o.height < 90;
}
