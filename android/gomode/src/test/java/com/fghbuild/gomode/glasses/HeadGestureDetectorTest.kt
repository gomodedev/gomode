// Tests nods and shakes in readings recorded on a pair and in synthetic ones: glances, drift, debounce.
package com.fghbuild.gomode.glasses

import org.junit.Assert.assertEquals
import org.junit.Test

class HeadGestureDetectorTest {
    // Feeds [readings] of (ms, pitch, heading) and returns the answers.
    private fun answers(readings: List<Triple<Long, Float?, Int?>>): List<HeadAnswer> {
        val detector = HeadGestureDetector {}
        return readings.mapNotNull { (ms, pitch, heading) -> detector.accept(ms, pitch, heading) }
    }

    // [pitch] readings 100 ms apart, without a compass.
    private fun pitches(vararg pitch: Float) =
        pitch.mapIndexed { i, p -> Triple<Long, Float?, Int?>(i * 100L, p, null) }

    // [heading] readings 100 ms apart, the pitch level.
    private fun headings(vararg heading: Int) =
        heading.mapIndexed { i, h -> Triple<Long, Float?, Int?>(i * 100L, 0f, h) }

    // A nod recorded on a pair on 2.3.0.24 with Faceclaw/45: it dips below rest and comes back to it.
    private val recordedNod =
        listOf<Triple<Long, Float?, Int?>>(
            Triple(21L, -1f, 137),
            Triple(42L, 2f, 137),
            Triple(139L, 1f, 137),
            Triple(217L, 2f, 137),
            Triple(319L, 2f, 137),
            Triple(422L, 5f, 137),
            Triple(525L, 5f, 135),
            Triple(545L, -19f, 135),
            Triple(627L, -19f, 135),
            Triple(726L, 2f, 138),
            Triple(825L, 1f, 141),
            Triple(938L, -10f, 140),
            Triple(1020L, -10f, 141),
            Triple(1040L, -1f, 141),
            Triple(1117L, -1f, 142),
            Triple(1140L, 7f, 142),
            Triple(1314L, 3f, 142),
            Triple(1356L, -6f, 142),
            Triple(1485L, 0f, 143),
            Triple(1545L, 5f, 143),
            Triple(1626L, 5f, 142),
            Triple(1628L, 1f, 142),
        )

    // A shake recorded on the same pair: the heading swings 20° to 45°, and the pitch as much.
    private val recordedShake =
        listOf<Triple<Long, Float?, Int?>>(
            Triple(31L, -2f, 145),
            Triple(141L, -2f, 145),
            Triple(241L, -3f, 145),
            Triple(319L, -3f, 147),
            Triple(342L, 22f, 147),
            Triple(424L, 22f, 128),
            Triple(448L, 1f, 128),
            Triple(523L, 1f, 104),
            Triple(558L, -29f, 104),
            Triple(624L, -29f, 120),
            Triple(645L, -3f, 120),
            Triple(726L, -3f, 146),
            Triple(745L, 14f, 146),
            Triple(825L, 14f, 150),
            Triple(825L, 8f, 150),
            Triple(927L, -5f, 133),
            Triple(1041L, -15f, 122),
            Triple(1141L, -15f, 135),
            Triple(1143L, 4f, 135),
            Triple(1220L, 4f, 152),
            Triple(1242L, 13f, 152),
            Triple(1321L, 13f, 149),
            Triple(1345L, 5f, 149),
            Triple(1422L, 5f, 130),
            Triple(1448L, -12f, 130),
            Triple(1525L, -12f, 118),
            Triple(1546L, -17f, 118),
            Triple(1625L, -17f, 129),
            Triple(1647L, -1f, 129),
            Triple(1726L, -1f, 148),
            Triple(1749L, 10f, 148),
            Triple(1831L, 5f, 153),
            Triple(1930L, -8f, 138),
            Triple(2043L, -13f, 126),
            Triple(2142L, -13f, 127),
            Triple(2147L, -9f, 127),
            Triple(2221L, -9f, 136),
            Triple(2244L, -5f, 136),
            Triple(2324L, -5f, 143),
            Triple(2346L, -7f, 143),
            Triple(2424L, -7f, 147),
            Triple(2446L, -5f, 147),
        )

