package org.rigweb.kiosk.ui;

/** Precomputed scale metrics shared by all panels of one view. Filled
 * once in the facade's onSizeChanged; read-only afterwards. The u-scale
 * formula lives here and nowhere else: the facade assigns {@link #u}
 * with the formula below, panels only read the fields and never derive
 * their own sizes from the raw view dimensions. */
public final class Geometry {
    public float u;               // max(0.4f, min(w/1024, h/600))
    public float fTiny, fLabel, fValue, fBody;
    public float pad, gap, cardR, borderW, innerPad, barH;
    public float viewW, viewH;
}
