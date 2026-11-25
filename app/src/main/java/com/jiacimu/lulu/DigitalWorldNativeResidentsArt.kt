package com.jiacimu.lulu

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import com.jiacimu.lulu.data.DigitalWorldResident
import com.jiacimu.lulu.games.WorldVector
import com.jiacimu.lulu.games.SkyfallLedger
import com.jiacimu.lulu.games.drawWorldPixelPerson

internal data class DigitalNativeResidentPose(val resident: DigitalWorldResident, val position: WorldVector,
    val moving: Boolean, val facingX: Float, val appearance: SkyfallLedger.WorldAppearance = SkyfallLedger.WorldAppearance())

internal fun DrawScope.drawNativeWorldResidents(poses: List<DigitalNativeResidentPose>, lightPhase: Float) {
    poses.sortedBy { it.position.y }.forEach { pose ->
        val seed = pose.resident.id.hashCode() and Int.MAX_VALUE
        val color = listOf(Color(0xFF91B3A1), Color(0xFFBF8DA0), Color(0xFF8EA6C6), Color(0xFFCBA37F), Color(0xFF87A17C))[seed % 5]
        val x = pose.position.x; val y = pose.position.y
        drawOval(Color(0xFF48382F).copy(alpha = .18f), Offset(x-25f,y-6f), Size(50f,11f))
        withTransform({ translate(x,y); scale(if(pose.facingX < 0) -2.55f else 2.55f,2.55f,pivot=Offset.Zero) }) {
            drawWorldPixelPerson(pose.resident.id, color, pose.appearance, if(pose.moving) (lightPhase-.5f)*2f else 0f, ResidentPose.STAND)
        }
    }
}
