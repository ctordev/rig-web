// The modal dialog (owner decision 2026-12-30: the settings editors open
// «всплывающее окно» instead of inline spoilers). The visual recipe is the
// shared base.css .modal-backdrop/.modal family (canonical tokens, both
// themes); the accessibility wiring follows the rig-web useDialog pattern:
// focus moves into the dialog on open (the first [data-autofocus] field,
// else the first focusable), Esc and a backdrop click close it, Tab cycles
// within the panel, the opener gets the focus back on close and the body
// scroll is locked while open (no leak behind the backdrop). role=dialog +
// aria-modal + the labelled title come from the markup below. No new deps.

import {
  useCallback,
  useEffect,
  useId,
  useRef,
  type MouseEvent,
  type ReactNode,
} from "react";

export interface ModalProps {
  /** the dialog title — also the accessible name via aria-labelledby */
  title: string;
  /** optional second head line (the base.css .modal-sub recipe) */
  sub?: string;
  /** Esc / backdrop click / the close button */
  onClose: () => void;
  children: ReactNode;
}

export function Modal({ title, sub, onClose, children }: ModalProps) {
  const titleId = useId();
  const panelRef = useRef<HTMLDivElement | null>(null);
  // the latest onClose without re-running the mount effect
  const closeRef = useRef(onClose);
  closeRef.current = onClose;

  useEffect(() => {
    const el = panelRef.current;
    if (!el) return;
    // the opener: focus returns to it on close
    const prev = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    const focusables = (): HTMLElement[] =>
      Array.from(
        el.querySelectorAll<HTMLElement>(
          'button, [href], input, select, textarea, [tabindex]:not([tabindex="-1"])',
        ),
      ).filter((n) => !n.hasAttribute("disabled"));
    // a field carrying data-autofocus wins over the first focusable
    const preferred = el.querySelector<HTMLElement>("[data-autofocus]:not([disabled])");
    (preferred ?? focusables()[0] ?? el).focus();

    // body scroll lock while open; the scrollbar-width compensation keeps
    // the page from shifting when the bar disappears
    const prevOverflow = document.body.style.overflow;
    const prevPaddingRight = document.body.style.paddingRight;
    const barWidth = window.innerWidth - document.documentElement.clientWidth;
    document.body.style.overflow = "hidden";
    if (barWidth > 0) {
      document.body.style.paddingRight = `calc(${prevPaddingRight} + ${barWidth}px)`;
    }

    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        e.stopPropagation();
        closeRef.current();
        return;
      }
      if (e.key !== "Tab") return;
      // the focus trap: Tab cycles within the panel
      const list = focusables();
      if (list.length === 0) {
        e.preventDefault();
        return;
      }
      const first = list[0];
      const last = list[list.length - 1];
      const active = document.activeElement;
      if (e.shiftKey) {
        if (active === first || !el.contains(active)) {
          e.preventDefault();
          last.focus();
        }
      } else if (active === last || !el.contains(active)) {
        e.preventDefault();
        first.focus();
      }
    };
    document.addEventListener("keydown", onKey);
    return () => {
      document.removeEventListener("keydown", onKey);
      document.body.style.overflow = prevOverflow;
      document.body.style.paddingRight = prevPaddingRight;
      prev?.focus();
    };
  }, []);

  // close on a backdrop click, never on a drag that starts inside the panel
  const onBackdropMouseDown = useCallback(
    (ev: MouseEvent) => {
      if (ev.target === ev.currentTarget) onClose();
    },
    [onClose],
  );

  return (
    <div className="modal-backdrop" onMouseDown={onBackdropMouseDown}>
      <div className="modal" role="dialog" aria-modal="true" aria-labelledby={titleId} ref={panelRef}>
        <div className="modal-head">
          <div className="modal-head-text">
            <div className="modal-title" id={titleId}>
              {title}
            </div>
            {sub && <div className="modal-sub">{sub}</div>}
          </div>
          <button type="button" className="btn" aria-label="Закрыть" onClick={onClose}>
            ×
          </button>
        </div>
        {children}
      </div>
    </div>
  );
}