    // A deliberate wider shake on 2.3.0.24 with Faceclaw/45. The distinct readings retain their
    // captured timings, including the return to rest. The first two heading extremes are 690 ms apart.
    private val recordedWideShake =
        listOf<Triple<Long, Float?, Int?>>(
            Triple(0L, -4f, 159),
            Triple(103L, -4f, 158),
            Triple(202L, -3f, 158),
            Triple(300L, -2f, 156),
            Triple(395L, -2f, 152),
            Triple(511L, -1f, 144),
            Triple(598L, -1f, 134),
            Triple(600L, 0f, 134),
            Triple(703L, 0f, 122),
            Triple(708L, -10f, 122),
            Triple(810L, -8f, 117),
            Triple(903L, -6f, 118),
            Triple(998L, -6f, 122),
            Triple(1009L, -9f, 122),
            Triple(1101L, -9f, 134),
            Triple(1103L, -5f, 134),
            Triple(1199L, 3f, 156),
            Triple(1304L, 5f, 179),
            Triple(1401L, 5f, 196),
            Triple(1404L, 6f, 196),
            Triple(1500L, 0f, 204),
            Triple(1603L, -3f, 204),
            Triple(1702L, 0f, 202),
            Triple(1798L, 0f, 197),
            Triple(1814L, 2f, 197),
            Triple(1904L, 0f, 183),
            Triple(2008L, -5f, 166),
            Triple(2099L, -5f, 152),
            Triple(2107L, -4f, 152),
            Triple(2206L, -3f, 141),
            Triple(2302L, -9f, 131),
            Triple(2399L, -9f, 125),
            Triple(2506L, -6f, 126),
            Triple(2609L, -9f, 128),
            Triple(2699L, -9f, 134),
            Triple(2706L, -5f, 134),
            Triple(2805L, -4f, 145),
            Triple(2903L, -2f, 158),
            Triple(3002L, -2f, 170),
            Triple(3105L, -1f, 180),
            Triple(3210L, 3f, 189),
            Triple(3313L, 3f, 193),
            Triple(3317L, -1f, 193),
            Triple(3405L, -1f, 192),
            Triple(3502L, -2f, 187),
            Triple(3599L, -2f, 182),
            Triple(3606L, -1f, 182),
            Triple(3710L, -1f, 175),
            Triple(3804L, -5f, 166),
            Triple(3900L, -5f, 158),
            Triple(3907L, -3f, 158),
            Triple(4004L, -9f, 150),
            Triple(4104L, -9f, 145),
            Triple(4107L, -4f, 145),
            Triple(4207L, -6f, 141),
            Triple(4303L, -6f, 138),
            Triple(4305L, -9f, 138),
            Triple(4402L, -9f, 141),
            Triple(4410L, -5f, 141),
            Triple(4514L, -3f, 147),
            Triple(4604L, -3f, 152),
            Triple(4709L, -3f, 155),
            Triple(4807L, -4f, 157),
            Triple(4903L, -4f, 158),
            Triple(5013L, -5f, 158),
            Triple(6111L, -4f, 158),
        )

    @Test
    fun theRecordedNodIsYes() {
        assertEquals(listOf(HeadAnswer.YES), answers(recordedNod))
    }

    @Test
    fun theRecordedShakeIsNoThoughThePitchSwingsToo() {
        assertEquals(listOf(HeadAnswer.NO), answers(recordedShake))
    }

    @Test
    fun theRecordedWideShakeIsOneNo() {
        assertEquals(listOf(HeadAnswer.NO), answers(recordedWideShake))
    }

    @Test
    fun theRecordedGlanceAsideAndBackIsNoAnswer() {
        // A labeled single glance on 2.3.0.24 with Faceclaw/45. Keep the observed turning point and
        // a sample about every 300 ms along the approach and return.
        val readings =
            listOf(
                Triple(0L, -7f, 139),
                Triple(696L, -7f, 142),
                Triple(996L, -6f, 148),
                Triple(1305L, -5f, 154),
                Triple(1605L, -5f, 174),
                Triple(1809L, -3f, 195),
                Triple(2106L, -7f, 204),
                Triple(2407L, -8f, 209),
                Triple(2603L, -8f, 210),
                Triple(2909L, -8f, 216),
                Triple(3202L, -9f, 225),
                Triple(3405L, -8f, 231),
                Triple(3599L, -6f, 228),
                Triple(3907L, -4f, 217),
                Triple(4102L, -7f, 192),
                Triple(4402L, -7f, 161),
                Triple(4711L, -6f, 144),
                Triple(5002L, -7f, 138),
            )
        assertEquals(emptyList<HeadAnswer>(), answers(readings))
    }

