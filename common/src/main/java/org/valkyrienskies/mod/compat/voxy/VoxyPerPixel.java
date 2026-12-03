package org.valkyrienskies.mod.compat.voxy;

import com.mojang.logging.LogUtils;
import java.nio.ByteBuffer;
import net.minecraft.client.renderer.LevelRenderer;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.opengl.GL45C;
import org.slf4j.Logger;

/**
 * Per-pixel ship / Voxy LOD depth occlusion with shaders on (1.21.1 port of the 1.21.11 class).
 *
 * <p>WHY: under a shaderpack Voxy keeps its LOD out of the shader's depth buffer, so a ship behind an LOD hill
 * drew straight over it. The whole-ship cull in {@link VoxyOcclusion} can only hide a ship that is entirely
 * behind LOD; a hull behind a hill with its sail showing above it was never hidden. This makes ship terrain, and
 * the entities and block entities drawn after it, depth-test against LOD exactly like against real chunks.
 *
 * <p>HOW: right before the deferred ship terrain draw (fabric MixinRenderSectionManager.vs_endChunkLayer, which
 * runs after Voxy's LOD pass) the shader depth buffer is SAVED and Voxy's LOD depth is MERGED into it, only at
 * pixels no real terrain covers, and the merged result is copied too. Ships, entities and block entities then
 * draw occluded by both. Before Iris first reads the depth buffer ({@code beginHand}, which samples the centre
 * depth and copies depthtex2 ahead of the solid hand and {@code beginTranslucents}) it is RESTORED: every merged
 * pixel whose depth is still bit for bit the merged value goes back to what was saved, so the shaderpack's own
 * passes never see LOD in the depth buffer, while pixels a ship or entity drew over keep their depth. (1.21.11 recomputes the LOD depth and compares
 * within a tolerance instead; far away depth values crowd so close to 1.0 that the tolerance spans blocks, and a
 * ship just in front of an LOD hill could lose its depth there. The exact copy costs one more depth copy.)
 *
 * <p>1.21.1 DIFFERENCES vs 1.21.11 (where Blaze3D unbinds framebuffers between encoder passes, so the gbuffer had
 * to be captured from inside Voxy): the depth texture is read off the framebuffer still bound when the ships
 * draw (Voxy restores its caller's binding after its pass), and the merge and restore draw through a framebuffer
 * of our own with only that texture attached, so neither depends on what Iris has bound at the time. The merge
 * also skips every pixel real terrain already covers, which keeps it correct for packs that tell Voxy to skip
 * its own depth cleanup there (Voxy's buffer then holds "nearest" under real terrain). Texture units and every
 * piece of GL state touched are read first and put back exactly, which keeps GlStateManager's cache (and Iris's
 * sampler bookkeeping) honest.
 *
 * <p>REPROJECTION: Voxy's LOD depth and the shader depth buffer are the same size and the same camera, so
 * nothing is reprojected: each pixel samples LOD at the same texel and only the depth VALUE is remapped from
 * Voxy's projection to Minecraft's, with four scalars.
 *
 * <p>Everything is wrapped: on any failure it disables itself and the whole-ship cull takes back over. Never a
 * crash.
 */
public final class VoxyPerPixel {

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final int GL_FB_ATT_OBJECT_NAME = 0x8CD1;
    private static final int GL_FB_ATT_OBJECT_TYPE = 0x8CD0;
    private static final int GL_TEXTURE = 0x1702;
    private static final int GL_TEXTURE_INTERNAL_FORMAT = 0x1003;
    private static final int GL_TEXTURE_WIDTH = 0x1000;
    private static final int GL_TEXTURE_HEIGHT = 0x1001;
    private static final int GL_STENCIL_TEST = 0x0B90;
    private static final int GL_DEPTH_WRITEMASK = 0x0B72;
    private static final int GL_COLOR_WRITEMASK = 0x0C23;
    private static final int GL_SCISSOR_TEST = 0x0C11;
    private static final float SKY = 0.99990f;  // Voxy clears LOD depth to far (1.0); >= this == no LOD
    // Depth samplers go on HIGH texture units (past the 12 GlStateManager tracks), and whatever was bound there
    // is put back after each pass.
    private static final int U0 = 13;
    private static final int UNITS = 3;

