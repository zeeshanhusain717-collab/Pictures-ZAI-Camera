package com.zai.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

// ============================================================
//  सेटिंग्स (सभी मान यहीं से आते हैं)
// ============================================================
object Cfg {
    const val W = 160                     // विश्लेषण की चौड़ाई
    const val H = 120                     // विश्लेषण की ऊँचाई
    const val FOV_H_DEG = 66.0            // बैक कैमरे का अनुमानित हॉरिज़ॉन्टल FOV
    const val ORBIT_RADIUS = 0.35         // कैमरा और object के बीच दूरी (स्केल इकाई, असली cm नहीं)
    const val PATCH = 3                   // 7x7 NCC पैच
    const val NCC_MIN = 0.85              // इससे कम समानता वाला मैच रद्द
    const val MAX_RAY_GAP = 0.02          // दो rays के बीच अधिकतम दूरी
    const val STEP = 4                    // सैंपल ग्रिड का कदम (पिक्सल)
    const val X_MIN = 30                  // लॉक बॉक्स का बायाँ किनारा
    const val X_MAX = 130                 // लॉक बॉक्स का दायाँ किनारा
    const val Y_MIN = 20
    const val Y_MAX = 100
    const val GW = (X_MAX - X_MIN) / STEP + 1
    const val GH = (Y_MAX - Y_MIN) / STEP + 1
    const val MESH_MAX_EDGE = 0.05        // इससे लंबी धार = depth break, त्रिकोण नहीं
    const val MAX_FRAMES = 150            // अधिकतम keyframes
    const val MAX_PAIRS = 40              // अधिकतम फ़्रेम-जोड़े
    const val MAX_VERTS = 80_000
    const val MAX_TRIS = 160_000
    val MIN_KEEP_RAD = Math.toRadians(3.0)  // 3° घूमने पर नया फ़्रेम
    val FALLBACK_STEP_RAD = Math.toRadians(4.0) // सेंसर न होने पर अनुमानित कदम
    val MIN_PAIR_RAD = Math.toRadians(6.0)
    val MAX_PAIR_RAD = Math.toRadians(45.0)
}

// एक keyframe: चमक (मैचिंग के लिए), RGB (रंग के लिए), और फ़ोन की दिशा
class Keyframe(val gray: ByteArray, val rgb: ByteArray, val heading: Double)

// ============================================================
//  YUV -> छोटी, सीधी (upright) इमेज
// ============================================================
object Sampler {
    fun sample(image: ImageProxy): Pair<ByteArray, ByteArray> {
        val w = Cfg.W
        val h = Cfg.H
        val yP = image.planes[0]
        val uP = image.planes[1]
        val vP = image.planes[2]
        val yBuf = yP.buffer
        val uBuf = uP.buffer
        val vBuf = vP.buffer

        val sw = image.width
        val sh = image.height
        val rot = image.imageInfo.rotationDegrees
        val swap = rot == 90 || rot == 270
        val uw = if (swap) sh else sw
        val uh = if (swap) sw else sh

        val gray = ByteArray(w * h)
        val rgb = ByteArray(w * h * 3)

        for (ty in 0 until h) {
            val v = ty * uh / h
            for (tx in 0 until w) {
                val u = tx * uw / w
                val sx: Int
                val sy: Int
                when (rot) {
                    90 -> { sx = v; sy = sh - 1 - u }
                    180 -> { sx = sw - 1 - u; sy = sh - 1 - v }
                    270 -> { sx = sw - 1 - v; sy = u }
                    else -> { sx = u; sy = v }
                }

                val yv = pixel(yBuf, sy * yP.rowStride + sx, 0)
                val ci = (sy shr 1) * uP.rowStride + (sx shr 1) * uP.pixelStride
                val cj = (sy shr 1) * vP.rowStride + (sx shr 1) * vP.pixelStride
                val cb = pixel(uBuf, ci, 128) - 128
                val cr = pixel(vBuf, cj, 128) - 128

                // BT.601 full-range, पूर्णांक गणित
                val r = (yv + ((1436 * cr) shr 10)).coerceIn(0, 255)
                val g = (yv - ((352 * cb + 731 * cr) shr 10)).coerceIn(0, 255)
                val b = (yv + ((1814 * cb) shr 10)).coerceIn(0, 255)

                val idx = ty * w + tx
                gray[idx] = yv.toByte()
                rgb[idx * 3] = r.toByte()
                rgb[idx * 3 + 1] = g.toByte()
                rgb[idx * 3 + 2] = b.toByte()
            }
        }
        return Pair(gray, rgb)
    }

    private fun pixel(buf: ByteBuffer, idx: Int, def: Int): Int =
        if (idx >= 0 && idx < buf.limit()) buf.get(idx).toInt() and 0xFF else def
}

// ============================================================
//  Keyframe जमा करने वाला (दिशा के आधार पर)
// ============================================================
class FrameCollector {
    private val frames = ArrayList<Keyframe>()
    private var counter = 0
    private var lastHeading = 0.0
    private var swept = 0.0

    fun reset() {
        synchronized(frames) {
            frames.clear()
            counter = 0
            lastHeading = 0.0
            swept = 0.0
        }
    }

    fun size(): Int = synchronized(frames) { frames.size }

    fun sweptDeg(): Double = synchronized(frames) { swept }

    fun offer(image: ImageProxy, headingRad: Double?) {
        synchronized(frames) {
            if (frames.size >= Cfg.MAX_FRAMES) return
            counter++

            val heading: Double
            if (headingRad != null) {
                if (frames.isNotEmpty() &&
                    abs(Geo.wrapAngle(headingRad - lastHeading)) < Cfg.MIN_KEEP_RAD
                ) return
                heading = headingRad
            } else {
                // सेंसर उपलब्ध नहीं: हर चौथे फ़्रेम पर अनुमानित कदम
                if (counter % 4 != 1) return
                heading = frames.size * Cfg.FALLBACK_STEP_RAD
            }

            if (frames.isNotEmpty()) {
                swept += abs(Math.toDegrees(Geo.wrapAngle(heading - lastHeading)))
            }
            lastHeading = heading
            val (gray, rgb) = Sampler.sample(image)
            frames.add(Keyframe(gray, rgb, heading))
        }
    }

