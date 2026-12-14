// Small shared presentational components: cards, stats, badges.

import { useEffect, useState, type ReactNode } from "react";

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
  // the text sits in its own span: the badge itself caps at max-width: 100 %
  // so a long model id cannot push the card head wider, and text-overflow
  // ellipsis only works on the block that actually holds the text
  return (
    <span className={`badge badge-${tone}`} data-tip={title}>
      <span className="badge-text">{children}</span>
    </span>
  );
}

/** A <details> for the wide tables: collapsed on phones, where the ten-
 *  column request tables eat the page's vertical space, open on wide ones
 *  (where the summary hides itself, CSS, so desktop looks as before). The
 *  content stays in the DOM either way; the open state follows the
 *  breakpoint until the user toggles it by hand. */
export function Disclosure({ summary, children }: { summary: ReactNode; children: ReactNode }) {
  const [open, setOpen] = useState(() => !window.matchMedia("(max-width: 700px)").matches);
  useEffect(() => {
    const mq = window.matchMedia("(max-width: 700px)");
    const onChange = () => setOpen(!mq.matches);
    mq.addEventListener("change", onChange);
    return () => mq.removeEventListener("change", onChange);
  }, []);
  return (
    <details className="disclosure" open={open} onToggle={(e) => setOpen(e.currentTarget.open)}>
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
