package com.thinker91130.camport;

import android.opengl.GLES20;
import android.opengl.GLSurfaceView;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** YUY2 直接走 GL：Y / UV 两张纹理，着色器里转 RGB，不占解码器。 */
public final class YuvRenderer implements GLSurfaceView.Renderer {

    private static final String VERTEX_SHADER =
            "attribute vec2 aPos;\n"
                    + "varying vec2 vTex;\n"
                    + "uniform vec2 uScale;\n"
                    + "uniform mat2 uRot;\n"
                    + "uniform vec2 uFlip;\n"
                    + "uniform float uAspect;\n"
                    + "void main() {\n"
                    + "  vec2 t = aPos * 0.5 + 0.5;\n"
                    + "  vTex = vec2(uFlip.x < 0.0 ? 1.0 - t.x : t.x, uFlip.y < 0.0 ? 1.0 - t.y : t.y);\n"
                    + "  vec2 p = aPos * uScale;\n"
                    + "  p.x *= uAspect;\n"          /* 换到像素等比的坐标系 */
                    + "  p = uRot * p;\n"
                    + "  p.x /= uAspect;\n"
                    + "  gl_Position = vec4(p, 0.0, 1.0);\n"
                    + "}\n";

    private static final String FRAGMENT_SHADER =
            "precision mediump float;\n"
                    + "varying vec2 vTex;\n"
                    + "uniform sampler2D uY;\n"
                    + "uniform sampler2D uUV;\n"
                    + "void main() {\n"
                    + "  float y = texture2D(uY, vTex).r;\n"
                    + "  vec2 uv = texture2D(uUV, vTex).ra - vec2(0.5);\n"
                    + "  float r = y + 1.402 * uv.y;\n"
                    + "  float g = y - 0.344136 * uv.x - 0.714136 * uv.y;\n"
                    + "  float b = y + 1.772 * uv.x;\n"
                    + "  gl_FragColor = vec4(r, g, b, 1.0);\n"
                    + "}\n";

    private final Object lock = new Object();
    private final ByteBuffer[] yPlanes = new ByteBuffer[3];
    private final ByteBuffer[] uvPlanes = new ByteBuffer[3];
    private int writeSlot;
    private int readSlot;
    /** 最近一次真正画出来的槽位：没有新帧时也拿它重画，旋转不会闪黑 */
    private int lastSlot = -1;
    private int lastW;
    private int lastH;
    private byte[] yArray;
    private byte[] uvArray;
    private boolean dirty;
    private int width;
    private int height;

    private volatile int rotation;
    private volatile boolean mirrorH;
    private volatile boolean mirrorV;

    private int program;
    private int aPos;
    private int uScale;
    private int uRot;
    private int uFlip;
    private int uAspect;
    private int uY;
    private int uUV;
    private int texY;
    private int texUV;
    private int texW;
    private int texH;
    private FloatBuffer quad;

    private int viewWidth = 1;
    private int viewHeight = 1;

    public void setRotation(int degrees) {
        rotation = ((degrees % 360) + 360) % 360;
    }

    public void setMirror(boolean horizontal, boolean vertical) {
        mirrorH = horizontal;
        mirrorV = vertical;
    }

    public void setMirror(boolean value) {
        mirrorH = value;
    }

    public void pushFrame(byte[] src, int length, int w, int h) {
        if (src == null || w <= 0 || h <= 0) {
            return;
        }
        int ySize = w * h;
        // 4:2:2：每两个像素共用一组 U/V，纵向不压缩，所以 UV 平面是 (w/2) × h，共 ySize 字节
        int uvSize = ySize;
        if (length < ySize * 2) {
            /* 上报尺寸和实际数据对不上，整帧丢弃，绝不写出界 */
            Diag.sizeBad++;
            return;
        }
        synchronized (lock) {
            if (yPlanes[0] == null || width != w || height != h) {
                width = w;
                height = h;
                for (int i = 0; i < 3; i++) {
                    yPlanes[i] = ByteBuffer.allocateDirect(ySize).order(ByteOrder.nativeOrder());
                    uvPlanes[i] = ByteBuffer.allocateDirect(uvSize).order(ByteOrder.nativeOrder());
                }
                yArray = new byte[ySize];
                uvArray = new byte[uvSize];
            }
            ByteBuffer yPlane = yPlanes[writeSlot];
            ByteBuffer uvPlane = uvPlanes[writeSlot];
            yPlane.clear();
            uvPlane.clear();
            int pairs = Math.min(ySize / 2, length / 4);
            int p = 0;
            int yp = 0;
            int up = 0;
            for (int i = 0; i < pairs && p + 3 < length
                    && yp + 1 < yArray.length && up + 1 < uvArray.length; i++, p += 4) {
                yArray[yp++] = src[p];
                uvArray[up++] = src[p + 1];
                yArray[yp++] = src[p + 2];
                uvArray[up++] = src[p + 3];
            }
            yPlane.put(yArray, 0, ySize);
            uvPlane.put(uvArray, 0, uvSize);
            yPlane.position(0);
            uvPlane.position(0);
            readSlot = writeSlot;
            writeSlot = (writeSlot + 1) % 3;
            dirty = true;
        }
    }

