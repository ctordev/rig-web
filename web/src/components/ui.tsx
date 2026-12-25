// Small shared presentational components: cards, stats, badges.

import { useCallback, useEffect, useLayoutEffect, useRef, useState, type ReactNode } from "react";

export function Card({
  title,
  badge,
  wide = false,
  children,
  className = "",
}: {
  title?: ReactNode;
  badge?: ReactNode;
  wide?: boolean;
  children: ReactNode;
  className?: string;
}) {
  return (
    <section className={`card${wide ? " card-wide" : ""}${className ? ` ${className}` : ""}`}>
      {(title !== undefined || badge !== undefined) && (
        <header className="card-head">
          <h2 className="card-title">{title}</h2>
          {badge !== undefined && <div className="card-badge">{badge}</div>}
        </header>
      )}
      {children}
    </section>
  );
}

export function Stats({ items }: { items: { label: string; value: ReactNode; tone?: string }[] }) {
  return (
    <div className="stats">
      {items.map((s) => (
        <div className="stat" key={s.label}>
          <div className="stat-label">{s.label}</div>
          <div className={`stat-value${s.tone ? ` tone-${s.tone}` : ""}`}>{s.value}</div>
        </div>
      ))}
    </div>
  );
}

export type BadgeTone = "ok" | "warn" | "err" | "info" | "dim" | "accent";

export function Badge({ tone = "dim", children, title }: { tone?: BadgeTone; children: ReactNode; title?: string }) {
  // the text sits in its own span: the badge caps at max-width: 100 % so a
  // long model id cannot widen the card head; ellipsis works on the text block
  return (
    <span className={`badge badge-${tone}`} data-tip={title}>
      <span className="badge-text">{children}</span>
    </span>
  );
}

/** A <details> for the wide tables: collapsed on phones (the ten-column
 *  request tables eat the vertical space), open on wide ones. The open state
 *  follows the breakpoint until the user toggles it by hand. */
export function Disclosure({ summary, children }: { summary: ReactNode; children: ReactNode }) {
  const [open, setOpen] = useState(() => !window.matchMedia("(max-width: 700px)").matches);
  // a manual choice freezes the breakpoint following for good; `progRef`
  // remembers the last programmatic value so the toggle event it causes is
  // not mistaken for a hand toggle
  const manualRef = useRef(false);
  const progRef = useRef(open);
  useEffect(() => {
    const mq = window.matchMedia("(max-width: 700px)");
    const onChange = () => {
      if (manualRef.current) return;
      const next = !mq.matches;
      progRef.current = next;
      setOpen(next);
    };
    mq.addEventListener("change", onChange);
    return () => mq.removeEventListener("change", onChange);
  }, []);
  return (
    <details
      className="disclosure"
      open={open}
      onToggle={(e) => {
        const next = e.currentTarget.open;
        if (next === progRef.current) return; // the breakpoint just set it
        manualRef.current = true;
        setOpen(next);
      }}
    >
      <summary className="disclosure-summary">{summary}</summary>
      {children}
    </details>
  );
}

export function EmptyState({ icon, title, hint }: { icon?: ReactNode; title: string; hint?: ReactNode }) {
  return (
    <div className="empty-state">
      {icon && <div className="empty-icon">{icon}</div>}
      <div className="empty-title">{title}</div>
      {hint && <div className="empty-hint">{hint}</div>}
    </div>
  );
}

/**
 * Accessibility wiring for the modal dialogs: Escape closes, Tab cycles
 * within the panel, the first focusable element takes the focus on open (a
 * descendant carrying `data-autofocus` wins — the login modal's token
 * input) and the opener gets it back on close. Put the returned ref on the
 * `.modal` element and give it `role="dialog" aria-modal="true"` + an
 * accessible name (aria-label/labelledby) — the hook covers the keyboard
 * behaviour only. The wiring follows the element's presence, so a
 * conditionally rendered modal (gpuOpen && …) is handled too.
 */