    @Test
    fun theRecordedShakeWithAnEarlyPitchOscillationIsOneNo() {
        // Faceclaw/45 reports large yaw motion before pitch completes a nod-like oscillation.
        val readings =
            listOf(
                Triple(0L, -7f, 136),
                Triple(101L, -8f, 136),
                Triple(203L, -8f, 135),
                Triple(204L, -10f, 135),
                Triple(296L, -10f, 137),
                Triple(297L, -7f, 137),
                Triple(401L, 9f, 137),
                Triple(509L, 9f, 115),
                Triple(509L, -25f, 115),
                Triple(598L, -25f, 106),
                Triple(599L, -27f, 106),
                Triple(698L, -27f, 120),
                Triple(704L, -10f, 120),
                Triple(810L, -10f, 142),
                Triple(811L, 3f, 142),
                Triple(900L, 3f, 157),
                Triple(900L, 6f, 157),
                Triple(996L, 6f, 156),
                Triple(1003L, 5f, 156),
                Triple(1099L, 5f, 142),
                Triple(1099L, -5f, 142),
                Triple(1198L, -5f, 127),
                Triple(1198L, -18f, 127),
                Triple(1296L, -18f, 123),
                Triple(1305L, -13f, 123),
                Triple(1405L, -13f, 125),
                Triple(1405L, -9f, 125),
                Triple(1498L, -9f, 126),
                Triple(1603L, -9f, 127),
                Triple(1700L, -10f, 127),
                Triple(1813L, -11f, 127),
                Triple(1904L, -10f, 127),
            )
        assertEquals(listOf(HeadAnswer.NO), answers(readings))
    }

    @Test
    fun recordedOrdinaryMotionWithASlowPitchOscillationIsNoAnswer() {
        // The wearer confirmed this was ordinary movement on 2.3.0.24 with Faceclaw/45.
        // The two pitch reversals took 897 ms from the first extreme to the second threshold crossing.
        val readings =
            listOf(
                Triple(0L, -11f, 130),
                Triple(106L, -13f, 130),
                Triple(300L, -13f, 129),
                Triple(300L, -15f, 129),
                Triple(397L, -15f, 128),
                Triple(409L, -29f, 128),
                Triple(503L, -29f, 127),
                Triple(503L, -16f, 127),
                Triple(601L, -15f, 127),
                Triple(703L, -16f, 127),
                Triple(803L, -16f, 128),
                Triple(804L, -18f, 128),
                Triple(904L, -18f, 127),
                Triple(904L, -8f, 127),
                Triple(1003L, -15f, 127),
                Triple(1112L, 6f, 127),
                Triple(1200L, -14f, 127),
                Triple(1304L, -16f, 127),
                Triple(1402L, -16f, 128),
                Triple(1404L, -19f, 128),
                Triple(1500L, -19f, 127),
                Triple(1500L, -11f, 127),
                Triple(1604L, -10f, 127),
                Triple(1703L, -10f, 128),
                Triple(1703L, -16f, 128),
                Triple(1814L, -12f, 128),
                Triple(2009L, -5f, 128),
                Triple(2099L, -5f, 129),
                Triple(2109L, -14f, 129),
                Triple(2214L, -11f, 129),
                Triple(2414L, -8f, 129),
                Triple(2506L, -11f, 129),
                Triple(2609L, -12f, 129),
                Triple(2711L, -14f, 129),
                Triple(2806L, -12f, 129),
                Triple(2903L, -13f, 129),
                Triple(3008L, -16f, 129),
                Triple(3106L, -14f, 129),
                Triple(3209L, -14f, 130),
                Triple(3209L, -9f, 130),
                Triple(3301L, -9f, 129),
                Triple(3309L, -13f, 129),
                Triple(3409L, -9f, 129),
                Triple(3510L, -14f, 129),
            )
        assertEquals(emptyList<HeadAnswer>(), answers(readings))
    }

