/** The other browser whose song the last send to a speaker replaced; '' when none. */
let took = '';
let skipped = 0;
export const setTook = (from?: string, count = 0) => { took = from ?? ''; skipped = count; };
/** Added to a "sent" message so whoever took the speaker knows from whom. */
export const tookNote = () => (took ? `，接替了${took}在放的歌` : '') + (skipped > 0 ? `，已跳过 ${skipped} 首音箱放不了的歌` : '');