    fun drain(): List<Keyframe> {
        synchronized(frames) {
            val copy = frames.toList()
            frames.clear()
            return copy
        }
    }
}

// ============================================================
//  ज्यामिति: कैमरा पोज़, Fundamental Matrix, मैचिंग, ट्रायंगुलेशन
// ============================================================
object Geo {
    private val FOCAL = (Cfg.W / 2.0) / tan(Math.toRadians(Cfg.FOV_H_DEG) / 2.0)
    private val CX = Cfg.W / 2.0
    private val CY = Cfg.H / 2.0
    private val KINV: Array<DoubleArray> = arrayOf(
        doubleArrayOf(1.0 / FOCAL, 0.0, -CX / FOCAL),
        doubleArrayOf(0.0, 1.0 / FOCAL, -CY / FOCAL),
        doubleArrayOf(0.0, 0.0, 1.0)
    )
    private val NB = arrayOf(
        intArrayOf(-1, 0), intArrayOf(1, 0), intArrayOf(0, -1), intArrayOf(0, 1)
    )

    // ---------- वेक्टर और मैट्रिक्स ----------
    fun add(a: DoubleArray, b: DoubleArray) = doubleArrayOf(a[0] + b[0], a[1] + b[1], a[2] + b[2])
    fun sub(a: DoubleArray, b: DoubleArray) = doubleArrayOf(a[0] - b[0], a[1] - b[1], a[2] - b[2])
    fun scale(a: DoubleArray, s: Double) = doubleArrayOf(a[0] * s, a[1] * s, a[2] * s)
    fun dot(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
    fun cross(a: DoubleArray, b: DoubleArray) = doubleArrayOf(
        a[1] * b[2] - a[2] * b[1],
        a[2] * b[0] - a[0] * b[2],
        a[0] * b[1] - a[1] * b[0]
    )
    fun norm(a: DoubleArray) = sqrt(dot(a, a))
    fun unit(a: DoubleArray) = scale(a, 1.0 / max(norm(a), 1e-12))

    fun mul(a: Array<DoubleArray>, b: Array<DoubleArray>): Array<DoubleArray> =
        Array(3) { i -> DoubleArray(3) { j -> a[i][0] * b[0][j] + a[i][1] * b[1][j] + a[i][2] * b[2][j] } }

    fun tr(a: Array<DoubleArray>): Array<DoubleArray> =
        Array(3) { i -> DoubleArray(3) { j -> a[j][i] } }

    fun mv(a: Array<DoubleArray>, v: DoubleArray) =
        DoubleArray(3) { i -> a[i][0] * v[0] + a[i][1] * v[1] + a[i][2] * v[2] }

    // [t]x: [t]x v = t × v
    fun skew(t: DoubleArray): Array<DoubleArray> = arrayOf(
        doubleArrayOf(0.0, -t[2], t[1]),
        doubleArrayOf(t[2], 0.0, -t[0]),
        doubleArrayOf(-t[1], t[0], 0.0)
    )

    fun wrapAngle(a: Double): Double {
        var x = a
        while (x > PI) x -= 2 * PI
        while (x < -PI) x += 2 * PI
        return x
    }

    // ---------- कैमरा पोज़ ----------
    // World: X = पूर्व, Y = ऊपर, Z = -उत्तर (दाएँ हाथ का सिस्टम)
    // कैमरा हमेशा केंद्र (0,0,0) की ओर देखता है
    class Pose(val c: DoubleArray, val r: DoubleArray, val d: DoubleArray, val f: DoubleArray) {
        val rot: Array<DoubleArray> get() = arrayOf(r, d, f) // world -> camera
    }

    fun poseOf(heading: Double): Pose {
        val f = doubleArrayOf(sin(heading), 0.0, -cos(heading))
        val c = scale(f, -Cfg.ORBIT_RADIUS)
        val down0 = doubleArrayOf(0.0, -1.0, 0.0)
        val d = unit(sub(down0, scale(f, dot(down0, f))))
        val r = cross(d, f)
        return Pose(c, r, d, f)
    }

    // X2 = R X1 + t,  E = [t]x R,  F = K^-T E K^-1,  x2^T F x1 = 0
    fun fundamental(p1: Pose, p2: Pose): Array<DoubleArray> {
        val r = mul(p2.rot, tr(p1.rot))
        val t = mv(p2.rot, sub(p1.c, p2.c))
        val e = mul(skew(t), r)
        return mul(mul(tr(KINV), e), KINV)
    }

    // पिक्सल (u,v) की world में ray दिशा
    fun ray(p: Pose, u: Double, v: Double): DoubleArray {
        val x = (u - CX) / FOCAL
        val y = (v - CY) / FOCAL
        return unit(add(add(scale(p.r, x), scale(p.d, y)), p.f))
    }

    // दो rays का midpoint triangulation -> (3D बिंदु, ray gap)
    fun triangulate(c1: DoubleArray, d1: DoubleArray, c2: DoubleArray, d2: DoubleArray): Pair<DoubleArray, Double>? {
        val w0 = sub(c1, c2)
        val a = dot(d1, d1)
        val b = dot(d1, d2)
        val c = dot(d2, d2)
        val d = dot(d1, w0)
        val e = dot(d2, w0)
        val den = a * c - b * b
        if (abs(den) < 1e-10) return null

        val s = (b * e - c * d) / den
        val t = (a * e - b * d) / den
        if (s <= 0.0 || t <= 0.0) return null   // बिंदु दोनों कैमरों के सामने होना चाहिए

        val p1 = add(c1, scale(d1, s))
        val p2 = add(c2, scale(d2, t))
        val gap = norm(sub(p1, p2))
        if (gap > Cfg.MAX_RAY_GAP) return null
        return Pair(scale(add(p1, p2), 0.5), gap)
    }

    // Z = f·B / (x1 − x2) का ढीला जाँच (rectified सूत्र)
    fun plausibleDepth(p: DoubleArray, pa: Pose, baseline: Double, disparity: Double): Boolean {
        val z = dot(sub(p, pa.c), pa.f)
        if (z <= 0.0) return false
        if (disparity < 1.0 || baseline <= 0.0) return true
        val zRect = FOCAL * baseline / disparity
        return z <= 3.0 * zRect && z >= zRect / 3.0
    }

    // ---------- मैचिंग ----------
    class Hit(val x: Int, val y: Int, val score: Double)

    private fun ncc(a: ByteArray, ax: Int, ay: Int, b: ByteArray, bx: Int, by: Int): Double {
        val hw = Cfg.PATCH
        val w = Cfg.W
        var sa = 0.0
        var sb = 0.0
        var saa = 0.0
        var sbb = 0.0
        var sab = 0.0
        for (dy in -hw..hw) {
            val ra = (ay + dy) * w + ax
            val rb = (by + dy) * w + bx
            for (dx in -hw..hw) {
                val va = (a[ra + dx].toInt() and 0xFF).toDouble()
                val vb = (b[rb + dx].toInt() and 0xFF).toDouble()
                sa += va
                sb += vb
                saa += va * va
                sbb += vb * vb
                sab += va * vb
            }
        }
        val n = ((2 * hw + 1) * (2 * hw + 1)).toDouble()
        val cov = sab - sa * sb / n
        val va2 = saa - sa * sa / n
        val vb2 = sbb - sb * sb / n
        if (va2 < 1e-6 || vb2 < 1e-6) return -1.0   // सपाट पैच
        return cov / sqrt(va2 * vb2)
    }

    // line a·x + b·y + c = 0 पर सबसे अच्छा मैच
    private fun bestOnLine(src: ByteArray, sx: Int, sy: Int, dst: ByteArray, line: DoubleArray): Hit? {
        val a = line[0]
        val b = line[1]
        val c = line[2]
        if (max(abs(a), abs(b)) < 1e-12) return null

        val w = Cfg.W
        val h = Cfg.H
        val hw = Cfg.PATCH
        var best: Hit? = null

        if (abs(b) >= abs(a)) {
            for (x in hw until w - hw) {
                val y = Math.round(-(a * x + c) / b).toInt()
                if (y < hw || y >= h - hw) continue
                val s = ncc(src, sx, sy, dst, x, y)
                val cur = best
                if (cur == null || s > cur.score) best = Hit(x, y, s)
            }
        } else {
            for (y in hw until h - hw) {
                val x = Math.round(-(b * y + c) / a).toInt()
                if (x < hw || x >= w - hw) continue
                val s = ncc(src, sx, sy, dst, x, y)
                val cur = best
                if (cur == null || s > cur.score) best = Hit(x, y, s)
            }
        }
        return best?.takeIf { it.score >= Cfg.NCC_MIN }
    }

    // आगे: epipolar line पर खोज। पीछे: उलटी दिशा में जाँच (left-right check)
    private fun findMatch(
        g1: ByteArray, g2: ByteArray,
        u: Int, v: Int,
        f: Array<DoubleArray>, ft: Array<DoubleArray>
    ): Hit? {
        val hw = Cfg.PATCH
        if (u < hw || v < hw || u >= Cfg.W - hw || v >= Cfg.H - hw) return null
        val l2 = mv(f, doubleArrayOf(u.toDouble(), v.toDouble(), 1.0))
        val fw = bestOnLine(g1, u, v, g2, l2) ?: return null
        val l1 = mv(ft, doubleArrayOf(fw.x.toDouble(), fw.y.toDouble(), 1.0))
        val back = bestOnLine(g2, fw.x, fw.y, g1, l1) ?: return null
        if (abs(back.x - u) > 1 || abs(back.y - v) > 1) return null
        return fw
    }

    // ---------- ग्रिड: हर keyframe के लिए सबसे अच्छा 3D बिंदु प्रति सेल ----------
    class Grid {
        val n = Cfg.GW * Cfg.GH
        val valid = BooleanArray(n)
        var pos = DoubleArray(n * 3)
        val gap = DoubleArray(n) { Double.MAX_VALUE }
        var rgb = ByteArray(n * 3)
    }

    fun matchInto(a: Keyframe, pa: Pose, b: Keyframe, pb: Pose, f: Array<DoubleArray>, g: Grid, stats: IntArray) {
        val ft = tr(f)
        val baseline = norm(sub(pa.c, pb.c))
        for (gy in 0 until Cfg.GH) {
            val v = Cfg.Y_MIN + gy * Cfg.STEP
            for (gx in 0 until Cfg.GW) {
                val u = Cfg.X_MIN + gx * Cfg.STEP
                val hit = findMatch(a.gray, b.gray, u, v, f, ft) ?: continue
                stats[0]++

                val tri = triangulate(
                    pa.c, ray(pa, u.toDouble(), v.toDouble()),
                    pb.c, ray(pb, hit.x.toDouble(), hit.y.toDouble())
                )
                if (tri == null || !plausibleDepth(tri.first, pa, baseline, abs(u - hit.x).toDouble())) {
                    stats[1]++
                    continue
                }

                val idx = gy * Cfg.GW + gx
                if (tri.second < g.gap[idx]) {
                    g.valid[idx] = true
                    g.gap[idx] = tri.second
                    g.pos[idx * 3] = tri.first[0]
                    g.pos[idx * 3 + 1] = tri.first[1]
                    g.pos[idx * 3 + 2] = tri.first[2]
                    val px = (v * Cfg.W + u) * 3
                    g.rgb[idx * 3] = a.rgb[px]
                    g.rgb[idx * 3 + 1] = a.rgb[px + 1]
                    g.rgb[idx * 3 + 2] = a.rgb[px + 2]
                }
            }
        }
    }

    // ---------- सतह: hole filling, smoothing, त्रिकोण ----------
    private fun edgeLen(g: Grid, i: Int, j: Int): Double {
        val dx = g.pos[i * 3] - g.pos[j * 3]
        val dy = g.pos[i * 3 + 1] - g.pos[j * 3 + 1]
        val dz = g.pos[i * 3 + 2] - g.pos[j * 3 + 2]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    private fun okTri(g: Grid, i: Int, j: Int, k: Int): Boolean =
        edgeLen(g, i, j) < Cfg.MESH_MAX_EDGE &&
            edgeLen(g, j, k) < Cfg.MESH_MAX_EDGE &&
            edgeLen(g, i, k) < Cfg.MESH_MAX_EDGE

    // खाली सेल को 3+ पड़ोसियों के औसत से भरता है
    private fun fillHoles(g: Grid) {
        val gw = Cfg.GW
        val gh = Cfg.GH
        val newPos = g.pos.copyOf()
        val newRgb = g.rgb.copyOf()
        val fill = BooleanArray(g.n)

        for (idx in 0 until g.n) {
            if (g.valid[idx]) continue
            val gx = idx % gw
            val gy = idx / gw
            var cnt = 0
            var sx = 0.0
            var sy = 0.0
            var sz = 0.0
            var src = -1
            for (d in NB) {
                val nx = gx + d[0]
                val ny = gy + d[1]
                if (nx < 0 || ny < 0 || nx >= gw || ny >= gh) continue
                val k = ny * gw + nx
                if (!g.valid[k]) continue
                cnt++
                sx += g.pos[k * 3]
                sy += g.pos[k * 3 + 1]
                sz += g.pos[k * 3 + 2]
                if (src < 0) src = k
            }
            if (cnt >= 3) {
                fill[idx] = true
                newPos[idx * 3] = sx / cnt
                newPos[idx * 3 + 1] = sy / cnt
                newPos[idx * 3 + 2] = sz / cnt
                newRgb[idx * 3] = g.rgb[src * 3]
                newRgb[idx * 3 + 1] = g.rgb[src * 3 + 1]
                newRgb[idx * 3 + 2] = g.rgb[src * 3 + 2]
            }
        }
        for (i in 0 until g.n) if (fill[i]) g.valid[i] = true
        g.pos = newPos
        g.rgb = newRgb
    }

    // एक बार Laplacian smoothing
    private fun smooth(g: Grid) {
        val gw = Cfg.GW
        val gh = Cfg.GH
        val newPos = g.pos.copyOf()
        for (idx in 0 until g.n) {
            if (!g.valid[idx]) continue
            val gx = idx % gw
            val gy = idx / gw
            var cnt = 0
            var sx = 0.0
            var sy = 0.0
            var sz = 0.0
            for (d in NB) {
                val nx = gx + d[0]
                val ny = gy + d[1]
                if (nx < 0 || ny < 0 || nx >= gw || ny >= gh) continue
                val k = ny * gw + nx
                if (!g.valid[k]) continue
                cnt++
                sx += g.pos[k * 3]
                sy += g.pos[k * 3 + 1]
                sz += g.pos[k * 3 + 2]
            }
            if (cnt >= 2) {
                newPos[idx * 3] = 0.6 * g.pos[idx * 3] + 0.4 * (sx / cnt)
                newPos[idx * 3 + 1] = 0.6 * g.pos[idx * 3 + 1] + 0.4 * (sy / cnt)
                newPos[idx * 3 + 2] = 0.6 * g.pos[idx * 3 + 2] + 0.4 * (sz / cnt)
            }
        }
        g.pos = newPos
    }

    class MeshBuilder {
        private val pos = FloatArray(Cfg.MAX_VERTS * 3)
        private val col = ByteArray(Cfg.MAX_VERTS * 3)
        private val tri = IntArray(Cfg.MAX_TRIS * 3)
        var vCount = 0
            private set
        var tCount = 0
            private set

        fun addVertex(x: Double, y: Double, z: Double, r: Byte, g: Byte, b: Byte): Int {
            if (vCount >= Cfg.MAX_VERTS) return -1
            val i = vCount
            pos[i * 3] = x.toFloat()
            pos[i * 3 + 1] = y.toFloat()
            pos[i * 3 + 2] = z.toFloat()
            col[i * 3] = r
            col[i * 3 + 1] = g
            col[i * 3 + 2] = b
            vCount++
            return i
        }

        fun addTri(a: Int, b: Int, c: Int) {
            if (a < 0 || b < 0 || c < 0 || tCount >= Cfg.MAX_TRIS) return
            tri[tCount * 3] = a
            tri[tCount * 3 + 1] = b
            tri[tCount * 3 + 2] = c
            tCount++
        }

        fun toData(): MeshData =
            MeshData(pos.copyOf(vCount * 3), col.copyOf(vCount * 3), tri.copyOf(tCount * 3))
    }

    fun emitSurface(g: Grid, mb: MeshBuilder) {
        fillHoles(g)
        smooth(g)

        val idx = IntArray(g.n) { -1 }
        for (k in 0 until g.n) {
            if (!g.valid[k]) continue
            idx[k] = mb.addVertex(
                g.pos[k * 3], g.pos[k * 3 + 1], g.pos[k * 3 + 2],
                g.rgb[k * 3], g.rgb[k * 3 + 1], g.rgb[k * 3 + 2]
            )
        }

        val gw = Cfg.GW
        for (gy in 0 until Cfg.GH - 1) {
            for (gx in 0 until gw - 1) {
                val a = gy * gw + gx
                val b = a + 1
                val c = a + gw
                val d = c + 1
                if (!(g.valid[a] && g.valid[b] && g.valid[c] && g.valid[d])) continue
                if (okTri(g, a, b, d)) mb.addTri(idx[a], idx[b], idx[d])
                if (okTri(g, a, d, c)) mb.addTri(idx[a], idx[d], idx[c])
            }
        }
    }
}

// ============================================================
//  मेश डेटा: .zai3d (ऐप का अपना फ़ॉर्मेट) और .ply (मानक फ़ॉर्मेट)
// ============================================================
class MeshData(val pos: FloatArray, val col: ByteArray, val tri: IntArray) {
    val vCount: Int get() = pos.size / 3
    val tCount: Int get() = tri.size / 3

    fun saveZai3d(file: File) {
        DataOutputStream(BufferedOutputStream(FileOutputStream(file))).use { o ->
            o.write(MAGIC.toByteArray(Charsets.US_ASCII))
            o.writeInt(vCount)
            o.writeInt(tCount)
            for (i in 0 until vCount) {
                o.writeFloat(pos[i * 3])
                o.writeFloat(pos[i * 3 + 1])
                o.writeFloat(pos[i * 3 + 2])
                o.writeByte(col[i * 3].toInt())
                o.writeByte(col[i * 3 + 1].toInt())
                o.writeByte(col[i * 3 + 2].toInt())
            }
            for (k in 0 until tCount * 3) o.writeInt(tri[k])
        }
    }

    // Binary little-endian PLY: कई 3D ऐप और कंप्यूटर पर खुलती है
    fun savePly(file: File) {
        val header = buildString {
            append("ply\n")
            append("format binary_little_endian 1.0\n")
            append("element vertex $vCount\n")
            append("property float x\n")
            append("property float y\n")
            append("property float z\n")
            append("property uchar red\n")
            append("property uchar green\n")
            append("property uchar blue\n")
            append("element face $tCount\n")
            append("property list uchar int vertex_indices\n")
            append("end_header\n")
        }.toByteArray(Charsets.US_ASCII)

        val body = ByteBuffer.allocate(vCount * 15 + tCount * 13).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until vCount) {
            body.putFloat(pos[i * 3])
            body.putFloat(pos[i * 3 + 1])
            body.putFloat(pos[i * 3 + 2])
            body.put(col[i * 3])
            body.put(col[i * 3 + 1])
            body.put(col[i * 3 + 2])
        }
        for (t in 0 until tCount) {
            body.put(3.toByte())
            body.putInt(tri[t * 3])
            body.putInt(tri[t * 3 + 1])
            body.putInt(tri[t * 3 + 2])
        }
        FileOutputStream(file).use { out ->
            out.write(header)
            out.write(body.array())
        }
    }

    companion object {
        const val MAGIC = "ZAI3D_V1"

        fun loadZai3d(file: File): MeshData? {
            if (!file.exists()) return null
            return DataInputStream(BufferedInputStream(FileInputStream(file))).use { inp ->
                val magic = ByteArray(MAGIC.length)
                inp.readFully(magic)
                if (String(magic, Charsets.US_ASCII) != MAGIC) return@use null
                val v = inp.readInt()
                val t = inp.readInt()
                if (v <= 0 || t < 0) return@use null

                val pos = FloatArray(v * 3)
                val col = ByteArray(v * 3)
                for (i in 0 until v) {
                    pos[i * 3] = inp.readFloat()
                    pos[i * 3 + 1] = inp.readFloat()
                    pos[i * 3 + 2] = inp.readFloat()
                    col[i * 3] = inp.readByte()
                    col[i * 3 + 1] = inp.readByte()
                    col[i * 3 + 2] = inp.readByte()
                }
                val tri = IntArray(t * 3)
                for (k in tri.indices) tri[k] = inp.readInt()
                MeshData(pos, col, tri)
            }
        }
    }
}

// ============================================================
//  पूरी पाइपलाइन: keyframes -> जोड़े -> मैच -> सतह -> मेश
// ============================================================
object Reconstructor {

