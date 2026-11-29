package com.jiacimu.lulu.games

import kotlin.math.abs

/**
 * Shared game-only pacing. A phone turn needs a new utterance; a co-op game
 * also has a real world and a previously chosen companion goal.
 *
 * The timer is only a clock for already-owned physical plans. It never infers
 * what a speaker "meant", creates a target, or buys a Game-model request.
 */
internal object GameCoopPacing {
    const val PLANNED_STEP_MS: Long = com.jiacimu.lulu.data.CharacterSceneCadence.GAME_PLANNED_STEP_MS

    fun canTick(
        hasPlan: Boolean,
        isForeground: Boolean,
        navigating: Boolean,
        thinking: Boolean,
        playerSpeaking: Boolean,
        nearbyThreat: Boolean,
    ): Boolean = hasPlan && isForeground && !navigating && !thinking &&
        !playerSpeaking && !nearbyThreat

    /**
     * One companion's local route step must not wake unrelated characters'
     * paid Game model calls. Replan only the role whose goal really ended, or
     * a role addressed by a new player message. Ordinary player turns retain
     * the existing game decision policy.
     */
    fun mayReplanAfterTick(
        currentTurn: Int,
        lastCompanionTickTurn: Int,
        actorId: String,
        finishedGoals: Set<String>,
        hasOwnerMessage: Boolean,
    ): Boolean = hasOwnerMessage ||
        currentTurn != lastCompanionTickTurn || actorId in finishedGoals

    fun islandMemberHasPlan(s: BlockIslandState, id: String): Boolean =
        id in s.companionTravel ||
            s.houseProject?.let { it.ownerId == id &&
                it.phase in setOf("building", "demolishing") } == true

    fun islandHasPlan(s: BlockIslandState, autonomous: Boolean): Boolean {
        if (!autonomous || s.world.finished) return false
        val activeIds = s.world.friends.filter { it.hp > 0 }.map { it.id }.toSet()
        if (activeIds.isEmpty()) return false
        return s.companionTravel.keys.any { it in activeIds } ||
            s.houseProject?.let { it.ownerId in activeIds &&
                it.phase in setOf("building", "demolishing") } == true
    }

    /**
     * Held movement still produces real player turns. Reconsider on a modest
     * turn boundary instead of one paid model call per joystick repeat. This
     * only schedules the *same* role's decision, never picks their next action.
     * A threat earns a faster observation than an uneventful corridor.
     */
    /** A newly visible guard windup is an actual combat change, not a timer. */
    fun relicImmediateThreat(s: RelicRun): Boolean =
        s.phase in setOf(RelicPhase.EXPLORE,RelicPhase.EXTRACT) &&
            s.mobs.any { it.hp>0 && it.windup && s.visible(it.x,it.y) &&
                RelicEscapeRules.distance(it.x,it.y,s.hero.x,s.hero.y)<=3 }

    fun relicHeldDecisionDue(s: RelicRun, lastObservedTurn: Int): Boolean {
        if (s.phase !in setOf(RelicPhase.EXPLORE, RelicPhase.EXTRACT, RelicPhase.DOWNED)) return false
        if (s.allies.none { it.hp > 0 && it.id !in s.coopPlans }) return false
        val minimumTurns = if (relicThreat(s)) 4 else 8
        return s.turns.toLong() - lastObservedTurn.toLong() >= minimumTurns
    }

    /**
     * Nearby threats must not paralyse an already chosen support/rescue plan.
     * Unsafe side errands stay paused. The tick only advances approved teammate
     * actions; it never moves the player or takes a free enemy combat turn.
     */
    fun relicTickActors(s: RelicRun): Set<String> {
        val threatened = relicThreat(s)
        return s.allies.asSequence().filter { actor ->
            RelicCoopTravel.hasPendingStep(s, actor) &&
                (!threatened || s.playerEscaped || s.coopPlans[actor.id]?.kind in setOf("support", "rescue", "cover"))
        }.map { it.id }.toSet()
    }

    fun relicHasPlan(s: RelicRun): Boolean =
        s.phase in setOf(RelicPhase.EXPLORE, RelicPhase.EXTRACT, RelicPhase.DOWNED) &&
            s.allies.any { RelicCoopTravel.hasPendingStep(s, it) }

    /** Idle camera time must never silently kill an AFK player. */
    fun islandThreat(s: BlockIslandState): Boolean =
        s.world.hp <= 3 || s.world.mobs.any { it.hp > 0 &&
            abs(it.x - s.world.x) + abs(it.y - s.world.y) <= 2 }

    fun relicThreat(s: RelicRun): Boolean {
        if(s.playerEscaped) return s.allies.any { a -> a.hp>0 && a.id !in s.escapedAllies &&
            s.mobs.any { it.hp>0 && RelicEscapeRules.distance(it.x,it.y,a.x,a.y)<=2 } }
        // Do not freeze the last remaining rescue opportunity just because the
        // owner is downed. The actor explicitly chose rescue; the real rules
        // still enforce medicine, distance, danger and rescue timeout.
        if (s.phase == RelicPhase.DOWNED &&
            s.coopPlans.any { (id, plan) -> plan.kind == "rescue" &&
                s.allies.any { it.id == id && it.hp > 0 && it.kits > 0 } })
            return false
        return s.hero.hp <= 3 || s.mobs.any { it.hp > 0 && s.visible(it.x, it.y) &&
            RelicEscapeRules.distance(it.x, it.y, s.hero.x, s.hero.y) <= 2 }
    }
}
