package com.sb.phototool.media

import com.sb.phototool.model.BrushPoint
import com.sb.phototool.model.JobCodec
import com.sb.phototool.model.StretchEffect
import com.sb.phototool.model.StretchJob
import com.sb.phototool.model.StretchPoint
import com.sb.phototool.model.StretchStyle
import org.junit.Assert.*
import org.junit.Test

class StretchTest {
    private val center = StretchPoint(.5f, .5f)

    @Test fun editedMaskAndCurveSurviveTheJobStore() {
        val alpha = ByteArray(320 * 320) { (it % 256).toByte() }
        val job = StretchJob("stretch-1", "content://photo/1", SubjectMask(alpha).encoded,
            StretchEffect(listOf(StretchPoint(-.2f, .35f), StretchPoint(.45f, -.2f)), true, true, StretchStyle.MELT, .7f, .35f, .65f))
        val restored = JobCodec.decode(JobCodec.encode(job)) as StretchJob
        assertEquals(job, restored)
        assertArrayEquals(alpha, SubjectMask.decode(restored.mask).alpha)
    }

    @Test fun brushIsCircularOnThePhotoAndInterpolatesBetweenTouchEvents() {
        val empty = SubjectMask.empty()
        val from = BrushPoint(.5f, .5f)
        val to = BrushPoint(1f, .5f)
        val mask = empty.stroke(from, to, .1f, 2f, true)
        assertFalse(empty.hasSubject)
        assertTrue(mask.hasSubject)
        fun selected(x: Int, y: Int) = mask.alpha[y * 320 + x] < 0
        assertTrue((160 until 320).all { selected(it, 160) })
        assertTrue(selected(160, 188))
        assertFalse(selected(140, 160))
        assertFalse(mask.stroke(from, to, .1f, 2f, false).hasSubject)
    }

    @Test fun tapAtCornerIsClippedAndInvalidPathsAreRejected() {
        val corner = StretchPoint(0f, 0f)
        val point = BrushPoint(0f, 0f)
        val mask = SubjectMask.empty().stroke(point, point, .05f, .5f, true)
        assertTrue(mask.alpha.first() < 0)
        assertEquals(0, mask.alpha.last().toInt())
        assertFalse(StretchEffect(listOf(corner)).hasTrail)
        assertTrue(StretchEffect(listOf(center, corner), curved = true).hasTrail)
        assertThrows(IllegalArgumentException::class.java) { StretchEffect(emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { StretchEffect(List(193) { center }) }
        assertThrows(IllegalArgumentException::class.java) { StretchEffect(listOf(StretchPoint(Float.NaN, 0f))) }
        assertThrows(IllegalArgumentException::class.java) { SubjectMask.decode("invalid!") }
    }
}