    class Result(val mesh: MeshData, val pairs: Int, val matches: Int, val rejected: Int)

    fun run(frames: List<Keyframe>, onProgress: (Int) -> Unit): Result {
        val mb = Geo.MeshBuilder()
        val poses = frames.map { Geo.poseOf(it.heading) }
        val stats = IntArray(2)
        var pairs = 0

        var i = 0
        while (i < frames.size &&
            pairs < Cfg.MAX_PAIRS &&
            mb.vCount < Cfg.MAX_VERTS - Cfg.GW * Cfg.GH
        ) {
            val partners = partnersOf(frames, i)
            if (partners.isNotEmpty()) {
                val g = Geo.Grid()
                for (j in partners) {
                    pairs++
                    Geo.matchInto(
                        frames[i], poses[i], frames[j], poses[j],
                        Geo.fundamental(poses[i], poses[j]), g, stats
                    )
                }
                Geo.emitSurface(g, mb)
            }
            onProgress(i * 100 / frames.size)
            i += 2
        }
        onProgress(100)
        return Result(mb.toData(), pairs, stats[0], stats[1])
    }

    // फ़्रेम i के लिए अधिकतम 2 साथी फ़्रेम जो सही कोण पर घूमे हों
    private fun partnersOf(frames: List<Keyframe>, i: Int): List<Int> {
        val out = ArrayList<Int>()
        for (k in i + 1 until frames.size) {
            val d = abs(Geo.wrapAngle(frames[k].heading - frames[i].heading))
            if (d >= Cfg.MIN_PAIR_RAD && d <= Cfg.MAX_PAIR_RAD) {
                out.add(k)
                if (out.size == 2) break
            }
        }
        return out
    }
}

// ============================================================
//  OpenGL ES 2.0 व्यूअर: Solid (रोशनी वाले त्रिकोण) और Points मोड
// ============================================================
private const val STRIDE = 10   // हर vertex: pos(3) + color(4) + normal(3)

class ZAI3DGLSurfaceView(context: Context) : GLSurfaceView(context) {

