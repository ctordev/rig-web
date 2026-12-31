// The inline connection banner of the public views (owner directive
// 2026-12-31, AUTH-CLIENT): the public polls (status/history/stats) fail
// silently — no toast storm, no auth-gate ejection — and this strip is the
// only feedback: a quiet amber line at the top of the view while the hub
// does not answer, gone on the first successful poll (the decision lives
// in api/pollState.ts). styles.css is outside this batch's write set, so
// the strip carries its own inline styling on the canonical web-common
// tokens (--amber-* tints, the theme-aware --warn-solid text hue — the
// same family as the .badge-warn pill).

export function ConnBanner({ visible }: { visible: boolean }) {
  if (!visible) return null;
  return (
    <p
      role="status"
      style={{
        margin: "0 0 0.8rem",
        padding: "0.45rem 0.8rem",
        borderRadius: 8,
        border: "1px solid var(--amber-border)",
        background: "var(--amber-soft)",
        color: "var(--warn-solid)",
        fontSize: "0.9rem",
      }}
    >
      Нет связи с хабом — данные обновятся автоматически
    </p>
  );
}
