// Clipboard write with the legacy fallback, shared by the copy buttons of
// the «Доступ» card and the «Киоск (APK)» settings block. The async
// clipboard API needs a secure context (https or localhost), and the rig
// serves plain http on the LAN before TLS is switched on — the textarea +
// execCommand path keeps the buttons working there.

/** writes text to the clipboard; resolves false when neither path worked
 *  (the callers then show the manual-copy hint) */
export async function copyText(text: string): Promise<boolean> {
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text);
      return true;
    }
  } catch {
    /* fall through to the legacy path */
  }
  try {
    const ta = document.createElement("textarea");
    ta.value = text;
    ta.setAttribute("readonly", "");
    ta.style.position = "fixed";
    ta.style.opacity = "0";
    document.body.appendChild(ta);
    try {
      ta.select();
      return document.execCommand("copy");
    } finally {
      document.body.removeChild(ta);
    }
  } catch {
    return false;
  }
}
