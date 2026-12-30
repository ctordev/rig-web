// The landing view (vanilla index.html): the brand line and the five link
// cards. Kept as the "/" route so the legacy landing URL keeps working.

import { TopBar } from "../components/TopBar";
import { linkProps } from "../router";

const CARDS: Array<{ path: string; title: string; text: string }> = [
  { path: "/dashboard", title: "Дашборд", text: "Живое состояние шлюзов и моделей, графики скорости." },
  { path: "/settings", title: "Настройки", text: "Шлюзы, псевдонимы, правила, удалённый доступ." },
  { path: "/stats", title: "Статистика", text: "Окна, итоги, стоимость, вызовы инструментов." },
  { path: "/state", title: "Состояние", text: "Живые статусы шлюзов, моделей и маршрутов." },
  { path: "/login", title: "Вход", text: "Сессия администратора." },
];

export function LandingView() {
  return (
    <>
      <TopBar withLogout={false} />
      <main className="landing">
        <h1>llm-hub</h1>
        <p className="muted">Локальный LLM-хаб: прокси, балансировка, статистика.</p>
        <div className="cards">
          {CARDS.map((c) => (
            <a key={c.path} className="card link-card" {...linkProps(c.path)}>
              <h2>{c.title}</h2>
              <p>{c.text}</p>
            </a>
          ))}
        </div>
      </main>
    </>
  );
}
