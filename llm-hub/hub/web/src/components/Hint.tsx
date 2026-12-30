// The contextual hint (owner decision 2026-12-30: «нужны подсказки.
// оформить как всплывающие окна. везде»): a small info-icon trigger next to
// a field, section title or control that opens a floating popup on hover
// AND keyboard focus; Esc closes, a click toggles, the popup carries
// role="tooltip" and the trigger references it through aria-describedby
// while it is open. The popup is passive (pointer-events: none — it never
// intercepts clicks) and follows the canonical tokens in both themes. The
// class family is .tip* on purpose: base.css already carries a .hint recipe
// (a block of helper text), so the popup must not reuse that name.

import { useId, useState, type FocusEvent, type KeyboardEvent } from "react";

export interface HintProps {
  /** the hint text: 1–2 sentences (what the value means, units, effect) */
  text: string;
  /** accessible name of the trigger (screen readers announce it) */
  label?: string;
}

export function Hint({ text, label = "Подсказка" }: HintProps) {
  const [open, setOpen] = useState(false);
  const popId = useId();

  function onKeyDown(ev: KeyboardEvent) {
    if (ev.key === "Escape") {
      ev.stopPropagation();
      setOpen(false);
    }
  }

  function onBlur(ev: FocusEvent) {
    // close when the focus leaves the trigger (the popup itself is passive)
    if (!ev.currentTarget.contains(ev.relatedTarget as Node | null)) setOpen(false);
  }

  return (
    <span
      className="tip"
      onMouseEnter={() => setOpen(true)}
      onMouseLeave={() => setOpen(false)}
      onKeyDown={onKeyDown}
      onBlur={onBlur}
    >
      <button
        type="button"
        className="tip-trigger"
        aria-label={label}
        aria-describedby={open ? popId : undefined}
        onFocus={() => setOpen(true)}
        onClick={(ev) => {
          ev.preventDefault(); // never activate the surrounding label's control
          setOpen((o) => !o);
        }}
      >
        <svg viewBox="0 0 16 16" width="13" height="13" aria-hidden="true">
          <circle cx="8" cy="8" r="6.4" fill="none" stroke="currentColor" strokeWidth="1.4" />
          <circle cx="8" cy="4.9" r="0.95" fill="currentColor" />
          <rect x="7.15" y="6.9" width="1.7" height="4.4" rx="0.85" fill="currentColor" />
        </svg>
      </button>
      {open && (
        <span role="tooltip" id={popId} className="tip-pop">
          {text}
        </span>
      )}
    </span>
  );
}