    private val renderer = ZAI3DRenderer()
    private var prevX = 0f
    private var prevY = 0f

    init {
        setEGLContextClientVersion(2)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun showMesh(data: MeshData) {
        queueEvent {
            renderer.setModel(data)
            requestRender()
        }
    }

    fun setSolid(on: Boolean) {
        queueEvent {
            renderer.solid = on
            requestRender()
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                prevX = e.x
                prevY = e.y
            }
            MotionEvent.ACTION_MOVE -> {
                renderer.angleY += (e.x - prevX) * 0.45f
                renderer.angleX += (e.y - prevY) * 0.45f
                prevX = e.x
                prevY = e.y
                requestRender()
            }
        }
        return true
    }
}

class ZAI3DRenderer : GLSurfaceView.Renderer {

    @Volatile var angleX = 15f
    @Volatile var angleY = 30f
    @Volatile var solid = true

    private val proj = FloatArray(16)
    private val view = FloatArray(16)
    private val rx = FloatArray(16)
    private val ry = FloatArray(16)
    private val model = FloatArray(16)
    private val mv = FloatArray(16)
    private val mvp = FloatArray(16)

    private var program = 0
    private var uMvp = -1
    private var uPointSize = -1
    private var uMode = -1

    private var meshBuf: FloatBuffer? = null
    private var meshCount = 0
    private var pointBuf: FloatBuffer? = null
    private var pointCount = 0