    private static boolean disabled = false;
    private static boolean glReady = false;
    private static boolean operational = false;     // a merge has run; tells the cull to stand down
    private static boolean frameActive = false;     // merged this frame -> restore() must undo it
    private static boolean restoreHookSeen = false; // an Iris restore hook has reached restore() at least once
    private static boolean firstMergeChecked = false;

    private static int mergeProg;
    private static int restoreProg;
    private static int vao;
    private static int fbo;
    private static int fboDepthTex;
    private static int savedTex;  // shader depth before the merge
    private static int mergedTex; // shader depth right after the merge
    private static int curTex;    // shader depth at restore time
    private static int scratchW;
    private static int scratchH;
    private static int scratchFmt;

    private static int mU_voxy;
    private static int mU_saved;
    private static int mU_sky;
    private static int mU_pm22;
    private static int mU_pm32;
    private static int mU_vm22;
    private static int mU_vm32;
    private static int rU_cur;
    private static int rU_saved;
    private static int rU_merged;

    private VoxyPerPixel() {
    }

    /** True once per-pixel is live; {@link VoxyOcclusion#isShipOccluded} then returns false so ships draw. */
    public static boolean isReplacingCull() {
        return operational && !disabled;
    }

    private static final String VERT = """
        #version 330 core
        void main() {
            vec2 p = vec2((gl_VertexID == 1) ? 3.0 : -1.0, (gl_VertexID == 2) ? 3.0 : -1.0);
            gl_Position = vec4(p, 0.0, 1.0);
        }
        """;

    // Merge: write Voxy's LOD depth (remapped to Minecraft's projection), only where no real terrain is.
    private static final String MERGE_FRAG = """
        #version 330 core
        uniform sampler2D uVoxy, uSaved;
        uniform float uSky, uPm22, uPm32, uVm22, uVm32;
        void main() {
            ivec2 p = ivec2(gl_FragCoord.xy);
            if (texelFetch(uSaved, p, 0).r < 1.0) discard;
            float dv = texelFetch(uVoxy, p, 0).r;
            if (dv >= uSky || dv <= 0.0) discard;
            float ndcV = dv * 2.0 - 1.0;
            float viewZ = -uPm32 / (ndcV + uPm22);
            float ndcM = -uVm22 - uVm32 / viewZ;
            gl_FragDepth = ndcM * 0.5 + 0.5;
        }
        """;

    // Restore: where the merge changed a pixel and nothing has drawn over it since (its depth is still bit for bit
    // the merged value), put the saved depth back. All three are copies of the same buffer, so == is exact.
    private static final String RESTORE_FRAG = """
        #version 330 core
        uniform sampler2D uCur, uSaved, uMerged;
        void main() {
            ivec2 p = ivec2(gl_FragCoord.xy);
            float merged = texelFetch(uMerged, p, 0).r;
            float sav = texelFetch(uSaved, p, 0).r;
            if (merged == sav) discard;
            if (texelFetch(uCur, p, 0).r != merged) discard;
            gl_FragDepth = sav;
        }
        """;

