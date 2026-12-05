package ua.c1333.monitor.render

import android.graphics.Bitmap
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.util.Log
import ua.c1333.monitor.Tools
import ua.c1333.monitor.ui.Geometry
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Рендер кадра на GPU: LUT (3D-текстура), зебра, false color, фокус-пикинг, ч/б.
 * Всё в одном фрагментном шейдере — на Galaxy S9 это укладывается в ~1 мс на кадр.
 */
class MonitorRenderer(
    private val view: GLSurfaceView,
    private val pool: ConcurrentLinkedQueue<Bitmap>,
) : GLSurfaceView.Renderer {

    private val pending = AtomicReference<Bitmap?>(null)

    @Volatile
    private var lut: CubeLut? = null

    @Volatile
    private var lutDirty = true

    private var prog = 0
    private var texImg = 0
    private var texLut = 0
    private var texW = 0
    private var texH = 0
    private var vw = 1
    private var vh = 1
    private var lutSize = 2f
    private var hasLut = false
    private var domMin = floatArrayOf(0f, 0f, 0f)
    private var domMax = floatArrayOf(1f, 1f, 1f)
    private var phase = 0f
    private val loc = HashMap<String, Int>()

    /** Передаёт новый кадр; возвращает предыдущий, если тот не успел отрисоваться. */
    fun submit(b: Bitmap): Bitmap? {
        val old = pending.getAndSet(b)
        view.requestRender()
        return old
    }

    fun setLut(l: CubeLut?) {
        lut = l
        lutDirty = true
        view.requestRender()
    }

    fun refresh() = view.requestRender()

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        loc.clear()
        prog = buildProgram(VS, FS)
        val t = IntArray(2)
        GLES30.glGenTextures(2, t, 0)
        texImg = t[0]
        texLut = t[1]

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texImg)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, texLut)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        uploadLut(null)

        texW = 0
        texH = 0
        lutDirty = true

        GLES30.glUseProgram(prog)
        GLES30.glUniform1i(u("uImg"), 0)
        GLES30.glUniform1i(u("uLut"), 1)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        vw = width
        vh = height
    }

    override fun onDrawFrame(gl: GL10?) {
        pending.getAndSet(null)?.let { bmp ->
            upload(bmp)
            pool.offer(bmp)
        }
        if (lutDirty) {
            lutDirty = false
            uploadLut(lut)
        }

        GLES30.glViewport(0, 0, vw, vh)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        if (texW == 0) return

        val r = Geometry.fit(vw, vh, texW, texH, Tools.squeeze)
        GLES30.glViewport(r.left, vh - r.bottom, r.width(), r.height())

        GLES30.glUseProgram(prog)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texImg)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, texLut)

        GLES30.glUniform1f(u("uLutSize"), lutSize)
        GLES30.glUniform3f(u("uDomMin"), domMin[0], domMin[1], domMin[2])
        GLES30.glUniform3f(u("uDomMax"), domMax[0], domMax[1], domMax[2])
        GLES30.glUniform1i(u("uLutOn"), if (Tools.lutOn && hasLut) 1 else 0)
        GLES30.glUniform1i(u("uMeasureLut"), if (Tools.measureOnLut) 1 else 0)
        GLES30.glUniform1i(u("uZebra"), if (Tools.zebra) 1 else 0)
        GLES30.glUniform1f(u("uZebraLevel"), Tools.zebraLevel)
        GLES30.glUniform1i(u("uFalse"), if (Tools.falseColor) 1 else 0)
        GLES30.glUniform1i(u("uPeak"), if (Tools.peaking) 1 else 0)
        GLES30.glUniform1f(u("uPeakThresh"), Tools.peakThresh)
        val pc = Tools.PEAK_COLORS[Tools.peakColor.coerceIn(0, Tools.PEAK_COLORS.size - 1)]
        GLES30.glUniform3f(
            u("uPeakColor"),
            ((pc shr 16) and 255) / 255f, ((pc shr 8) and 255) / 255f, (pc and 255) / 255f,
        )
        GLES30.glUniform1i(u("uMono"), if (Tools.mono) 1 else 0)
        GLES30.glUniform2f(u("uTexel"), 1f / texW, 1f / texH)
        phase = (phase + 1.5f) % 16f
        GLES30.glUniform1f(u("uPhase"), phase)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
    }

    private fun upload(bmp: Bitmap) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texImg)
        if (bmp.width != texW || bmp.height != texH) {
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
            texW = bmp.width
            texH = bmp.height
        } else {
            GLUtils.texSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, bmp)
        }
    }

    private fun uploadLut(l: CubeLut?) {
        val src = l ?: CubeLut.identity(2)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, texLut)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 2)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA16F,
            src.size, src.size, src.size, 0,
            GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, src.halfRgba(),
        )
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        lutSize = src.size.toFloat()
        domMin = src.domMin
        domMax = src.domMax
        hasLut = l != null
    }

    private fun u(name: String): Int = loc.getOrPut(name) { GLES30.glGetUniformLocation(prog, name) }

    private fun buildProgram(vs: String, fs: String): Int {
        val v = compile(GLES30.GL_VERTEX_SHADER, vs)
        val f = compile(GLES30.GL_FRAGMENT_SHADER, fs)
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, v)
        GLES30.glAttachShader(p, f)
        GLES30.glLinkProgram(p)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(p)
            Log.e("Monitor", "link: $log")
            throw RuntimeException("Shader link: $log")
        }
        return p
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(s)
            Log.e("Monitor", "compile: $log")
            throw RuntimeException("Shader compile: $log")
        }
        return s
    }

    companion object {
        private const val VS = """#version 300 es
out vec2 vUv;
void main() {
    vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
    vUv = vec2(p.x, 1.0 - p.y);
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}
"""

        private const val FS = """#version 300 es
precision highp float;
precision highp sampler3D;
in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uImg;
uniform sampler3D uLut;
uniform float uLutSize;
uniform vec3 uDomMin;
uniform vec3 uDomMax;
uniform int uLutOn;
uniform int uMeasureLut;
uniform int uZebra;
uniform float uZebraLevel;
uniform int uFalse;
uniform int uPeak;
uniform float uPeakThresh;
uniform vec3 uPeakColor;
uniform int uMono;
uniform vec2 uTexel;
uniform float uPhase;

float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }

vec3 applyLut(vec3 c) {
    vec3 x = clamp((c - uDomMin) / (uDomMax - uDomMin), 0.0, 1.0);
    vec3 uvw = x * ((uLutSize - 1.0) / uLutSize) + 0.5 / uLutSize;
    return texture(uLut, uvw).rgb;
}

vec3 falseColor(float y) {
    float ire = y * 100.0;
    if (ire < 2.5) return vec3(0.45, 0.0, 0.6);
    if (ire < 10.0) return vec3(0.0, 0.2, 1.0);
    if (ire < 20.0) return vec3(0.25, 0.6, 1.0);
    if (ire >= 38.0 && ire < 44.0) return vec3(0.0, 0.8, 0.2);
    if (ire >= 54.0 && ire < 58.0) return vec3(1.0, 0.45, 0.7);
    if (ire >= 93.0 && ire < 99.0) return vec3(1.0, 0.9, 0.0);
    if (ire >= 99.0) return vec3(1.0, 0.0, 0.0);
    return vec3(y * 0.85);
}

float sl(vec2 o) { return luma(texture(uImg, vUv + o * uTexel).rgb); }

void main() {
    vec3 src = texture(uImg, vUv).rgb;
    vec3 col = (uLutOn == 1) ? applyLut(src) : src;
    vec3 m = (uMeasureLut == 1) ? col : src;
    float y = luma(m);

    if (uFalse == 1) {
        col = falseColor(y);
    } else if (uMono == 1) {
        col = vec3(luma(col));
    }

    if (uZebra == 1 && y >= uZebraLevel) {
        float s = mod(gl_FragCoord.x + gl_FragCoord.y + uPhase, 16.0);
        if (s < 6.0) col = vec3(0.05);
        else if (s < 8.0) col = vec3(1.0);
    }

    if (uPeak == 1) {
        float tl = sl(vec2(-1.0, -1.0)); float t = sl(vec2(0.0, -1.0)); float tr = sl(vec2(1.0, -1.0));
        float l = sl(vec2(-1.0, 0.0)); float r = sl(vec2(1.0, 0.0));
        float bl = sl(vec2(-1.0, 1.0)); float b = sl(vec2(0.0, 1.0)); float br = sl(vec2(1.0, 1.0));
        float gx = -tl - 2.0 * l - bl + tr + 2.0 * r + br;
        float gy = -tl - 2.0 * t - tr + bl + 2.0 * b + br;
        float mag = length(vec2(gx, gy));
        if (mag > uPeakThresh) col = mix(col, uPeakColor, clamp((mag - uPeakThresh) * 6.0 + 0.6, 0.0, 1.0));
    }

    fragColor = vec4(col, 1.0);
}
"""
    }
}