    public void release() {
        if (program != 0) {
            GLES20.glDeleteProgram(program);
            program = 0;
        }
    }

    @Override
    public void onSurfaceCreated(javax.microedition.khronos.opengles.GL10 gl,
                                 javax.microedition.khronos.egl.EGLConfig config) {
        /* EGL context may be recreated; new texture IDs need fresh storage. */
        texW = 0;
        texH = 0;
        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER);
        aPos = GLES20.glGetAttribLocation(program, "aPos");
        uScale = GLES20.glGetUniformLocation(program, "uScale");
        uRot = GLES20.glGetUniformLocation(program, "uRot");
        uFlip = GLES20.glGetUniformLocation(program, "uFlip");
        uAspect = GLES20.glGetUniformLocation(program, "uAspect");
        uY = GLES20.glGetUniformLocation(program, "uY");
        uUV = GLES20.glGetUniformLocation(program, "uUV");

        int[] textures = new int[2];
        GLES20.glGenTextures(2, textures, 0);
        texY = textures[0];
        texUV = textures[1];
        for (int tex : textures) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        }

        float[] vertices = {-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f};
        quad = ByteBuffer.allocateDirect(vertices.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(vertices).position(0);

        GLES20.glClearColor(0f, 0f, 0f, 1f);
    }

    @Override
    public void onSurfaceChanged(javax.microedition.khronos.opengles.GL10 gl, int w, int h) {
        viewWidth = Math.max(1, w);
        viewHeight = Math.max(1, h);
        GLES20.glViewport(0, 0, w, h);
    }

    @Override
    public void onDrawFrame(javax.microedition.khronos.opengles.GL10 gl) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        ByteBuffer y;
        ByteBuffer uv;
        int w;
        int h;
        boolean fresh = false;
        synchronized (lock) {
            if (dirty && yPlanes[0] != null) {
                lastSlot = readSlot;
                lastW = width;
                lastH = height;
                dirty = false;
                fresh = true;
            }
            if (lastSlot < 0) {
                return;
            }
            y = yPlanes[lastSlot];
            uv = uvPlanes[lastSlot];
            w = lastW;
            h = lastH;
        }
        if (y == null || uv == null || w <= 0 || h <= 0) {
            return;
        }

        Diag.frameW = w;
        Diag.frameH = h;
        Diag.viewW = viewWidth;
        Diag.viewH = viewHeight;
        Diag.rotation = rotation;
        Diag.flipH = mirrorH;
        Diag.flipV = mirrorV;
        if (fresh) {
            Diag.frameCount++;
        }

        if (texW != w || texH != h) {
            /* Allocate texture storage only when resolution changes. */
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texY);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, w, h, 0,
                    GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, y);

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texUV);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE_ALPHA, w / 2, h, 0,
                    GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, uv);
            texW = w;
            texH = h;
        } else if (fresh) {
            /* Reuse allocated storage; per-frame TexImage2D reallocations can stall the GPU. */
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texY);
            GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, w, h,
                    GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, y);

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texUV);
            GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, w / 2, h,
                    GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, uv);
        }

        GLES20.glUseProgram(program);

        int rotate = rotation;
        double rad = Math.toRadians(rotate);
        float cosT = (float) Math.cos(rad);
        float sinT = (float) Math.sin(rad);

        /* 旋转后的外接矩形：等比缩放到视图里，任意角度都完整可见 */
        float boxW = Math.abs(w * cosT) + Math.abs(h * sinT);
        float boxH = Math.abs(w * sinT) + Math.abs(h * cosT);
        float k = Math.min(viewWidth / boxW, viewHeight / boxH);
        float sx = w * k / viewWidth;
        float sy = h * k / viewHeight;

        GLES20.glUniform2f(uScale, sx, sy);
        if (uAspect >= 0) {
            GLES20.glUniform1f(uAspect, viewWidth / (float) viewHeight);
        }
        /* 顺时针为正，与旧的四档矩阵一致 */
        float[] rot = new float[]{cosT, -sinT, sinT, cosT};
        GLES20.glUniformMatrix2fv(uRot, 1, false, rot, 0);
        if (uFlip >= 0) {
            GLES20.glUniform2f(uFlip, mirrorH ? -1f : 1f, mirrorV ? -1f : 1f);
        }

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texY);
        GLES20.glUniform1i(uY, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texUV);
        GLES20.glUniform1i(uUV, 1);

        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPos);
    }

    private static int buildProgram(String vertexSource, String fragmentSource) {
        int vertex = compile(GLES20.GL_VERTEX_SHADER, vertexSource);
        int fragment = compile(GLES20.GL_FRAGMENT_SHADER, fragmentSource);
        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vertex);
        GLES20.glAttachShader(program, fragment);
        GLES20.glLinkProgram(program);
        GLES20.glDeleteShader(vertex);
        GLES20.glDeleteShader(fragment);
        return program;
    }

    private static int compile(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        return shader;
    }
}