    @Test
    fun theRecordedNodsWithSmallHeadingChangesAreBothYes() {
        // Two separate nods on Faceclaw/45. Include the pitch baseline and the quiet time between them.
        val readings =
            listOf(
                Triple(0L, -13f, 135),
                Triple(92L, -13f, 134),
                Triple(92L, -14f, 134),
                Triple(188L, -14f, 133),
                Triple(188L, -12f, 133),
                Triple(293L, -11f, 133),
                Triple(591L, -12f, 133),
                Triple(787L, -12f, 134),
                Triple(787L, -10f, 134),
                Triple(885L, -10f, 136),
                Triple(900L, -7f, 136),
                Triple(990L, -5f, 136),
                Triple(1095L, -6f, 136),
                Triple(1292L, -7f, 136),
                Triple(1398L, -6f, 136),
                Triple(1500L, -6f, 137),
                Triple(1591L, -6f, 136),
                Triple(1689L, -6f, 137),
                Triple(1694L, -7f, 137),
                Triple(1889L, -6f, 137),
                Triple(1994L, -4f, 137),
                Triple(2103L, -4f, 138),
                Triple(2103L, -1f, 138),
                Triple(2189L, -1f, 140),
                Triple(2190L, -5f, 140),
                Triple(2297L, -16f, 140),
                Triple(2396L, -15f, 140),
                Triple(2490L, -1f, 140),
                Triple(2596L, 6f, 140),
                Triple(2695L, 6f, 141),
                Triple(2695L, 0f, 141),
                Triple(2791L, 0f, 140),
                Triple(2792L, -13f, 140),
                Triple(2887L, -13f, 139),
                Triple(2894L, -11f, 139),
                Triple(3003L, -11f, 137),
                Triple(3003L, -8f, 137),
                Triple(3088L, -8f, 135),
                Triple(3092L, -9f, 135),
                Triple(3294L, -9f, 134),
                Triple(3294L, -11f, 134),
                Triple(3399L, -10f, 134),
                Triple(3495L, -10f, 133),
                Triple(3688L, -10f, 132),
                Triple(3700L, -11f, 132),
                Triple(3796L, -10f, 132),
                Triple(3996L, -11f, 132),
                Triple(4095L, -11f, 133),
                Triple(4096L, -12f, 133),
                Triple(4192L, -12f, 136),
                Triple(4195L, -5f, 136),
                Triple(4291L, -5f, 138),
                Triple(4297L, -2f, 138),
                Triple(4402L, -2f, 139),
                Triple(4402L, -4f, 139),
                Triple(4493L, -4f, 138),
                Triple(4493L, -5f, 138),
                Triple(4596L, -4f, 138),
                Triple(4801L, -3f, 138),
                Triple(4904L, -1f, 138),
                Triple(4995L, -1f, 139),
                Triple(4995L, 7f, 139),
                Triple(5092L, 7f, 140),
                Triple(5093L, 12f, 140),
                Triple(5207L, 3f, 140),
                Triple(5297L, -13f, 140),
                Triple(5397L, -8f, 140),
                Triple(5504L, 5f, 140),
                Triple(5596L, 5f, 141),
            )
        assertEquals(listOf(HeadAnswer.YES, HeadAnswer.YES), answers(readings))
    }

    @Test
    fun aNodWithoutACompassIsYes() {
        assertEquals(listOf(HeadAnswer.YES), answers(pitches(0f, 0f, -15f, 0f, -15f, 0f, 0f)))
    }

    @Test
    fun aShakeAcrossNorthIsNo() {
        assertEquals(listOf(HeadAnswer.NO), answers(headings(0, 0, 340, 20, 340, 0, 0)))
    }

    @Test
    fun aGlanceAsideAndBackIsNoAnswer() {
        assertEquals(emptyList<HeadAnswer>(), answers(headings(90, 90, 130, 130, 130, 90, 90, 90, 90)))
    }

    @Test
    fun lookingAroundSlowlyIsNoAnswer() {
        assertEquals(emptyList<HeadAnswer>(), answers(headings(*IntArray(60) { 90 + it * 2 })))
    }

    @Test
    fun reversalsMoreThanASecondApartAreNoAnswer() {
        assertEquals(
            emptyList<HeadAnswer>(),
            answers(pitches(0f, -15f, -15f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, -15f, 0f)),
        )
    }

    @Test
    fun aStillHeadsJitterIsNoAnswer() {
        assertEquals(emptyList<HeadAnswer>(), answers(pitches(0f, 5f, -5f, 5f, -5f, 5f, -5f, 0f)))
    }

    @Test
    fun aLongNodIsOneYes() {
        assertEquals(listOf(HeadAnswer.YES), answers(pitches(0f, -15f, 0f, -15f, 0f, -15f, 0f, -15f, 0f)))
    }

    @Test
    fun aLongShakeWithPitchSwingsIsOneNo() {
        val turns = IntArray(24) { if (it / 2 % 2 == 0) 90 else 125 }
        val readings =
            headings(*turns).mapIndexed { i, (ms, _, heading) ->
                // Pitch reverses before heading, so it could look like a nod during the shake.
                val nextHeading = turns[minOf(i + 1, turns.lastIndex)]
                val pitch = if (nextHeading == 90) -15f else 15f
                Triple(ms, pitch, heading)
            }
        assertEquals(listOf(HeadAnswer.NO), answers(readings))
    }

    @Test
    fun aShakeDuringTheQuietPeriodIsNotReplayedAtRest() {
        val readings = headings(90, 125, 90, 125, 125, 90, 125, 90) + Triple(1_700L, 0f, 90)
        assertEquals(listOf(HeadAnswer.NO), answers(readings))
    }

    @Test
    fun theLevelReadingIsPitchZero() {
        assertEquals(0f, pitchDegrees(GlassesAcceleration(0f, 0f, 1f)), 0.01f)
        assertEquals(30f, pitchDegrees(GlassesAcceleration(0.5f, 0f, 0.866f)), 0.1f)
    }
}