    private val vsCode = """
        uniform mat4 uMVP;
        uniform float uPointSize;
        attribute vec3 aPos;
        attribute vec4 aCol;
        attribute vec3 aNor;
        varying vec4 vCol;
        varying vec3 vNor;
        void main() {
            gl_Position = uMVP * vec4(aPos, 1.0);
            gl_PointSize = uPointSize;
            vCol = aCol;
            vNor = aNor;
        }
    """.trimIndent()

    private val fsCode = """
        precision mediump float;
        uniform float uMode;
        varying vec4 vCol;
        varying vec3 vNor;
        void main() {
            if (uMode < 0.5) {
                vec2 p = gl_PointCoord * 2.0 - 1.0;
                float a = exp(-dot(p, p) * 3.0);
                if (a < 0.03) discard;
                gl_FragColor = vec4(vCol.rgb, a * 0.9);
            } else {
                vec3 n = normalize(vNor);
                float l = abs(dot(n, normalize(vec3(0.3, 0.5, 1.0))));
                gl_FragColor = vec4(vCol.rgb * (0.35 + 0.65 * l), 1.0);
            }
        }
    """.trimIndent()

    // मॉडल को केंद्र में लाकर 0.6 त्रिज्या में फ़िट करता है, फिर buffers बनाता है
    fun setModel(d: MeshData) {
        val n = d.vCount
        if (n == 0) return

        val p = d.pos.copyOf()
        var cx = 0.0
        var cy = 0.0
        var cz = 0.0
        for (i in 0 until n) {
            cx += p[i * 3]
            cy += p[i * 3 + 1]
            cz += p[i * 3 + 2]
        }
        cx /= n
        cy /= n
        cz /= n

        var maxR = 1e-6
        for (i in 0 until n) {
            p[i * 3] -= cx.toFloat()
            p[i * 3 + 1] -= cy.toFloat()
            p[i * 3 + 2] -= cz.toFloat()
            val dx = p[i * 3].toDouble()
            val dy = p[i * 3 + 1].toDouble()
            val dz = p[i * 3 + 2].toDouble()
            val r = sqrt(dx * dx + dy * dy + dz * dz)
            if (r > maxR) maxR = r
        }
        val s = (0.6 / maxR).toFloat()
        for (k in p.indices) p[k] *= s

        val pts = FloatArray(n * STRIDE)
        for (i in 0 until n) {
            val o = i * STRIDE
            pts[o] = p[i * 3]
            pts[o + 1] = p[i * 3 + 1]
            pts[o + 2] = p[i * 3 + 2]
            pts[o + 3] = (d.col[i * 3].toInt() and 0xFF) / 255f
            pts[o + 4] = (d.col[i * 3 + 1].toInt() and 0xFF) / 255f
            pts[o + 5] = (d.col[i * 3 + 2].toInt() and 0xFF) / 255f
            pts[o + 6] = 1f
        }
        pointBuf = toBuffer(pts)
        pointCount = n

        val t = d.tCount
        if (t > 0) {
            val arr = FloatArray(t * 3 * STRIDE)
            var o = 0
            for (k in 0 until t) {
                val a = d.tri[k * 3]
                val b = d.tri[k * 3 + 1]
                val c = d.tri[k * 3 + 2]
                val e1x = (p[b * 3] - p[a * 3]).toDouble()
                val e1y = (p[b * 3 + 1] - p[a * 3 + 1]).toDouble()
                val e1z = (p[b * 3 + 2] - p[a * 3 + 2]).toDouble()
                val e2x = (p[c * 3] - p[a * 3]).toDouble()
                val e2y = (p[c * 3 + 1] - p[a * 3 + 1]).toDouble()
                val e2z = (p[c * 3 + 2] - p[a * 3 + 2]).toDouble()
                var nx = e1y * e2z - e1z * e2y
                var ny = e1z * e2x - e1x * e2z
                var nz = e1x * e2y - e1y * e2x
                val len = max(sqrt(nx * nx + ny * ny + nz * nz), 1e-12)
                nx /= len
                ny /= len
                nz /= len

                for (vi in intArrayOf(a, b, c)) {
                    arr[o++] = p[vi * 3]
                    arr[o++] = p[vi * 3 + 1]
                    arr[o++] = p[vi * 3 + 2]
                    arr[o++] = (d.col[vi * 3].toInt() and 0xFF) / 255f
                    arr[o++] = (d.col[vi * 3 + 1].toInt() and 0xFF) / 255f
                    arr[o++] = (d.col[vi * 3 + 2].toInt() and 0xFF) / 255f
                    arr[o++] = 1f
                    arr[o++] = nx.toFloat()
                    arr[o++] = ny.toFloat()
                    arr[o++] = nz.toFloat()
                }
            }
            meshBuf = toBuffer(arr)
            meshCount = t * 3
        } else {
            meshBuf = null
            meshCount = 0
        }
    }

