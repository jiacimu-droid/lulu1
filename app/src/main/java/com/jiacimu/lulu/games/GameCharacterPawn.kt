package com.jiacimu.lulu.games

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import com.jiacimu.lulu.ResidentPose

/** A coherent scene body; the profile portrait remains in chat rather than replacing the head. */
@Composable
internal fun GameCharacterPawn(
    avatarUri: String?, fallback: String, moving: Boolean, facingX: Float,
    modifier: Modifier = Modifier, coat: Color = Color(0xFF4A625A), player: Boolean = false,
    pose: ResidentPose = ResidentPose.STAND, appearance: SkyfallLedger.WorldAppearance = SkyfallLedger.WorldAppearance(),
    identity: String = fallback + (avatarUri ?: ""),
    direction: WorldFacing = WorldFacing.FRONT,
) {
    val motion = rememberInfiniteTransition(label = "pixel-person")
    val walk = motion.animateFloat(-1f, 1f, infiniteRepeatable(tween(if (moving) 220 else 1000), RepeatMode.Reverse), label = "step").value
    Canvas(modifier.size(width = if (pose == ResidentPose.LIE) 95.dp else 62.dp, height = 92.dp)) {
        val unit = minOf(size.width / 40f, size.height / 76f)
        val foot = Offset(size.width * .5f, size.height * if (pose == ResidentPose.SIT) .78f else if (pose == ResidentPose.LIE) .66f else .91f)
        drawOval(Color(0xFF42352D).copy(alpha = .18f), Offset(foot.x - unit * 11f, foot.y - unit * 2f), androidx.compose.ui.geometry.Size(unit * 22f, unit * 4f))
        withTransform({
            translate(foot.x, foot.y)
            scale(if (direction == WorldFacing.LEFT || (direction == WorldFacing.FRONT && facingX < -.08f)) -unit else unit, unit, pivot = Offset.Zero)
            if (pose == ResidentPose.LIE) rotate(-90f, pivot = Offset(0f, -27f))
        }) {
            val sip = appearance.held.isNotBlank() && walk > .05f
            drawWorldPixelPerson(identity, coat, appearance, if (moving && pose == ResidentPose.STAND) walk else 0f, pose, player, sip, direction)
        }
    }
}
