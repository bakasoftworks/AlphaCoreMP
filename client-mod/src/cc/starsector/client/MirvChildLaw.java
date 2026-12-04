package cc.starsector.client;

import com.fs.starfarer.api.combat.DamagingProjectileAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.loading.MissileSpecAPI;
import com.fs.starfarer.api.loading.WeaponSpecAPI;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

/**
 * Is a projectile a MIRV stage's child (a warhead, or the spent husk) rather than a weapon discharge?
 *
 * <p><b>Why.</b> The engine's MIRV missile AI mints every child, and the spent husk where the stage's spec
 * names one, with the LAUNCHER's weapon and source. A client scan that reads "own
 * source + a weapon" as "the own ship fired" therefore takes each warhead for a discharge of its launcher: it
 * declares up the wire a shot the server never fires (and the unwired-fire notice then reports it as a shot
 * that never reached the server), counts it as an own discharge, and pairs it against the launcher's next
 * real server discharge, stealing that pairing from the real shot.
 *
 * <p><b>The key.</b> A stage's children are named only inside its launcher missile spec's behavior params:
 * {@code projectileSpec} (the warhead) and {@code emptySpec} (the husk). A projectile is a child iff its own
 * spec id equals one of those two non-empty ids. In vanilla the key resolves sabot_srm to sabot_warhead2,
 * type_1_lrm (every Pilum) to pilum_second_stage, type_1_mirv to mirv_warhead (its emptySpec is commented out
 * in this build; the husk key stays for mods) and hydra to hydra_warhead.
 *
 * <p><b>What is never the key.</b> The spec's type and behavior strings: enum names a later engine build may
 * rename. Nor "the projectile's spec differs from its launcher's": that would also swallow a script-minted
 * projectile that IS the real shot, and a real shot dropped from the discharge accounting is a lost shot.
 *
 * <p>Public API only: a client-mod class carries no reference the mod classloader refuses. A null link in the
 * weapon-to-launcher-spec chain or a throwing read answers false (the projectile keeps the discharge
 * accounting it had before this law) and counts into {@link #unreadReads()}, which the fire meter prints.
 * Threads: the combat thread (the own-projectile scan and the onFire birth callback); the cache is guarded
 * anyway. The pure halves ({@link #childIds(JSONObject)}, {@link #isChildSpec(String, String, String)}) take
 * no engine object, so a game-free selftest drives them.
 *
 */
public final class MirvChildLaw {

    /** No child id named: the answer for a missile with no behavior params or a non-MIRV behavior. */
    private static final String[] NONE = new String[0];

    /** Past this many launcher specs the cache is cleared whole (a modded game may carry many missiles). */
    private static final int CACHE_CAP = 256;

    /** Launcher missile spec (by identity) to its {projectileSpec, emptySpec} ids, or {@link #NONE}. */
    private static final Map<Object, String[]> CHILD_IDS = new IdentityHashMap<>();

    private static final AtomicInteger UNREAD = new AtomicInteger();

    private MirvChildLaw() {
    }

    /** Null-chain and throwing reads since the client started (each answered false). */
    public static int unreadReads() {
        return UNREAD.get();
    }

    /**
     * Is {@code p} a MIRV stage's child: its launcher weapon's projectile spec is a missile spec whose behavior
     * params name {@code p}'s own spec id as the warhead or the husk? False for a null, for a gun's or beam's
     * projectile and for any unreadable link (counted).
     */
    public static boolean isMirvChild(DamagingProjectileAPI p) {
        try {
            WeaponAPI w = p == null ? null : p.getWeapon();
            WeaponSpecAPI ws = w == null ? null : w.getSpec();
            Object launcherSpec = ws == null ? null : ws.getProjectileSpec();
            if (launcherSpec == null) {
                UNREAD.incrementAndGet();
                return false;
            }
            if (!(launcherSpec instanceof MissileSpecAPI)) {
                return false; // a gun's projectile: no MIRV stage launched it
            }
            String[] ids = childIdsOf((MissileSpecAPI) launcherSpec);
            return ids.length == 2 && isChildSpec(p.getProjectileSpecId(), ids[0], ids[1]);
        } catch (Throwable t) {
            UNREAD.incrementAndGet();
            FallbackAnnounce.announceOnce("mirv-child-unread",
                    "MIRV child read threw " + t.getClass().getSimpleName() + "; the projectile counts as a discharge");
            return false;
        }
    }

    /** The launcher spec's child ids, read once per spec identity; a throwing behavior read propagates uncached. */
    private static String[] childIdsOf(MissileSpecAPI launcherSpec) {
        synchronized (CHILD_IDS) {
            String[] ids = CHILD_IDS.get(launcherSpec);
            if (ids == null) {
                ids = childIds(launcherSpec.getBehaviorJSON());
                if (CHILD_IDS.size() >= CACHE_CAP) {
                    CHILD_IDS.clear();
                }
                CHILD_IDS.put(launcherSpec, ids);
            }
            return ids;
        }
    }

    /**
     * The pure id read: a stage's behavior params to {projectileSpec, emptySpec}, an absent or empty one null;
     * an empty array when the params are null or name neither.
     */
    public static String[] childIds(JSONObject behavior) {
        if (behavior == null) {
            return NONE;
        }
        String child = nonEmpty(behavior.optString("projectileSpec", null));
        String husk = nonEmpty(behavior.optString("emptySpec", null));
        return child == null && husk == null ? NONE : new String[] {child, husk};
    }

    /**
     * The pure verdict: a projectile whose non-empty spec id equals the stage's warhead id or husk id is a child.
     * A null or empty projectile spec id (an engine blast carries none) is never a child.
     */
    public static boolean isChildSpec(String projectileSpecId, String childSpecId, String emptySpecId) {
        return projectileSpecId != null && !projectileSpecId.isEmpty()
                && (projectileSpecId.equals(childSpecId) || projectileSpecId.equals(emptySpecId));
    }

    private static String nonEmpty(String s) {
        return s == null || s.isEmpty() ? null : s;
    }
}
