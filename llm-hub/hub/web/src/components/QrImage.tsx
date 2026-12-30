// The provisioning QR (plan §11.5, §13.10): the JSON payload of
// GET /api/qr/lan or /api/qr/relay rendered with the npm `qrcode` package
// (owner decision Q40 — replaces the dependency-free qr.js). The contract:
// byte mode, error-correction level pinned "L" at every call site, versions
// 1–10 only (the Android decoder accepts byte mode v1–10 EC L; a payload
// beyond the v10-L capacity of 271 bytes fails with the vanilla message,
// never truncation). The rendering is a data-URL <img> — the hub CSP allows
// data: images only.
//
// Byte mode is pinned with an explicit `{ data, mode: "byte" }` segment, not
// a bare string: the package's string optimizer splits a JSON payload into
// mixed Numeric/Alphanumeric/Byte segments (its digits and any uppercase
// header are cheaper that way), and the Android decoder of plan §13.10
// treats a non-byte segment as a decode error. One byte segment per payload
// is exactly what the vanilla qr.js emitted.

import { useEffect, useState } from "react";
import { create, toDataURL, type QRCodeSegmentInput } from "qrcode";
import { qrErrorText } from "../logic";

/** the Android decoder's version ceiling (vanilla qr.js MAX v10) */
const MAX_VERSION = 10;
/** the image width in px — the deliberate source size shared with the
 *  rig-web web app (web/src/components/AccessCard.tsx, QR_PX = 800):
 *  styles.css caps the DISPLAY size at the container width and the square
 *  ratio holds while it shrinks, so narrow screens never overflow */
const QR_PX = 800;

/** the payload as a single pinned byte-mode segment (see the header note) */
function byteSegment(json: string): QRCodeSegmentInput[] {
  return [{ data: json, mode: "byte" }];
}

export function QrImage({
  payload,
  alt,
}: {
  /** the API payload object (JSON.stringify'd here — byte mode) */
  payload: unknown;
  alt: string;
}) {
  const [url, setUrl] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    let cancelled = false;
    setUrl(null);
    setError(null);
    if (payload === null || payload === undefined) return;
    const json = JSON.stringify(payload);
    const segments = byteSegment(json);
    // the version/capacity guard runs on the encoding itself: a payload
    // beyond v10-L fails with the explicit vanilla message
    try {
      const qr = create(segments, { errorCorrectionLevel: "L" });
      if (qr.version > MAX_VERSION) {
        setError(qrErrorText("payload_too_large"));
        return;
      }
    } catch (e) {
      setError(qrErrorText(e));
      return;
    }
    toDataURL(segments, { errorCorrectionLevel: "L", width: QR_PX, margin: 4 })
      .then((dataUrl) => {
        if (!cancelled) setUrl(dataUrl);
      })
      .catch((e) => {
        if (!cancelled) setError(qrErrorText(e));
      });
    return () => {
      cancelled = true;
    };
  }, [payload]);

  if (error) return <p className="error">{error}</p>;
  if (!url) return <div className="qr-pending" aria-hidden="true" />;
  return <img className="qr-img" src={url} width={QR_PX} height={QR_PX} alt={alt} />;
}
