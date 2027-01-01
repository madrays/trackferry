import { useEffect, useLayoutEffect } from 'react';
import { cancelPendingPlay, here, useHere } from '../here';
import { useToast } from './Toast';

/** What went wrong with a song of this device, and that a list put aside can be had back, on any page. */
export function HereSaid() {
  const { said, reconnecting } = useHere();
  const [toast, say] = useToast();
  useLayoutEffect(() => () => cancelPendingPlay(), []); // 控制页被登录或错误页替换时，不能在背后续播
  useEffect(() => {
    if (reconnecting) {
      say({ tone: 'busy', text: '网络中断，一分钟内会尝试续播', act: { label: '暂停', run: cancelPendingPlay } });
      return () => say(null);
    }
    if (!said) return;
    const { text, back } = said;
    say(back ? { tone: 'ok', text, act: { label: '放回', run: () => { here.back(back).catch((e: Error) => say({ tone: 'bad', text: e.message })); } } } : { tone: 'bad', text });
  }, [said, reconnecting]); // eslint-disable-line react-hooks/exhaustive-deps
  return toast;
}