    private fun toBuffer(a: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(a.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply { put(a); position(0) }

    override fun onSurfaceCreated(unused: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0.01f, 0.02f, 0.09f, 1f)
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)

        val vs = compile(GLES20.GL_VERTEX_SHADER, vsCode)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, fsCode)
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)

        uMvp = GLES20.glGetUniformLocation(program, "uMVP")
        uPointSize = GLES20.glGetUniformLocation(program, "uPointSize")
        uMode = GLES20.glGetUniformLocation(program, "uMode")
    }

    override fun onSurfaceChanged(unused: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        val ratio = width.toFloat() / max(height, 1).toFloat()
        Matrix.frustumM(proj, 0, -ratio, ratio, -1f, 1f, 1.5f, 10f)
    }

    override fun onDrawFrame(unused: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)

        val useMesh = solid && meshBuf != null && meshCount > 0
        val buf = (if (useMesh) meshBuf else pointBuf) ?: return
        val count = if (useMesh) meshCount else pointCount
        if (count <= 0) return

        Matrix.setLookAtM(view, 0, 0f, 0f, 2.6f, 0f, 0f, 0f, 0f, 1f, 0f)
        Matrix.setIdentityM(rx, 0)
        Matrix.setIdentityM(ry, 0)
        Matrix.rotateM(rx, 0, angleX, 1f, 0f, 0f)
        Matrix.rotateM(ry, 0, angleY, 0f, 1f, 0f)
        Matrix.multiplyMM(model, 0, ry, 0, rx, 0)
        Matrix.multiplyMM(mv, 0, view, 0, model, 0)
        Matrix.multiplyMM(mvp, 0, proj, 0, mv, 0)

        GLES20.glUseProgram(program)
        GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
        GLES20.glUniform1f(uPointSize, 6f)

        if (useMesh) {
            GLES20.glDisable(GLES20.GL_BLEND)
            GLES20.glDepthMask(true)
            GLES20.glUniform1f(uMode, 1f)
        } else {
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            GLES20.glDepthMask(false)
            GLES20.glUniform1f(uMode, 0f)
        }

        val posH = GLES20.glGetAttribLocation(program, "aPos")
        val colH = GLES20.glGetAttribLocation(program, "aCol")
        val norH = GLES20.glGetAttribLocation(program, "aNor")
        bind(posH, 3, 0, buf)
        bind(colH, 4, 3, buf)
        bind(norH, 3, 7, buf)

        GLES20.glDrawArrays(if (useMesh) GLES20.GL_TRIANGLES else GLES20.GL_POINTS, 0, count)

        if (posH >= 0) GLES20.glDisableVertexAttribArray(posH)
        if (colH >= 0) GLES20.glDisableVertexAttribArray(colH)
        if (norH >= 0) GLES20.glDisableVertexAttribArray(norH)
        GLES20.glDepthMask(true)
    }

    private fun bind(handle: Int, size: Int, offsetFloats: Int, buf: FloatBuffer) {
        if (handle < 0) return
        buf.position(offsetFloats)
        GLES20.glEnableVertexAttribArray(handle)
        GLES20.glVertexAttribPointer(handle, size, GLES20.GL_FLOAT, false, STRIDE * 4, buf)
        buf.position(0)
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        return s
    }
}