export function useDialog(onClose: () => void) {
  const closeRef = useRef(onClose);
  closeRef.current = onClose;
  const [el, setEl] = useState<HTMLDivElement | null>(null);
  const ref = useCallback((node: HTMLDivElement | null) => setEl(node), []);
  useEffect(() => {
    if (!el) return;
    const prev = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    const focusables = (): HTMLElement[] =>
      Array.from(
        el.querySelectorAll<HTMLElement>(
          'button, [href], input, select, textarea, [tabindex]:not([tabindex="-1"])',
        ),
      ).filter((n) => !n.hasAttribute("disabled"));
    // a field carrying data-autofocus wins over the first focusable (the
    // login modal focuses its token input, not the close button)
    const preferred = el.querySelector<HTMLElement>("[data-autofocus]:not([disabled])");
    (preferred ?? focusables()[0] ?? el).focus();
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        e.stopPropagation();
        closeRef.current();
        return;
      }
      if (e.key !== "Tab") return;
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
      prev?.focus();
    };
  }, [el]);
  return ref;
}

/* Global hover-hint layer: the native title bubble's behaviour (a delay
   while the cursor rests, then the bubble next to it) with the app's own
   skin. CSS ::after cannot read the cursor position or delay, so one fixed
   bubble follows the mouse over any [data-tip] element; flips near edges */
const TIP_DELAY = 600;

export function TipLayer() {
  const [tip, setTip] = useState<{ text: string; x: number; y: number } | null>(null);
  const curRef = useRef<Element | null>(null);
  const boxRef = useRef<HTMLDivElement | null>(null);
  const timerRef = useRef<number | null>(null);
  const posRef = useRef({ x: 0, y: 0 });

  useEffect(() => {
    const clearTimer = () => {
      if (timerRef.current !== null) {
        window.clearTimeout(timerRef.current);
        timerRef.current = null;
      }
    };
    const arm = (el: Element) => {
      clearTimer();
      timerRef.current = window.setTimeout(() => {
        timerRef.current = null;
        setTip({
          text: el.getAttribute("data-tip") ?? "",
          x: posRef.current.x,
          y: posRef.current.y,
        });
      }, TIP_DELAY);
    };
    const onOver = (e: MouseEvent) => {
      const t = e.target instanceof Element ? e.target.closest("[data-tip]") : null;
      if (t === curRef.current) return;
      curRef.current = t;
      posRef.current = { x: e.clientX, y: e.clientY };
      setTip(null);
      if (t) arm(t);
      else clearTimer();
    };
    const onMove = (e: MouseEvent) => {
      if (!curRef.current) return;
      posRef.current = { x: e.clientX, y: e.clientY };
      // a moving cursor must not raise the bubble: the stillness clock
      // restarts while the hint is pending
      if (timerRef.current !== null) arm(curRef.current);
      else setTip((p) => (p ? { ...p, x: e.clientX, y: e.clientY } : p));
    };
    const hide = () => {
      curRef.current = null;
      clearTimer();
      setTip(null);
    };
    const onScroll = () => {
      clearTimer();
      setTip(null);
    };
    const onLeave = (e: MouseEvent) => {
      if (!e.relatedTarget) hide();
    };
    document.addEventListener("mouseover", onOver);
    document.addEventListener("mousemove", onMove);
    document.addEventListener("mouseleave", onLeave);
    document.addEventListener("scroll", onScroll, true);
    window.addEventListener("blur", hide);
    return () => {
      clearTimer();
      document.removeEventListener("mouseover", onOver);
      document.removeEventListener("mousemove", onMove);
      document.removeEventListener("mouseleave", onLeave);
      document.removeEventListener("scroll", onScroll, true);
      window.removeEventListener("blur", hide);
    };
  }, []);

  // keep the bubble on screen: flip past the cursor when the right or
  // bottom edge is in the way
  useLayoutEffect(() => {
    const el = boxRef.current;
    if (!el || !tip) return;
    const r = el.getBoundingClientRect();
    let left = tip.x + 14;
    let top = tip.y + 18;
    if (left + r.width > window.innerWidth - 8) left = tip.x - r.width - 12;
    if (top + r.height > window.innerHeight - 8) top = tip.y - r.height - 12;
    el.style.left = `${left}px`;
    el.style.top = `${top}px`;
  }, [tip]);

  if (!tip) return null;
  return (
    <div
      ref={boxRef}
      className="tip-float"
      style={{ left: tip.x + 14, top: tip.y + 18 }}
      role="tooltip"
    >
      {tip.text}
    </div>
  );
}
