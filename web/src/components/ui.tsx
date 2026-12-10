// Small shared presentational components: cards, stats, badges.

import type { ReactNode } from "react";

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
    <span className={`badge badge-${tone}`} title={title}>
      <span className="badge-text">{children}</span>
    </span>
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
