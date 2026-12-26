package dev.pathtracer.core.render;

import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;

public final class FrameParams {

	public final Matrix4f worldToView = new Matrix4f();
	public final Matrix4f viewToClip = new Matrix4f();
	public final Matrix4f invViewProj = new Matrix4f();

	public double camX, camY, camZ;
	public final Vector3f sunDir = new Vector3f(0, 1, 0);
	public final Vector3f moonDir = new Vector3f(0, -1, 0);
	public float moonBrightness;

	public float celestial;
	public final Vector3f skyColor = new Vector3f();
	public final Vector4f sunsetColor = new Vector4f();
	public float rainBrightness = 1;
	public float thunder;
	public final Vector4f sunUv = new Vector4f();
	public int sunTexture;
	public int endSkyTexture;
	public final Vector4f endFlashUv = new Vector4f();
	public final Vector3f endFlash = new Vector3f();
	public final Vector4f moonUv = new Vector4f();
	public float starAngle;
	public boolean underwater;
	public final Vector3f waterFogColor = new Vector3f();
	public float waterFogStart, waterFogEnd;
	public boolean weather;
	public int diffuseRays;
	public boolean restirGi;
	public boolean hdr;
	public boolean diffuseGi;
	public boolean specularGi;
	public boolean worldGiCache;
	public boolean sampleGiLights;
	public boolean giDenoise;
	public boolean rayReconstruction;
	public DlssMode dlss = DlssMode.DLAA;
	public boolean halfResRrGi;
	public int rrProfileMask;
	public boolean secondBounce;
	public float starBrightness;
	public float timeSeconds;
	public int dimension;
	public int minSectionY, maxSectionY;
	public int lightGridRadius = 8;

	public long targetImage;
	public int targetFormat;
	public int width, height;
	public int renderDistanceBlocks;
	public boolean volumetricFog;

	public long albedoView, normalView, specularView;

	public long cloudView;
	public long causticsView;
	public float cloudOffsetX, cloudOffsetZ;
	public double cloudBottomY;
	public int cloudMode;
	public float cloudRange;
	public final Vector3f cloudColor = new Vector3f(1);
}
