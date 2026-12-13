// @group Lighting
#define PT_SKY_LIGHT_PERCENT 200 // [100..300] Sky bounce brightness | Scales diffuse light from the sky and clouds, in percent.
#define SUN_INTENSITY 3.0 // [0..20] Sun intensity | Brightness of direct sunlight.
#define MOON_INTENSITY 0.08 // [0..1] Moon intensity | Brightness of direct moonlight.
#define BLOCK_LIGHT_INTENSITY 4.0 // [0..40] Block light | Brightness of light from nearby blocks.
#define EMISSION_INTENSITY 2.0 // [0..20] Emission | Brightness of emissive materials.
#define FULLBRIGHT_INTENSITY 1.0 // [0..8] Fullbright | Brightness of fullbright layers such as glowing text.

// @group Image
#define PT_TONE_MAPPING true // [false true] ACES 2.0 tone mapping | Maps scene brightness to the SDR or HDR output range.
#define EXPOSURE 1.0 // [0.05..8] Exposure | Adjusts scene exposure before tone mapping.
#define CLOUD_BRIGHTNESS 1.1 // [0..4] Cloud brightness | Adjusts the brightness of clouds.

// @group Materials
#define SPECULAR true // [false true] Specular highlights | Enables highlights from direct light.
#define NORMAL_MAPS true // [false true] Normal maps | Uses LabPBR normal maps for surface detail.
#define LABPBR_NORMAL_OPENGL false // [false true] OpenGL normals | Flips the green channel of LabPBR normal maps.
