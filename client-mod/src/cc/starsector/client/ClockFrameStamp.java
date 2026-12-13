package cc.starsector.client;

import java.util.EnumSet;

import com.fs.starfarer.api.combat.CombatEngineLayers;
import com.fs.starfarer.api.combat.CombatEntityAPI;
import com.fs.starfarer.api.combat.CombatLayeredRenderingPlugin;
import com.fs.starfarer.api.combat.ViewportAPI;

/**
 * The per-frame clock law's EARLY STAMP: one wall-clock read as near the top of every frame as a mod can get.
 * A layered rendering plugin on {@link CombatEngineLayers#BELOW_PLANETS} only (the first layer the engine
 * renders), never culled, drawing nothing. The engine calls {@link #render} once a frame: after its loop
 * bookkeeping, the background and the bottom particles; before the world render, the pre-core input hook and
 * the advance. The gap between two stamps is therefore the span of wall time the engine's credit of the later
 * frame covers, which is the {@code dt} {@link ClockFrameLaw} steps that frame by.
 *
 *
 * <p>The reader ({@link ClockServoLane#preStep}) compares {@link #frames} with the count it saw at its previous
 * call: a stamp counts only when it was taken in the reader's own frame. The stamp keeps running through a pause
 * (the engine renders while paused); the reader decides what a paused frame means.
 *
 * <p>The engine's caller of {@link #render} has no guard (a throw there ends the combat), so the body sits in a
 * catch-all that counts ({@link #faults}). Frame-loop cost: one {@code System.nanoTime()}, two field writes and
 * one increment a frame; no allocation, no logging. Render thread only.
 *
 *
 */
final class ClockFrameStamp implements CombatLayeredRenderingPlugin {

    /** The one layer: the first the engine renders, so the stamp sits before the whole world render. */
    private static final EnumSet<CombatEngineLayers> LAYERS = EnumSet.of(CombatEngineLayers.BELOW_PLANETS);

    private long lastNanos;
    private long prevNanos;
    private long frames;
    private int faults;
    private boolean retired;

    @Override
    public void init(CombatEntityAPI entity) {
    }

    @Override
    public void cleanup() {
    }

    @Override
    public boolean isExpired() {
        return retired; // the engine's own sweep drops an expired plugin
    }

    @Override
    public void advance(float amount) {
    }

    @Override
    public EnumSet<CombatEngineLayers> getActiveLayers() {
        return LAYERS;
    }

    @Override
    public float getRenderRadius() {
        return Float.MAX_VALUE; // never culled: the viewport test adds this radius to its own edges
    }

    @Override
    public void render(CombatEngineLayers layer, ViewportAPI viewport) {
        try {
            if (layer == CombatEngineLayers.BELOW_PLANETS) {
                stampAt(System.nanoTime());
            }
        } catch (Throwable t) {
            faults++;
        }
    }

    /** One stamp at {@code nanos} (a {@code System.nanoTime()} reading; the rows' rig passes its own clock). */
    void stampAt(long nanos) {
        prevNanos = lastNanos;
        lastNanos = nanos;
        frames++;
    }

    /** The teardown mark: {@link #isExpired} turns true and the engine drops the plugin. */
    void retire() {
        retired = true;
    }

    /** Stamps taken so far (&gt;= 0); the reader's "was one taken this frame" test is a change of this count. */
    long frames() {
        return frames;
    }

    /** The latest stamp, nanoseconds on the {@code System.nanoTime()} clock; meaningful once {@link #frames} &gt;= 1. */
    long lastNanos() {
        return lastNanos;
    }

    /** The stamp before the latest; meaningful once {@link #frames} &gt;= 2. */
    long prevNanos() {
        return prevNanos;
    }

    /** Throws {@link #render} swallowed (&gt;= 0; expected 0): each is a frame the clock missed. */
    int faults() {
        return faults;
    }
}
