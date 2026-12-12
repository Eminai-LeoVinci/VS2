package org.valkyrienskies.mod.compat.voxy;

import com.mojang.logging.LogUtils;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.Locale;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.opengl.GL45C;
import org.lwjgl.system.MemoryStack;
import org.slf4j.Logger;

/**
 * (N44, no shaderpack) While Voxy draws LOD only, keep its LOD water out of the depth VS2 draws ships against.
 *
 * <p>WHY: Voxy's plain pipeline (used without a shaderpack) draws its opaque LOD, then its LOD water and other
 * translucent LOD on top with depth writes on, then blits the LOD colour and depth into the main framebuffer. VS2
 * draws the hulls after that, so every part of a hull under the LOD water surface fails the depth test. Next to
 * vanilla terrain that never shows, because there the ship sits in vanilla water, which is drawn after the hulls.
 * With LOD only there is no vanilla terrain: a dived submarine would vanish, and a ship's keel would be cut off at
 * the water line.
 *
 * <p>WHAT: when Voxy has drawn its opaque LOD and is about to draw its water (the end of
 * NormalRenderPipeline.postOpaquePreTranslucent), copy Voxy's depth into a texture of VS2's. Voxy then draws its
 * water and blits as usual: its colour, fog and depth are all Voxy's own. Right after the blit (in
 * NormalRenderPipeline.finish, after transformBlitDepth), a small depth-only pass writes the copy into the main
 * depth, only where the copy has opaque LOD and lies farther than what the blit wrote. It turns the copy into
 * Minecraft's depth with the two matrices Voxy's blit just used, read back from its program, and the blit's own math,
 * so whatever Minecraft folds into the projection (the hurt tilt, Nausea's wobble, view bobbing) is handled as Voxy
 * handles it. So under LOD water with a seabed (or any opaque LOD) behind it, the main depth holds the seabed, and a
 * hull under the water draws over the LOD sea. It looks dry, as with Voxy's shaderpack pipeline, which keeps its LOD
 * out of that depth too. LOD hills and the seabed still hide hulls behind them. Where the water has nothing opaque
 * behind it (Voxy's dashed seams on the far sea, the edge of the LOD, glass against the sky) nothing changes. Only
 * while {@link VoxyLodOnly} has LOD only on with Voxy's plain pipeline and no shaderpack; on any other frame nothing
 * here draws.
 *
 * <p>SAFE: both hooks run on every run of Voxy's plain pipeline that blits, whether LOD only is on or not, and
 * VoxyLodOnly only turns LOD only on with that pipeline once both were seen ({@link #hooksLive}). The copy is guarded
 * by queries: Voxy's depth must be the 24 bit depth and stencil texture Voxy 0.2.16 makes, and at the merge the
 * program in use must be Voxy's blit program, with its two matrices where Voxy 0.2.16 keeps them. The merge program
 * is built the first time Voxy's plain pipeline draws, and its compile and link status are checked. Any of these
 * failing, or an exception, turns the copy off for good with one warning, and LOD only then stays off with that
 * pipeline. No glGetError check: Sodium asks for a no-error GL context, in which it always says no error. The merge
 * reads every GL setting it changes first and puts it back after, except texture unit {@value #UNIT}, which it leaves
 * empty (Minecraft and Voxy use the low units).
 * Render thread only.
 */
public final class VoxyLodOnlyWater {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** The texture unit the merge reads the copy from. */
    private static final int UNIT = 13;

    /** Where Voxy 0.2.16's blit_texture_depth_cutout.frag keeps its two matrices (layout locations). */
    private static final int BLIT_INV_PROJ = 1;
    private static final int BLIT_PROJ = 2;

    // Voxy's own screen quad (post/fullscreen.vert with FullscreenBlit's corner order 1,2,0,1,3,2), so the UV each
    // pixel gets is bit for bit the UV Voxy's blit got there.
    private static final String VERTEX_SHADER = """
        #version 450 core
        const int CORNERS[6] = int[6](1, 2, 0, 1, 3, 2);
        out vec2 UV;
        void main() {
            int corner = CORNERS[gl_VertexID];
            gl_Position = vec4(vec2(corner & 1, (corner >> 1) & 1) * 2.0 - 1.0, 1.0 - 1.0 / float(1 << 23), 1.0);
            UV = gl_Position.xy * 0.5 + 0.5;
        }
        """;

