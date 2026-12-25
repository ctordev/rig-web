// Local type declarations for the `qrcode` package (1.5.4): it ships no
// bundled types, and adding @types/qrcode would break the "qrcode is the
// only new dependency" rule of the authorization batch. Only the surface
// rig-web uses is declared: QRCode.toDataURL(text, options) -> the data
// URL of the QR image (the browser build resolves via the package's
// "browser" field; vite picks it up).

declare module "qrcode" {
  export interface QRCodeToDataURLOptions {
    /** quiet-zone width in modules (default 4 when unset via the option) */
    margin?: number;
    /** image width in pixels (the renderer scales the modules to fit) */
    width?: number;
    /** error-correction level (L/M/Q/H, default "L" in 1.5.x) */
    errorCorrectionLevel?: "L" | "M" | "Q" | "H";
    color?: {
      dark?: string;
      light?: string;
    };
  }

  export function toDataURL(
    text: string,
    opts?: QRCodeToDataURLOptions,
  ): Promise<string>;
}
