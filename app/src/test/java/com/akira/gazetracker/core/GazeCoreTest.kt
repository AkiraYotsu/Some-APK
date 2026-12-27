package com.akira.gazetracker.core

import java.util.Random
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GazeCoreTest {

    private fun share(frames: List<FrameGaze>, side: EyeSide) =
        frames.filter { !it.blink }.let { list -> list.count { it.primary == side }.toDouble() / list.size }

    @Test
    fun primaryEyeFollowsTheSideTheCameraSees() {
        val scene = SyntheticScene()
        for ((headYaw, expected) in listOf(-35.0 to EyeSide.LEFT, 35.0 to EyeSide.RIGHT, -15.0 to EyeSide.LEFT)) {
            val poses = List(60) { i ->
                Pose(headYaw = headYaw, eyeYaw = 6 * sin(i / 9.0), closed = i in 30..33)
            }
            val result = GazeAnalyzer.analyze(scene.observations(poses), scene.cam)
            val got = share(result.frames, expected)
            println("headYaw=$headYaw primary $expected = ${"%.0f".format(got * 100)}%")
            assertTrue("yaw $headYaw harus $expected, hanya $got", got >= 0.95)
        }
    }

    @Test
    fun primaryEyeSwitchesOnceDuringASweep() {
        val scene = SyntheticScene()
        val poses = List(150) { i -> Pose(headYaw = -40.0 + 80.0 * i / 149) }
        val frames = GazeAnalyzer.analyze(scene.observations(poses), scene.cam).frames
        val switches = frames.zipWithNext().count { (a, b) -> a.primary != b.primary }
        println("sapuan -40..40 derajat: $switches kali ganti mata")
        assertEquals(1, switches)
        assertEquals(EyeSide.LEFT, frames.first().primary)
        assertEquals(EyeSide.RIGHT, frames.last().primary)
    }

    @Test
    fun gazeDirectionIsAccurateAcrossHeadPoses() {
        val scene = SyntheticScene()
        val rnd = Random(3)
        fun u(limit: Double) = (rnd.nextDouble() * 2 - 1) * limit
        val segments = List(40) { Pose(u(30.0), u(15.0), u(8.0), u(22.0), u(14.0)) }
        val poses = segments.flatMap { s -> List(21) { s } }
        val frames = GazeAnalyzer.analyze(scene.observations(poses), scene.cam).frames
        val errors = segments.indices.mapNotNull { k ->
            val f = frames[k * 21 + 10]
            f.gaze?.angleDegTo(scene.trueGaze(segments[k]))
        }.sorted()
        val med = errors[errors.size / 2]
        val p90 = errors[errors.size * 9 / 10]
        println("error arah 3D: median ${"%.1f".format(med)} deg, p90 ${"%.1f".format(p90)} deg, n=${errors.size}")
        assertTrue(errors.size >= 36)
        assertTrue("median $med", med < 7.0)
        assertTrue("p90 $p90", p90 < 13.0)
    }

    @Test
    fun oneTapCameraCalibrationReducesError() {
        val scene = SyntheticScene()
        val rnd = Random(5)
        fun u(limit: Double) = (rnd.nextDouble() * 2 - 1) * limit
        val toCamera = scene.eyeFor(Pose(), Vec3(0.0, 0.0, 1.0))
        val segments = listOf(toCamera) + List(30) { Pose(u(25.0), u(12.0), 0.0, u(20.0), u(12.0)) }
        val obs = scene.observations(segments.flatMap { s -> List(21) { s } })
        fun medianError(r: AnalysisResult) = median(segments.indices.drop(1).mapNotNull { k ->
            r.frames[k * 21 + 10].gaze?.angleDegTo(scene.trueGaze(segments[k]))
        })!!
        val auto = GazeAnalyzer.analyze(obs, scene.cam)
        val (yaw, pitch) = GazeAnalyzer.cameraCalibration(auto, obs[10].timeMs)!!
        val tuned = GazeAnalyzer.analyze(obs, scene.cam, Calibration(offsetYaw = yaw, offsetPitch = pitch))
        println("median error: otomatis ${"%.1f".format(medianError(auto))} deg, setelah 1x kalibrasi ${"%.1f".format(medianError(tuned))} deg")
        assertTrue(medianError(tuned) <= medianError(auto) + 0.3)
    }

    @Test
    fun targetReleasesImmediatelyAfterSaccade() {
        val scene = SyntheticScene()
        val eye = Vec3(0.0, 0.0, -45.0)
        val toA = scene.trueGaze(Pose(eyeYaw = 24.0, eyePitch = -12.0))
        val toB = scene.trueGaze(Pose(eyeYaw = -24.0, eyePitch = -12.0))
        val cup = scene.objectAt("cup", eye + toA * 28.0, 11.0)
        val bottle = scene.objectAt("bottle", eye + toB * 28.0, 12.0)
        val camera = scene.eyeFor(Pose(), Vec3(0.0, 0.0, 1.0))
        val poses = List(30) { Pose(eyeYaw = 24.0, eyePitch = -12.0) } +
            List(30) { Pose(eyeYaw = -24.0, eyePitch = -12.0) } + List(30) { camera }
        val obs = scene.observations(poses, listOf(cup, bottle))
        val result = GazeAnalyzer.analyze(obs, scene.cam)
        val scenes = TargetResolver.resolve(obs, result, scene.cam)
        val labels = scenes.targets.map { it?.label }
        println("target per fase: A=${labels.subList(0, 30).groupingBy { it }.eachCount()} " +
            "B=${labels.subList(30, 60).groupingBy { it }.eachCount()} C=${labels.subList(60, 90).groupingBy { it }.eachCount()}")
        println("jarak mata->objek: cup ${scenes.targets[15]?.distanceCm?.toInt()} cm, botol ${scenes.targets[45]?.distanceCm?.toInt()} cm (asli ~28 cm)")
        assertTrue((5 until 29).all { labels[it] == "cup" })
        assertTrue((34 until 59).all { labels[it] == "bottle" })
        assertTrue((64 until 89).all { labels[it] == "kamera" })
    }

    @Test
    fun distanceFromIrisIsWithinTenPercent() {
        for (d in listOf(30.0, 45.0, 70.0)) {
            val scene = SyntheticScene(distanceCm = d)
            val frames = GazeAnalyzer.analyze(scene.observations(List(45) { Pose() }), scene.cam).frames
            val est = median(frames.map { it.distanceCm })!!
            println("jarak asli $d cm -> estimasi ${"%.1f".format(est)} cm")
            assertTrue(abs(est - d) / d < 0.10)
        }
    }

    @Test
    fun gazeStaysPutWhileHeadRotates() {
        val scene = SyntheticScene()
        val world = Vec3(0.15, -0.2, 1.0).normalized()
        val poses = List(120) { i ->
            scene.eyeFor(Pose(headYaw = 18 * sin(i / 15.0), headPitch = 6 * sin(i / 22.0)), world)
        }
        val result = GazeAnalyzer.analyze(scene.observations(poses), scene.cam)
        val errors = result.frames.mapNotNull { it.gaze?.angleDegTo(world) }.sorted()
        val fixed = result.frames.count { it.state == GazeState.FIXATION }.toDouble() / result.frames.size
        println("kepala berputar: error median ${"%.1f".format(errors[errors.size / 2])} deg, " +
            "p90 ${"%.1f".format(errors[errors.size * 9 / 10])}, fiksasi ${"%.0f".format(fixed * 100)}%, " +
            "jendela VOR ${result.vorWindows}, param ${result.eyeParams}")
        assertTrue(errors[errors.size / 2] < 8.0)
        assertTrue(fixed > 0.7)
    }
}