    // Voxy's depth to Minecraft's, step for step as Voxy's blit (blit_texture_depth_cutout.frag) does it, with the
    // two matrices that blit just used: back to a position, into Minecraft's projection, and the clamp one 24 bit
    // step inside the far plane that the blit puts on every depth it writes.
    private static final String FRAGMENT_SHADER = """
        #version 450 core
        // VS2's copy of Voxy's depth from before Voxy's translucent LOD (its water).
        layout(binding = 13) uniform sampler2D opaqueDepth;
        // Voxy's blit's invProjMat (Voxy's projection and view, inverted) and projMat (Minecraft's).
        uniform mat4 voxyInvProjMat;
        uniform mat4 voxyProjMat;
        in vec2 UV;
        void main() {
            float d = texelFetch(opaqueDepth, ivec2(gl_FragCoord.xy), 0).r;
            // 1.0 is Voxy's clear value (no opaque LOD here), 0.0 its mark where vanilla terrain covers the pixel.
            if (d <= 0.0 || d >= 1.0) {
                discard;
            }
            vec4 view = voxyInvProjMat * vec4(vec3(UV, d) * 2.0 - 1.0, 1.0);
            vec4 clip = voxyProjMat * vec4(view.xyz / view.w, 1.0);
            float depth = min(1.0 - 2.0 / 16777215.0, clip.z / clip.w);
            gl_FragDepth = gl_DepthRange.diff * (depth * 0.5 + 0.5) + gl_DepthRange.near;
        }
        """;

    /** VS2's copy of Voxy's depth from before the water. 0 until the first LOD only frame needs it. */
    private static int copyTex = 0;
    private static int copyWidth = 0;
    private static int copyHeight = 0;

    /** The merge program, its uniforms, and the empty vertex array it draws with. 0 until first built. */
    private static int program = 0;
    private static int uInvProj = -1;
    private static int uProj = -1;
    private static int emptyVao = 0;

    /** This pipeline run filled the copy, so this run's merge may use it. Set and cleared on every run. */
    private static boolean copyReady = false;

    // Proof both hooks run, and whether the copy failed for good.
    private static boolean copyHookSeen = false;
    private static boolean mergeHookSeen = false;
    private static boolean broken = false;
    private static boolean loggedUse = false;

    private VoxyLodOnlyWater() {
    }

    /** Both hooks on Voxy's plain pipeline have run and nothing failed, so LOD only may rely on them. */
    public static boolean hooksLive() {
        return copyHookSeen && mergeHookSeen && !broken;
    }

    /** Why {@link #hooksLive} says no, for VoxyLodOnly's log line, or null when it says yes. */
    static String whyNotLive() {
        if (broken) {
            return "VS2 could not keep Voxy's LOD water out of the depth ships are drawn against (see the warning "
                + "above).";
        }
        if (!copyHookSeen || !mergeHookSeen) {
            return "VS2's hooks on Voxy's plain pipeline have not run yet (Voxy has not blitted its LOD since it "
                + "started, or a Voxy other than 0.2.16 moved what they hook).";
        }
        return null;
    }