    /**
     * Before the deferred ship terrain draw: save the shader depth buffer and merge Voxy's LOD depth into it.
     * Does nothing without shaders (Voxy writes LOD depth into the main framebuffer itself), in the Iris shadow
     * pass, or before Voxy and the restore hook are ready.
     */
    public static void beforeShips(final LevelRenderer lr) {
        if (disabled || !restoreHookSeen || !VoxyOcclusion.shadersActive()) {
            return;
        }
        try {
            final VoxyOcclusion.MergeParams mp = VoxyOcclusion.mainPassMergeParams(lr);
            if (mp == null) {
                return; // Iris shadow pass, or Voxy not ready
            }
            if (frameActive) {
                // The last merge was never undone, so neither Iris hook reached restore() and LOD depth went on
                // into the shaderpack's own passes. Stand down for good; the cull covers ships again.
                // (Sodium draws all opaque terrain in one drawChunkLayer call, so there is one merge per frame.)
                disableSelf();
                LOGGER.warn("[vs perpixel] merged LOD depth was not restored before Iris read it; "
                    + "per-pixel LOD occlusion off, the whole-ship cull takes over");
                return;
            }
            final int boundFbo = GL11C.glGetInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING);
            if (boundFbo <= 0) {
                return;
            }
            if (GL45C.glGetNamedFramebufferAttachmentParameteri(boundFbo, GL30C.GL_DEPTH_ATTACHMENT,
                GL_FB_ATT_OBJECT_TYPE) != GL_TEXTURE) {
                return; // depth isn't a texture we can copy and sample
            }
            final int depthTex = GL45C.glGetNamedFramebufferAttachmentParameteri(boundFbo,
                GL30C.GL_DEPTH_ATTACHMENT, GL_FB_ATT_OBJECT_NAME);
            if (depthTex <= 0) {
                return;
            }
            final int w = GL45C.glGetTextureLevelParameteri(depthTex, 0, GL_TEXTURE_WIDTH);
            final int h = GL45C.glGetTextureLevelParameteri(depthTex, 0, GL_TEXTURE_HEIGHT);
            final int fmt = GL45C.glGetTextureLevelParameteri(depthTex, 0, GL_TEXTURE_INTERNAL_FORMAT);
            if (w != mp.viewportW || h != mp.viewportH) {
                return; // not Voxy's render size, so the texels wouldn't line up
            }
            if (!glReady) {
                initGl();
                if (!glReady) {
                    return;
                }
            }
            if (!ensureScratch(w, h, fmt) || !attach(depthTex)) {
                return;
            }
            if (!firstMergeChecked) {
                // Drop errors left by others, so the check below only sees the merge's own.
                for (int i = 0; i < 16 && GL11C.glGetError() != GL11C.GL_NO_ERROR; i++) {
                    // drained
                }
            }

            saveState();
            try {
                GL43C.glCopyImageSubData(depthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                    savedTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0, w, h, 1);
                prepareFullscreen(w, h, GL11C.GL_LESS);
                GL20C.glUseProgram(mergeProg);
                bindUnit(0, mp.voxyDepthTex);
                bindUnit(1, savedTex);
                GL20C.glUniform1i(mU_voxy, U0);
                GL20C.glUniform1i(mU_saved, U0 + 1);
                GL20C.glUniform1f(mU_sky, SKY);
                GL20C.glUniform1f(mU_pm22, mp.projM22);
                GL20C.glUniform1f(mU_pm32, mp.projM32);
                GL20C.glUniform1f(mU_vm22, mp.vanM22);
                GL20C.glUniform1f(mU_vm32, mp.vanM32);
                GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, 3);
                GL43C.glCopyImageSubData(depthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                    mergedTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0, w, h, 1);
            } finally {
                restoreState();
            }

            if (!firstMergeChecked) {
                firstMergeChecked = true;
                final int err = GL11C.glGetError();
                if (err != GL11C.GL_NO_ERROR) {
                    // Most likely the depth copy refused the format. Nothing was merged in that case.
                    disableSelf();
                    LOGGER.warn("[vs perpixel] GL error 0x{} on the first LOD depth merge (depth {}x{}, format 0x{}); "
                        + "per-pixel LOD occlusion off, the whole-ship cull takes over",
                        Integer.toHexString(err), w, h, Integer.toHexString(fmt));
                    return;
                }
            }

