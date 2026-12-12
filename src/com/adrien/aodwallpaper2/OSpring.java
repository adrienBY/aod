package com.adrien.aodwallpaper2;

import android.animation.TimeInterpolator;

/**
 * v76: a spring interpolator with the same maths as OxygenOS' COUISpringInterpolator(stiffness, damping, 0, 0, 0):
 * mass 1, zero start velocity, the animation fraction is read as seconds of spring time (cut ratio 1) and the
 * result is normalised so that fraction 1 lands exactly on 1. Used for the OxygenOS lock -> AOD transition.
 */
final class OSpring implements TimeInterpolator {
    final double w, z;
    final float fin;

    OSpring(double stiffness, double damping) {
        w = Math.sqrt(stiffness <= 0 ? 40.0 : stiffness);
        z = damping <= 0 ? 1.15 : damping;
        float f = raw(1f);
        fin = f != 0f ? f : 1f;
    }

    float raw(float f) {
        double t = Math.max(0f, f), c;
        if (z < 1.0) {
            double wd = Math.sqrt(1.0 - z * z) * w;
            c = Math.exp(-z * w * t) * (Math.cos(wd * t) + Math.sin(wd * t) * (z * w / wd));
        } else if (z == 1.0) {
            c = Math.exp(-w * t) * (1.0 + w * t);
        } else {
            double s = Math.sqrt(z * z - 1.0) * w;
            c = (Math.cosh(s * t) * s + Math.sinh(s * t) * (z * w)) * (Math.exp(-z * w * t) / s);
        }
        return (float) (1.0 - c);
    }

    @Override public float getInterpolation(float f) {
        if (f <= 0f) return 0f;
        if (f >= 1f) return 1f;
        return raw(f) / fin;
    }

    /** OxygenOS "Alpha_Spring" (panoramic AOD scene): stiffness 320, critically damped. */
    static final OSpring ALPHA = new OSpring(320, 1.0);
    /** OxygenOS "Scale_Spring_screen-on" used by PanoramicScreenOffAnimFromUnlock: stiffness 110, default damping 1.15. */
    static final OSpring SCALE = new OSpring(110, 0);
}
