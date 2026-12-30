// The tiny path router: the SPA serves six routes (/ the landing, /login
// and the four pages); navigation is pushState + a custom event, the
// browser back/forward via popstate. The Go handler maps the legacy
// .html URLs onto these routes (301) and serves index.html for every SPA
// route, so a direct load or a refresh lands on the right view.

import { useEffect, useState, type MouseEvent } from "react";

export const ROUTES = ["/", "/login", "/dashboard", "/state", "/stats", "/settings"] as const;
export type Route = (typeof ROUTES)[number];

const NAV_EVENT = "llmhub:navigate";

/** navigate without a reload: pushState + notify the subscribers */
export function navigate(path: string) {
  if (path === window.location.pathname) return;
  window.history.pushState(null, "", path);
  window.dispatchEvent(new Event(NAV_EVENT));
}

/** replace the current history entry (the 401 gate: an expired session must
 *  not leave a dead page entry behind — the vanilla location.replace) */
export function replace(path: string) {
  if (path === window.location.pathname) return;
  window.history.replaceState(null, "", path);
  window.dispatchEvent(new Event(NAV_EVENT));
}

function currentPath(): string {
  return window.location.pathname;
}

/** the active route path, re-rendering on navigation */
export function usePath(): string {
  const [path, setPath] = useState(currentPath);
  useEffect(() => {
    const update = () => setPath(currentPath());
    window.addEventListener("popstate", update);
    window.addEventListener(NAV_EVENT, update);
    return () => {
      window.removeEventListener("popstate", update);
      window.removeEventListener(NAV_EVENT, update);
    };
  }, []);
  return path;
}

/** a same-app link: a real <a> (middle-click, open-in-new-tab keep
 *  working) whose plain left clicks go through navigate() */
export function linkProps(path: string) {
  return {
    href: path,
    onClick: (ev: MouseEvent) => {
      if (ev.defaultPrevented || ev.button !== 0 || ev.metaKey || ev.ctrlKey || ev.shiftKey || ev.altKey)
        return;
      ev.preventDefault();
      navigate(path);
    },
  };
}
