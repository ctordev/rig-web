// Local type declarations for the `qrcode` package (1.5.4): it ships no
// bundled types. Only the surface the app uses is declared:
//   QRCode.create(text, options)     -> the QR object (version, module
//                                      matrix, encoding segments) — the
//                                      contract-test surface;
//   QRCode.toDataURL(text, options)  -> the data URL of the QR image (the
//                                      browser build resolves via the
//                                      package's "browser" field; vite picks
//                                      it up).
// The provisioning contract (plan §11.5, §13.10): the payload is a JSON
// string encoded in BYTE mode, the error-correction level is pinned "L" at
// every call site, and the Android decoder accepts byte mode versions 1–10
// only — the view guards qr.version > 10. The package's string optimizer
// splits a JSON payload into mixed Numeric/Alphanumeric/Byte segments (the
// digits and the uppercase header are cheaper that way), and the Android
// decoder treats a non-byte segment as a decode error — so every call site
// passes an explicit `mode: "byte"` segment instead of a bare string.

declare module "qrcode" {
  export interface QRCodeToDataURLOptions {
    /** quiet-zone width in modules (the vanilla renderer used 4) */
    margin?: number;
    /** image width in pixels (the renderer scales the modules to fit) */
    width?: number;
    /** error-correction level (L/M/Q/H; the app pins "L" — Android
     *  decoder contract, plan §13.10) */
    errorCorrectionLevel?: "L" | "M" | "Q" | "H";
    color?: {
      dark?: string;
      light?: string;
    };
  }

  /** one pre-built input segment: the "byte" mode hint pins byte mode and
   *  bypasses the package's mixed-mode optimizer (the Android decoder of
   *  plan §13.10 rejects non-byte segments as decode errors) */
  export interface QRCodeSegmentInput {
    data: string;
    mode?: "byte" | "numeric" | "alphanumeric" | "kanji";
  }

  /** one encoding segment of a created QR code */
  export interface QRCodeSegment {
    /** the encoding mode: {id: "Byte"|"Numeric"|"Alphanumeric"|..., bit} */
    mode: { id: string; bit: number; ccBits?: number[] };
    data: unknown;
  }

  /** the object QRCode.create() returns */
  export interface QRCodeObject {
    /** the module matrix: size × size, data[row * size + col] is 0/1 */
    modules: { size: number; data: Uint8Array };
    version: number;
    errorCorrectionLevel: { bit: number };
    segments: QRCodeSegment[];
  }

  /** the data input: a string (the package optimizes the mode split itself)
   *  or pre-built segments (the mode is pinned per segment) */
  export type QRCodeData = string | QRCodeSegmentInput[];

  export function create(data: QRCodeData, opts?: QRCodeToDataURLOptions): QRCodeObject;

  export function toDataURL(
    data: QRCodeData,
    opts?: QRCodeToDataURLOptions,
  ): Promise<string>;
}
