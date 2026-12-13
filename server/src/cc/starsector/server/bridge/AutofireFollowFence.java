package cc.starsector.server.bridge;

/**
 * The autofire follow's FENCE: the one question the server asks before its gun is
 * re-pointed at the body a seat's kit named: would vanilla's own autofire have been ALLOWED to pick this
 * body for this gun right now? WHY an interface: the follow step (the proxy around the engine's autofire
 * plugin) and the rule set (vanilla's per-candidate eligibility clauses, mirrored one for one) are
 * written apart, and a contract row drives the step with a fence of its own.
 *
 * <p>The fence is the security bound of the follow: a row is client input, so a modified client may name
 * ANY id. The rule set therefore refuses everything vanilla could not have picked (out of range or arc, a
 * friend, a phased or dead body, a missile on a gun that runs no missile scan) and never widens a clause.
 * It runs only when the target is about to CHANGE, never every tick. A refusal leaves the gun free
 * (vanilla's own choice, exactly the pre-follow behaviour) and is counted by clause.
 *
 * <p>Engine handles are {@code Object}: server sources cannot name engine types.
 */
public interface AutofireFollowFence {

    /** The candidate passes every clause. */
    int PASS = 0;

    /**
     * Refusal: a MISSILE row on a gun that runs no missile scan (vanilla scans missiles only on a
     * point-defense gun). Without this clause a modified client could make any autofire gun shoot
     * missiles. Every other refusal code is the number of the transcribed vanilla clause that refused.
     */
    int CLAUSE_NOT_A_MISSILE_SCAN_GUN = 101;

    /** Every code is below this, so a meter counts refusals by clause in one fixed {@code int[]}. */
    int CLAUSE_CODES = 128;

    /**
     * @param weapon    the gun's engine weapon
     * @param ownShip   the seat's ship (the gun's owner)
     * @param candidate the body the row names, already resolved BY KIND to a live engine entity
     * @param rowKind   {@code AutofireFollowBlock.KIND_SHIP} or {@code AutofireFollowBlock.KIND_MISSILE}
     * @param plugin    the gun's own vanilla autofire plugin (the wrapped delegate): vanilla's candidate clauses lead
     *                  the body with an accuracy that reads the plugin's firing time on its current target, so a
     *                  rule set that mirrors them exactly reads it from here
     * @return {@link #PASS}, or the refusing clause's code ({@code 1..CLAUSE_CODES - 1})
     */
    int refusingClause(Object weapon, Object ownShip, Object candidate, int rowKind, Object plugin);
}
