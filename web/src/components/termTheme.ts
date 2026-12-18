// The xterm colour palette shared by every terminal view (Server tab,
// LogView): one object so a re-colour cannot leave one terminal behind.
// Literal hex, not CSS vars: xterm paints the canvas itself, cannot resolve var().

import type { ITheme } from "@xterm/xterm";

export const TERM_THEME: ITheme = {
  background: "#0d1119",
  foreground: "#d5dee8",
  cursor: "#7ee2a8",
  cursorAccent: "#0d1119",
  selectionBackground: "#264f7880",
  black: "#0d1119",
  red: "#e06c75",
  green: "#98c379",
  yellow: "#e5c07b",
  blue: "#61afef",
  magenta: "#c678dd",
  cyan: "#56b6c2",
  white: "#d5dee8",
  brightBlack: "#5c6370",
  brightRed: "#e06c75",
  brightGreen: "#98c379",
  brightYellow: "#e5c07b",
  brightBlue: "#61afef",
  brightMagenta: "#c678dd",
  brightCyan: "#56b6c2",
  brightWhite: "#ffffff",
};