    /**
     * The end of NormalRenderPipeline.postOpaquePreTranslucent, on every run of Voxy's plain pipeline. Voxy has drawn
     * its opaque LOD and bound the framebuffer its water is drawn into, which holds the same depth. While LOD only is
     * on, copy that depth now, before the water is in it. The first call builds the merge program, so a failure shows
     * when the world loads, not on the first zoom out.
     */
    public static void afterOpaqueLod() {
        copyHookSeen = true;
        copyReady = false;
        if (broken) {
            return;
        }
        try {
            if (program == 0 && !buildProgram()) {
                return;
            }
            if (!VoxyLodOnly.lodWaterKeptOut()) {
                return;
            }
            final int voxyDepth = boundDepthTexture();
            if (voxyDepth == 0) {
                fail("Voxy's framebuffer has no depth texture bound", null);
                return;
            }
            final int format = GL45C.glGetTextureLevelParameteri(voxyDepth, 0, GL11C.GL_TEXTURE_INTERNAL_FORMAT);
            final int width = GL45C.glGetTextureLevelParameteri(voxyDepth, 0, GL11C.GL_TEXTURE_WIDTH);
            final int height = GL45C.glGetTextureLevelParameteri(voxyDepth, 0, GL11C.GL_TEXTURE_HEIGHT);
            if (format != GL30C.GL_DEPTH24_STENCIL8 || width <= 0 || height <= 0) {
                fail(String.format(Locale.ROOT, "Voxy's depth is not the 24 bit depth and stencil texture VS2 "
                    + "expects (format 0x%X, %d x %d)", format, width, height), null);
                return;
            }
            if (copyTex == 0 || copyWidth != width || copyHeight != height) {
                deleteCopy();
                copyTex = GL45C.glCreateTextures(GL11C.GL_TEXTURE_2D);
                GL45C.glTextureStorage2D(copyTex, 1, GL30C.GL_DEPTH24_STENCIL8, width, height);
                GL45C.glTextureParameteri(copyTex, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
                GL45C.glTextureParameteri(copyTex, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
                GL45C.glTextureParameteri(copyTex, GL43C.GL_DEPTH_STENCIL_TEXTURE_MODE, GL11C.GL_DEPTH_COMPONENT);
                copyWidth = width;
                copyHeight = height;
            }
            GL43C.glCopyImageSubData(voxyDepth, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                copyTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0, width, height, 1);
            copyReady = true;
        } catch (final Throwable t) {
            fail("copying Voxy's depth failed", t);
        }
    }

    /**
     * NormalRenderPipeline.finish, right after transformBlitDepth: Voxy has blitted its LOD colour and depth into the
     * main framebuffer, which is still bound, and its blit program is still in use. When this run made a copy, write
     * it into the main depth wherever it has opaque LOD lying farther than what the blit wrote, with the blit's own
     * two matrices. Skipped with the blit when Voxy's fog gate skips it.
     */
    public static void afterBlit() {
        mergeHookSeen = true;
        if (!copyReady) {
            return;
        }
        copyReady = false;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            final int blit = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
            if (blit == 0 || GL20C.glGetUniformLocation(blit, "invProjMat") != BLIT_INV_PROJ
                || GL20C.glGetUniformLocation(blit, "projMat") != BLIT_PROJ) {
                fail("the program in use after Voxy's blit is not the blit program VS2 expects", null);
                return;
            }
            final FloatBuffer invProj = stack.mallocFloat(16);
            final FloatBuffer proj = stack.mallocFloat(16);
            GL20C.glGetUniformfv(blit, BLIT_INV_PROJ, invProj);
            GL20C.glGetUniformfv(blit, BLIT_PROJ, proj);
            mergeCopyIntoBoundDepth(blit, invProj, proj);
            if (!loggedUse) {
                loggedUse = true;
                LOGGER.info("[vs voxy-lodonly] Voxy's LOD water now lies over the seabed's depth while Voxy draws LOD "
                    + "only, so hulls under the water still show. The hooks on Voxy's plain pipeline work.");
            }
        } catch (final Throwable t) {
            fail("writing the depth from before Voxy's water into the main depth failed", t);
        }
    }

    /** NormalRenderPipeline.free: Voxy dropped its renderer (rendering off, F3+T, a shaderpack change). */
    public static void pipelineFreed() {
        copyReady = false;
        deleteCopy();
    }

    /** The depth texture of the draw framebuffer bound now, 0 if none or not a texture. */
    private static int boundDepthTexture() {
        final int fbo = GL11C.glGetInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING);
        if (fbo == 0 || GL45C.glGetNamedFramebufferAttachmentParameteri(fbo, GL30C.GL_DEPTH_ATTACHMENT,
            GL30C.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE) != GL11C.GL_TEXTURE) {
            return 0;
        }
        return GL45C.glGetNamedFramebufferAttachmentParameteri(fbo, GL30C.GL_DEPTH_ATTACHMENT,
            GL30C.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
    }

    /**
     * Voxy's screen quad (two triangles) into the bound framebuffer (the main one, just blitted into): depth only,
     * and only where the copy's depth lies at or behind what is there. Every setting changed is read first and put back
     * after, except texture unit {@value #UNIT}, left empty.
     */
    private static void mergeCopyIntoBoundDepth(final int oldProgram, final FloatBuffer invProj,
        final FloatBuffer proj) {
        final int oldVao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        final int oldDepthFunc = GL11C.glGetInteger(GL11C.GL_DEPTH_FUNC);
        final boolean oldDepthMask = GL11C.glGetBoolean(GL11C.GL_DEPTH_WRITEMASK);
        final boolean oldDepthTest = GL11C.glIsEnabled(GL11C.GL_DEPTH_TEST);
        final boolean oldStencilTest = GL11C.glIsEnabled(GL11C.GL_STENCIL_TEST);
        final boolean oldCull = GL11C.glIsEnabled(GL11C.GL_CULL_FACE);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            final ByteBuffer oldColourMask = stack.malloc(4);
            GL11C.glGetBooleanv(GL11C.GL_COLOR_WRITEMASK, oldColourMask);
            try {
                GL20C.glUseProgram(program);
                GL20C.glUniformMatrix4fv(uInvProj, false, invProj);
                GL20C.glUniformMatrix4fv(uProj, false, proj);
                GL30C.glBindVertexArray(emptyVao);
                GL45C.glBindTextureUnit(UNIT, copyTex);
                GL33C.glBindSampler(UNIT, 0);
                GL11C.glColorMask(false, false, false, false);
                GL11C.glDepthMask(true);
                GL11C.glEnable(GL11C.GL_DEPTH_TEST);
                GL11C.glDepthFunc(GL11C.GL_GEQUAL);
                GL11C.glDisable(GL11C.GL_STENCIL_TEST);
                GL11C.glDisable(GL11C.GL_CULL_FACE);
                GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, 6);
            } finally {
                GL45C.glBindTextureUnit(UNIT, 0);
                GL20C.glUseProgram(oldProgram);
                GL30C.glBindVertexArray(oldVao);
                GL11C.glColorMask(oldColourMask.get(0) != 0, oldColourMask.get(1) != 0, oldColourMask.get(2) != 0,
                    oldColourMask.get(3) != 0);
                GL11C.glDepthMask(oldDepthMask);
                GL11C.glDepthFunc(oldDepthFunc);
                setEnabled(GL11C.GL_DEPTH_TEST, oldDepthTest);
                setEnabled(GL11C.GL_STENCIL_TEST, oldStencilTest);
                setEnabled(GL11C.GL_CULL_FACE, oldCull);
            }
        }
    }

    private static void setEnabled(final int cap, final boolean on) {
        if (on) {
            GL11C.glEnable(cap);
        } else {
            GL11C.glDisable(cap);
        }
    }

    /** Compile and link the merge program and make its empty vertex array. False (and broken) on failure. */
    private static boolean buildProgram() {
        final int vertex = compile(GL20C.GL_VERTEX_SHADER, VERTEX_SHADER);
        final int fragment = vertex == 0 ? 0 : compile(GL20C.GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
        if (vertex == 0 || fragment == 0) {
            if (vertex != 0) {
                GL20C.glDeleteShader(vertex);
            }
            return false;
        }
        final int linked = GL20C.glCreateProgram();
        GL20C.glAttachShader(linked, vertex);
        GL20C.glAttachShader(linked, fragment);
        GL20C.glLinkProgram(linked);
        GL20C.glDetachShader(linked, vertex);
        GL20C.glDetachShader(linked, fragment);
        GL20C.glDeleteShader(vertex);
        GL20C.glDeleteShader(fragment);
        if (GL20C.glGetProgrami(linked, GL20C.GL_LINK_STATUS) == GL11C.GL_FALSE) {
            final String log = GL20C.glGetProgramInfoLog(linked);
            GL20C.glDeleteProgram(linked);
            fail("the merge program did not link: " + log.trim(), null);
            return false;
        }
        final int invProj = GL20C.glGetUniformLocation(linked, "voxyInvProjMat");
        final int proj = GL20C.glGetUniformLocation(linked, "voxyProjMat");
        if (invProj < 0 || proj < 0) {
            GL20C.glDeleteProgram(linked);
            fail("the merge program lost a uniform", null);
            return false;
        }
        program = linked;
        uInvProj = invProj;
        uProj = proj;
        emptyVao = GL45C.glCreateVertexArrays();
        return true;
    }

    private static int compile(final int type, final String source) {
        final int shader = GL20C.glCreateShader(type);
        GL20C.glShaderSource(shader, source);
        GL20C.glCompileShader(shader);
        if (GL20C.glGetShaderi(shader, GL20C.GL_COMPILE_STATUS) == GL11C.GL_FALSE) {
            final String log = GL20C.glGetShaderInfoLog(shader);
            GL20C.glDeleteShader(shader);
            fail("the merge shader did not compile: " + log.trim(), null);
            return 0;
        }
        return shader;
    }

    private static void deleteCopy() {
        if (copyTex != 0) {
            GL11C.glDeleteTextures(copyTex);
            copyTex = 0;
        }
        copyWidth = 0;
        copyHeight = 0;
    }

    private static void fail(final String what, final Throwable t) {
        broken = true;
        copyReady = false;
        try {
            deleteCopy();
        } catch (final Throwable ignored) {
            copyTex = 0;
        }
        final String line = "[vs voxy-lodonly] Could not keep Voxy's LOD water out of the depth ships are drawn "
            + "against: {}. Without a shaderpack, LOD only now stays off.";
        if (t == null) {
            LOGGER.warn(line, what);
        } else {
            LOGGER.warn(line, what, t);
        }
    }
}
