package org.rigweb.kiosk.ui;

/** Precomputed scale metrics shared by all panels of one view. Filled
 * once in the facade's onSizeChanged; read-only afterwards. The base
 * u formula below is canonical for the geometry helpers: the facade
 * assigns {@link #u} with it, panels only read the fields and never
 * derive their own sizes from the raw view dimensions. It is not the
 * app's only scale: MonitorView keeps its own local copy of the base
 * formula, and the K4 popup panels carry their own control scale in
 * PopupPanels. */
public final class Geometry {
    public float u;               // max(0.4f, min(w/1024, h/600))
    public float fTiny, fLabel, fValue, fBody;
    public float pad, gap, cardR, borderW, innerPad, barH;
    public float viewW, viewH;
}