// ============================================================
//  मुख्य स्क्रीन: कैमरा, लॉक, स्कैन, प्रोग्रेस, सफलता, व्यूअर
// ============================================================
class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_CAMERA = 101
    }

    private lateinit var cameraPanel: LinearLayout
    private lateinit var viewerPanel: LinearLayout
    private lateinit var previewView: PreviewView
    private lateinit var lockBox: View
    private lateinit var statusTv: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var scanBtn: Button
    private lateinit var viewerBtn: Button
    private lateinit var viewerInfoTv: TextView
    private lateinit var modeBtn: Button
    private lateinit var glView: ZAI3DGLSurfaceView
    private lateinit var sensorManager: SensorManager

    private val analysisExec: ExecutorService = Executors.newSingleThreadExecutor()
    private val processingExec: ExecutorService = Executors.newSingleThreadExecutor()
    private val collector = FrameCollector()
    private val rotMatrix = FloatArray(9)

    @Volatile private var locked = false
    @Volatile private var scanning = false
    @Volatile private var headingRad: Double? = null
    private var solidMode = true

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
            // पीछे वाले कैमरे की view दिशा (device का -Z) का पूर्व और उत्तर घटक
            val east = -rotMatrix[2].toDouble()
            val north = -rotMatrix[5].toDouble()
            headingRad = atan2(east, north)
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    // स्कैन के दौरान कोण और फ़्रेम संख्या हर 300ms पर दिखाता है
    private val ticker = object : Runnable {
        override fun run() {
            if (!scanning) return
            val deg = collector.sweptDeg()
            setStatus("🔴 स्कैन जारी: ${"%.0f".format(deg)}° | फ़्रेम ${collector.size()}", "#F87171")
            statusTv.postDelayed(this, 300)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#0F172A")) }

        // ---------- कैमरा स्क्रीन ----------
        cameraPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val titleTv = TextView(this).apply {
            text = "🤖 ZAI 3D Camera"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 40, 0, 10)
        }

        statusTv = TextView(this).apply {
            text = "लॉक करने के लिए preview को देर तक दबाएँ"
            textSize = 14f
            setTextColor(Color.parseColor("#38BDF8"))
            gravity = Gravity.CENTER
            setPadding(16, 0, 16, 10)
        }

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(-1, 16).apply { setMargins(40, 0, 40, 8) }
        }

        val frame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }

        previewView = PreviewView(this).apply {
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            setOnLongClickListener { toggleLock(); true }
        }

        lockBox = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(420, 420, Gravity.CENTER)
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(6, Color.parseColor("#38BDF8"))
                cornerRadius = 20f
            }
        }

        frame.addView(previewView)
        frame.addView(lockBox)

        scanBtn = Button(this).apply {
            text = "🔴 360° 3D स्कैन शुरू करें"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setBackgroundColor(Color.parseColor("#10B981"))
            setTextColor(Color.WHITE)
            setOnClickListener { toggleScan() }
            layoutParams = LinearLayout.LayoutParams(-1, 130).apply { setMargins(40, 16, 40, 12) }
        }

        viewerBtn = Button(this).apply {
            text = "🧊 3D व्यूअर खोलें"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setBackgroundColor(Color.parseColor("#3B82F6"))
            setTextColor(Color.WHITE)
            setOnClickListener { openViewer() }
            layoutParams = LinearLayout.LayoutParams(-1, 130).apply { setMargins(40, 0, 40, 40) }
        }

        cameraPanel.addView(titleTv)
        cameraPanel.addView(statusTv)
        cameraPanel.addView(progressBar)
        cameraPanel.addView(frame)
        cameraPanel.addView(scanBtn)
        cameraPanel.addView(viewerBtn)

        // ---------- व्यूअर स्क्रीन ----------
        viewerPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#020617"))
            visibility = View.GONE
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16, 40, 16, 16)
            setBackgroundColor(Color.parseColor("#1E293B"))
        }

        val backBtn = Button(this).apply {
            text = "⬅ कैमरा"
            setOnClickListener { closeViewer() }
        }

        modeBtn = Button(this).apply {
            text = "🔷 Solid"
            setOnClickListener { toggleMode() }
        }

        viewerInfoTv = TextView(this).apply {
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(16, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }

        header.addView(backBtn)
        header.addView(modeBtn)
        header.addView(viewerInfoTv)

        glView = ZAI3DGLSurfaceView(this)

        viewerPanel.addView(header)
        viewerPanel.addView(glView, LinearLayout.LayoutParams(-1, 0, 1f))

        root.addView(cameraPanel)
        root.addView(viewerPanel)
        setContentView(root)

        if (hasCameraPermission()) {
            startCamera()
        } else {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)?.let {
            sensorManager.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_GAME)
        }
        if (viewerPanel.visibility == View.VISIBLE) glView.onResume()
    }

    override fun onPause() {
        super.onPause()
        if (::sensorManager.isInitialized) sensorManager.unregisterListener(sensorListener)
        glView.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        analysisExec.shutdown()
        processingExec.shutdown()
    }

    // ---------- अनुमति और कैमरा ----------

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA &&
            grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            Toast.makeText(this, "कैमरा की अनुमति ज़रूरी है", Toast.LENGTH_LONG).show()
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()

            analysis.setAnalyzer(analysisExec) { image ->
                try {
                    if (scanning && locked) collector.offer(image, headingRad)
                } catch (e: Exception) {
                    e.printStackTrace()
                } finally {
                    image.close()
                }
            }

            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (e: Exception) {
                setStatus("कैमरा शुरू नहीं हो सका: ${e.message}", "#F87171")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    // ---------- लॉक ----------

    private fun toggleLock() {
        if (scanning) {
            Toast.makeText(this, "स्कैन के दौरान लॉक नहीं बदल सकते", Toast.LENGTH_SHORT).show()
            return
        }
        locked = !locked
        val stroke = if (locked) "#10B981" else "#38BDF8"
        (lockBox.background as GradientDrawable).setStroke(8, Color.parseColor(stroke))
        if (locked) {
            setStatus("🔒 Object लॉक है। अब 360° स्कैन शुरू करें", "#34D399")
        } else {
            setStatus("अनलॉक। लॉक करने के लिए देर तक दबाएँ", "#38BDF8")
        }
    }

    // ---------- स्कैन ----------

    private fun toggleScan() {
        if (!scanning) startScan() else stopScan()
    }

    private fun startScan() {
        if (!locked) {
            Toast.makeText(this, "पहले object को लॉक करें", Toast.LENGTH_SHORT).show()
            return
        }
        collector.reset()
        scanning = true
        progressBar.progress = 0
        scanBtn.text = "⏹ रोकें और 3D मॉडल बनाएँ"
        scanBtn.setBackgroundColor(Color.parseColor("#EF4444"))
        statusTv.post(ticker)
    }

    private fun stopScan() {
        scanning = false
        statusTv.removeCallbacks(ticker)
        val frames = collector.drain()

        scanBtn.isEnabled = false
        scanBtn.text = "🤖 मॉडल बन रहा है..."
        scanBtn.setBackgroundColor(Color.parseColor("#F59E0B"))

        processingExec.execute {
            try {
                if (frames.size < 4) {
                    runOnUiThread {
                        setStatus("सिर्फ ${frames.size} फ़्रेम मिले। धीरे और ज़्यादा घुमाएँ।", "#F87171")
                        resetScanUi()
                    }
                    return@execute
                }

                runOnUiThread { setStatus("ZAI गणित: ${frames.size} फ़्रेम पर मैचिंग शुरू...", "#F59E0B") }

                val res = Reconstructor.run(frames) { p ->
                    runOnUiThread {
                        progressBar.progress = p
                        setStatus("ZAI गणित चल रहा है: $p%", "#F59E0B")
                    }
                }

                if (res.mesh.vCount == 0) {
                    runOnUiThread {
                        setStatus(
                            "भरोसेमंद पॉइंट नहीं मिले। Texture वाली वस्तु, अच्छी रोशनी और धीमा घुमाव रखें।",
                            "#F87171"
                        )
                        resetScanUi()
                    }
                    return@execute
                }

                val ts = System.currentTimeMillis()
                val dir = scanDir()
                val zFile = File(dir, "scan_$ts.zai3d")
                val plyFile = File(dir, "scan_$ts.ply")
                res.mesh.saveZai3d(zFile)
                res.mesh.savePly(plyFile)

                runOnUiThread {
                    progressBar.progress = 100
                    setStatus("✅ सफल: ${res.mesh.vCount} पॉइंट, ${res.mesh.tCount} त्रिकोण", "#34D399")
                    resetScanUi()
                    AlertDialog.Builder(this)
                        .setTitle("सफल")
                        .setMessage(
                            "3D मॉडल सेव हो गया।\n\n" +
                                "पॉइंट: ${res.mesh.vCount}\n" +
                                "त्रिकोण: ${res.mesh.tCount}\n" +
                                "फ़्रेम-जोड़े: ${res.pairs}, मैच: ${res.matches}, रद्द: ${res.rejected}\n\n" +
                                "PLY फ़ाइल: ${plyFile.absolutePath}"
                        )
                        .setPositiveButton("ओके") { d, _ -> d.dismiss() }
                        .show()
                }
            } catch (e: Exception) {
                e.printStackTrace()
                runOnUiThread {
                    setStatus("प्रोसेसिंग विफल: ${e.message}", "#F87171")
                    resetScanUi()
                }
            }
        }
    }

    private fun resetScanUi() {
        scanBtn.isEnabled = true
        scanBtn.text = "🔴 360° 3D स्कैन शुरू करें"
        scanBtn.setBackgroundColor(Color.parseColor("#10B981"))
    }

    // ---------- व्यूअर ----------

    private fun openViewer() {
        val file = latestScanFile()
        val data = file?.let { MeshData.loadZai3d(it) }
        if (file == null || data == null) {
            Toast.makeText(this, "पहले कोई 3D स्कैन बनाएँ", Toast.LENGTH_LONG).show()
            return
        }
        glView.showMesh(data)
        viewerInfoTv.text = "🧊 ${data.vCount} पॉइंट, ${data.tCount} त्रिकोण"
        cameraPanel.visibility = View.GONE
        viewerPanel.visibility = View.VISIBLE
        glView.onResume()
    }

    private fun closeViewer() {
        glView.onPause()
        viewerPanel.visibility = View.GONE
        cameraPanel.visibility = View.VISIBLE
    }

    private fun toggleMode() {
        solidMode = !solidMode
        modeBtn.text = if (solidMode) "🔷 Solid" else "✨ Points"
        glView.setSolid(solidMode)
    }

    private fun scanDir(): File =
        File(getExternalFilesDir(null) ?: filesDir, "ZAI_3D").apply { mkdirs() }

    private fun latestScanFile(): File? =
        scanDir().listFiles { f -> f.name.endsWith(".zai3d") }?.maxByOrNull { it.lastModified() }

    private fun setStatus(msg: String, colorHex: String) {
        statusTv.text = msg
        statusTv.setTextColor(Color.parseColor(colorHex))
    }
}