            frameActive = true;
            if (!operational) {
                operational = true;
                LOGGER.info("[vs perpixel] per-pixel LOD occlusion ACTIVE with shaders ({}x{}, depth format 0x{})",
                    w, h, Integer.toHexString(fmt));
            }
        } catch (final Throwable t) {
            disableSelf();
            LOGGER.warn("[vs perpixel] merge failed; the whole-ship cull takes over", t);
        }
    }

    /**
     * Iris {@code beginHand} HEAD, or {@code beginTranslucents} HEAD as a backup (MixinIrisLodDepthRestore): put
     * the saved depth back wherever the merged LOD depth is still showing, before Iris reads the depth buffer.
     * Only the first call after a merge does anything.
     */
    public static void restore() {
        restoreHookSeen = true;
        if (!frameActive) {
            return;
        }
        frameActive = false;
        if (disabled || fboDepthTex <= 0 || scratchW <= 0) {
            return;
        }
        try {
            saveState();
            try {
                GL43C.glCopyImageSubData(fboDepthTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0,
                    curTex, GL11C.GL_TEXTURE_2D, 0, 0, 0, 0, scratchW, scratchH, 1);
                prepareFullscreen(scratchW, scratchH, GL11C.GL_ALWAYS);
                GL20C.glUseProgram(restoreProg);
                bindUnit(0, curTex);
                bindUnit(1, savedTex);
                bindUnit(2, mergedTex);
                GL20C.glUniform1i(rU_cur, U0);
                GL20C.glUniform1i(rU_saved, U0 + 1);
                GL20C.glUniform1i(rU_merged, U0 + 2);
                GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, 3);
            } finally {
                restoreState();
            }
        } catch (final Throwable t) {
            disableSelf();
            LOGGER.warn("[vs perpixel] restore failed; the whole-ship cull takes over", t);
        }
    }

    // ---- GL state: read everything the passes touch, put it back exactly ----

    private static int sDrawFbo;
    private static int sReadFbo;
    private static int sProgram;
    private static int sVao;
    private static int sActiveTexture;
    private static final int[] S_VIEWPORT = new int[4];
    private static final int[] S_COLOR_MASK = new int[4];
    private static final int[] S_TEX = new int[UNITS];
    private static final int[] S_SAMPLER = new int[UNITS];
    private static boolean sBlend;
    private static boolean sCull;
    private static boolean sStencil;
    private static boolean sScissor;
    private static boolean sDepthTest;
    private static int sDepthFunc;
    private static boolean sDepthMask;

    private static void saveState() {
        sDrawFbo = GL11C.glGetInteger(GL30C.GL_DRAW_FRAMEBUFFER_BINDING);
        sReadFbo = GL11C.glGetInteger(GL30C.GL_READ_FRAMEBUFFER_BINDING);
        sProgram = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        sVao = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        GL11C.glGetIntegerv(GL11C.GL_VIEWPORT, S_VIEWPORT);
        GL11C.glGetIntegerv(GL_COLOR_WRITEMASK, S_COLOR_MASK);
        sBlend = GL11C.glIsEnabled(GL11C.GL_BLEND);
        sCull = GL11C.glIsEnabled(GL11C.GL_CULL_FACE);
        sStencil = GL11C.glIsEnabled(GL_STENCIL_TEST);
        sScissor = GL11C.glIsEnabled(GL_SCISSOR_TEST);
        sDepthTest = GL11C.glIsEnabled(GL11C.GL_DEPTH_TEST);
        sDepthFunc = GL11C.glGetInteger(GL11C.GL_DEPTH_FUNC);
        sDepthMask = GL11C.glGetInteger(GL_DEPTH_WRITEMASK) != 0;
        sActiveTexture = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        for (int i = 0; i < UNITS; i++) {
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + U0 + i);
            S_TEX[i] = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
            S_SAMPLER[i] = GL11C.glGetInteger(GL33C.GL_SAMPLER_BINDING);
        }
        GL13C.glActiveTexture(sActiveTexture);
    }

    private static void restoreState() {
        for (int i = 0; i < UNITS; i++) {
            GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + U0 + i);
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, S_TEX[i]);
            GL33C.glBindSampler(U0 + i, S_SAMPLER[i]);
        }
        GL13C.glActiveTexture(sActiveTexture);
        GL11C.glColorMask(S_COLOR_MASK[0] != 0, S_COLOR_MASK[1] != 0, S_COLOR_MASK[2] != 0, S_COLOR_MASK[3] != 0);
        GL11C.glDepthMask(sDepthMask);
        GL11C.glDepthFunc(sDepthFunc);
        setEnabled(GL11C.GL_BLEND, sBlend);
        setEnabled(GL11C.GL_CULL_FACE, sCull);
        setEnabled(GL_STENCIL_TEST, sStencil);
        setEnabled(GL_SCISSOR_TEST, sScissor);
        setEnabled(GL11C.GL_DEPTH_TEST, sDepthTest);
        GL20C.glUseProgram(sProgram);
        GL30C.glBindVertexArray(sVao);
        GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, sDrawFbo);
        GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, sReadFbo);
        GL11C.glViewport(S_VIEWPORT[0], S_VIEWPORT[1], S_VIEWPORT[2], S_VIEWPORT[3]);
    }

    private static void prepareFullscreen(final int w, final int h, final int depthFunc) {
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo);
        GL11C.glViewport(0, 0, w, h);
        GL11C.glDisable(GL11C.GL_BLEND);
        GL11C.glDisable(GL11C.GL_CULL_FACE);
        GL11C.glDisable(GL_STENCIL_TEST);
        GL11C.glDisable(GL_SCISSOR_TEST);
        GL11C.glEnable(GL11C.GL_DEPTH_TEST);
        GL11C.glDepthFunc(depthFunc);
        GL11C.glDepthMask(true);
        GL11C.glColorMask(false, false, false, false);
        GL30C.glBindVertexArray(vao);
    }

    /** Bind [tex] as the 2D texture on unit U0 + [i], with no sampler object overriding its state. */
    private static void bindUnit(final int i, final int tex) {
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + U0 + i);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, tex);
        GL33C.glBindSampler(U0 + i, 0);
    }

    private static void setEnabled(final int cap, final boolean on) {
        if (on) {
            GL11C.glEnable(cap);
        } else {
            GL11C.glDisable(cap);
        }
    }

    // ---- resources ----

    private static void initGl() {
        try {
            mergeProg = makeProgram(VERT, MERGE_FRAG);
            restoreProg = makeProgram(VERT, RESTORE_FRAG);
            if (mergeProg == 0 || restoreProg == 0) {
                disableSelf();
                return;
            }
            mU_voxy = GL20C.glGetUniformLocation(mergeProg, "uVoxy");
            mU_saved = GL20C.glGetUniformLocation(mergeProg, "uSaved");
            mU_sky = GL20C.glGetUniformLocation(mergeProg, "uSky");
            mU_pm22 = GL20C.glGetUniformLocation(mergeProg, "uPm22");
            mU_pm32 = GL20C.glGetUniformLocation(mergeProg, "uPm32");
            mU_vm22 = GL20C.glGetUniformLocation(mergeProg, "uVm22");
            mU_vm32 = GL20C.glGetUniformLocation(mergeProg, "uVm32");
            rU_cur = GL20C.glGetUniformLocation(restoreProg, "uCur");
            rU_saved = GL20C.glGetUniformLocation(restoreProg, "uSaved");
            rU_merged = GL20C.glGetUniformLocation(restoreProg, "uMerged");
            vao = GL45C.glCreateVertexArrays();
            fbo = GL45C.glCreateFramebuffers();
            GL45C.glNamedFramebufferDrawBuffer(fbo, GL11C.GL_NONE);
            GL45C.glNamedFramebufferReadBuffer(fbo, GL11C.GL_NONE);
            glReady = true;
        } catch (final Throwable t) {
            disableSelf();
            LOGGER.warn("[vs perpixel] GL init failed", t);
        }
    }

    /** Point our framebuffer's depth attachment at [depthTex] (the shader depth buffer). */
    private static boolean attach(final int depthTex) {
        if (depthTex == fboDepthTex) {
            return true;
        }
        GL45C.glNamedFramebufferTexture(fbo, GL30C.GL_DEPTH_ATTACHMENT, depthTex, 0);
        final int status = GL45C.glCheckNamedFramebufferStatus(fbo, GL30C.GL_FRAMEBUFFER);
        if (status != GL30C.GL_FRAMEBUFFER_COMPLETE) {
            GL45C.glNamedFramebufferTexture(fbo, GL30C.GL_DEPTH_ATTACHMENT, 0, 0);
            fboDepthTex = 0;
            disableSelf();
            LOGGER.warn("[vs perpixel] can't attach the shader depth buffer (status 0x{}); the whole-ship cull "
                + "takes over", Integer.toHexString(status));
            return false;
        }
        fboDepthTex = depthTex;
        return true;
    }

    /**
     * Three scratch depth textures made exactly like the shader depth buffer, so glCopyImageSubData accepts them.
     * Minecraft creates its depth texture with the UNSIZED GL_DEPTH_COMPONENT, which immutable storage rejects,
     * so these are made with glTexImage2D and the same internal format (bound on our own unit, put back after).
     */
    private static boolean ensureScratch(final int w, final int h, final int fmt) {
        if (savedTex != 0 && w == scratchW && h == scratchH && fmt == scratchFmt) {
            return true;
        }
        for (final int old : new int[] {savedTex, mergedTex, curTex}) {
            if (old != 0) {
                GL11C.glDeleteTextures(old);
            }
        }
        final boolean withStencil = fmt == GL30C.GL_DEPTH_STENCIL || fmt == GL30C.GL_DEPTH24_STENCIL8
            || fmt == GL30C.GL_DEPTH32F_STENCIL8;
        final int format = withStencil ? GL30C.GL_DEPTH_STENCIL : GL11C.GL_DEPTH_COMPONENT;
        final int type = fmt == GL30C.GL_DEPTH32F_STENCIL8 ? GL30C.GL_FLOAT_32_UNSIGNED_INT_24_8_REV
            : withStencil ? GL30C.GL_UNSIGNED_INT_24_8 : GL11C.GL_FLOAT;
        final int prevActive = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + U0);
        final int prevTex = GL11C.glGetInteger(GL11C.GL_TEXTURE_BINDING_2D);
        savedTex = GL11C.glGenTextures();
        mergedTex = GL11C.glGenTextures();
        curTex = GL11C.glGenTextures();
        for (final int tex : new int[] {savedTex, mergedTex, curTex}) {
            GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, tex);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
            GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL30C.GL_TEXTURE_COMPARE_MODE, GL11C.GL_NONE);
            GL11C.glTexImage2D(GL11C.GL_TEXTURE_2D, 0, fmt, w, h, 0, format, type, (ByteBuffer) null);
        }
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, prevTex);
        GL13C.glActiveTexture(prevActive);
        scratchW = w;
        scratchH = h;
        scratchFmt = fmt;
        return true;
    }

    private static int makeProgram(final String vert, final String frag) {
        final int vs = compile(GL20C.GL_VERTEX_SHADER, vert);
        final int fs = compile(GL20C.GL_FRAGMENT_SHADER, frag);
        if (vs == 0 || fs == 0) {
            return 0;
        }
        final int prog = GL20C.glCreateProgram();
        GL20C.glAttachShader(prog, vs);
        GL20C.glAttachShader(prog, fs);
        GL20C.glLinkProgram(prog);
        GL20C.glDeleteShader(vs);
        GL20C.glDeleteShader(fs);
        if (GL20C.glGetProgrami(prog, GL20C.GL_LINK_STATUS) == GL11C.GL_FALSE) {
            LOGGER.warn("[vs perpixel] program link failed: {}", GL20C.glGetProgramInfoLog(prog));
            GL20C.glDeleteProgram(prog);
            return 0;
        }
        return prog;
    }

    private static int compile(final int type, final String src) {
        final int sh = GL20C.glCreateShader(type);
        GL20C.glShaderSource(sh, src);
        GL20C.glCompileShader(sh);
        if (GL20C.glGetShaderi(sh, GL20C.GL_COMPILE_STATUS) == GL11C.GL_FALSE) {
            LOGGER.warn("[vs perpixel] shader compile failed: {}", GL20C.glGetShaderInfoLog(sh));
            GL20C.glDeleteShader(sh);
            return 0;
        }
        return sh;
    }

    private static void disableSelf() {
        disabled = true;
        operational = false;
        frameActive = false;
    }
}
