// The graphical chain builder (owner decision 2026-12-30: «ввод цепочек
// сделать графический - выделяем галочками доступное, сортируем по
// приоритету (приоритетное выше)»). The left pane lists the selectable
// inventory — the models of the enabled gateways, qualified «шлюз/модель»,
// grouped per gateway; checked = included in the chain. The right pane is
// the priority order: top = tried first, reorderable with the up/down
// buttons. The order serializes to the EXISTING wire format verbatim — the
// ordered []string of «шлюз/модель» elements the backend expects for
// config.Alias.chain (§5.2, checkAliasChains) — a UI-only change. Entries
// the inventory no longer knows (a model removed from a gateway) still
// render in the order list, warn-muted, so a stored alias never silently
// loses data.

import type { ChainGroup } from "../logic";

export interface ChainBuilderProps {
  /** the chain entries in priority order (top = first tried) */
  chain: string[];
  onChange: (next: string[]) => void;
  /** the selectable inventory, grouped per enabled gateway */
  inventory: ChainGroup[];
}

export function ChainBuilder({ chain, onChange, inventory }: ChainBuilderProps) {
  const known = new Set<string>();
  for (const g of inventory) for (const e of g.entries) known.add(e);

  function toggle(entry: string, checked: boolean) {
    if (checked) onChange([...chain, entry]);
    else onChange(chain.filter((e) => e !== entry));
  }

  function move(i: number, dir: -1 | 1) {
    const j = i + dir;
    if (j < 0 || j >= chain.length) return;
    const next = [...chain];
    [next[i], next[j]] = [next[j], next[i]];
    onChange(next);
  }

  function removeAt(i: number) {
    onChange(chain.filter((_, j) => j !== i));
  }

  return (
    <div className="chain-builder">
      <div className="chain-side">
        <div className="chain-side-title">Доступные модели</div>
        {inventory.length === 0 && (
          <p className="empty">Нет доступных моделей: включённые шлюзы ещё не показали список.</p>
        )}
        {inventory.map((g) => (
          <div className="chain-group" key={g.gateway}>
            <div className="block-title chain-group-title">{g.gateway}</div>
            {g.entries.map((e) => (
              <label className="check chain-entry" key={e}>
                <input
                  type="checkbox"
                  checked={chain.includes(e)}
                  onChange={(ev) => toggle(e, ev.target.checked)}
                />{" "}
                {e.startsWith(g.gateway + "/") ? e.slice(g.gateway.length + 1) : e}
              </label>
            ))}
          </div>
        ))}
      </div>
      <div className="chain-side">
        <div className="chain-side-title">Порядок приоритета (сверху — первый)</div>
        {chain.length === 0 ? (
          <p className="empty">Цепочка пуста — отметьте модели галочками слева.</p>
        ) : (
          <ol className="chain-order">
            {chain.map((e, i) => {
              const dangling = !known.has(e);
              return (
                <li key={e + ":" + i} className={dangling ? "chain-item dangling" : "chain-item"}>
                  <span className="chain-pos">{i + 1}</span>
                  <span className="chain-name">{e}</span>
                  {dangling && <span className="chain-note">нет в списке</span>}
                  <span className="row-actions">
                    <button
                      type="button"
                      className="btn"
                      disabled={i === 0}
                      aria-label="выше"
                      onClick={() => move(i, -1)}
                    >
                      ↑
                    </button>
                    <button
                      type="button"
                      className="btn"
                      disabled={i === chain.length - 1}
                      aria-label="ниже"
                      onClick={() => move(i, 1)}
                    >
                      ↓
                    </button>
                    <button
                      type="button"
                      className="btn btn-danger"
                      aria-label="убрать"
                      onClick={() => removeAt(i)}
                    >
                      ×
                    </button>
                  </span>
                </li>
              );
            })}
          </ol>
        )}
      </div>
    </div>
  );
}
