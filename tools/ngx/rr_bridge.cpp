#include <vulkan/vulkan.h>
#include "nvsdk_ngx_helpers_vk.h"
#include "nvsdk_ngx_helpers_dlssd_vk.h"
#include "rr_project.h"

#include <new>
#include <cstdio>

namespace {
struct Session {
    VkDevice device;
    NVSDK_NGX_Parameter* params{};
    NVSDK_NGX_Handle* feature{};
    uint32_t width{}, height{};
};

void NVSDK_CONV logNgx(const char* message, NVSDK_NGX_Logging_Level, NVSDK_NGX_Feature) {
    std::fprintf(stderr, "[pathtracer NGX] %s\n", message);
}
}

extern "C" __declspec(dllexport) uint32_t pt_rr_open(
    VkInstance instance, VkPhysicalDevice physical, VkDevice device, const wchar_t* data,
    const wchar_t* modelDirectory, Session** out) {
    *out = nullptr;
    NVSDK_NGX_FeatureCommonInfo common{};
    common.LoggingInfo.LoggingCallback = logNgx;
    common.LoggingInfo.MinimumLoggingLevel = NVSDK_NGX_LOGGING_LEVEL_ON;
    if (modelDirectory && *modelDirectory) {
        common.PathListInfo.Length = 1;
        common.PathListInfo.Path = &modelDirectory;
    }
    auto status = NVSDK_NGX_VULKAN_Init_with_ProjectID(projectId, NVSDK_NGX_ENGINE_TYPE_CUSTOM, "0.1",
        data, instance, physical, device, vkGetInstanceProcAddr, vkGetDeviceProcAddr, &common);
    if (NVSDK_NGX_FAILED(status)) return status;
    NVSDK_NGX_Parameter* capabilities = nullptr;
    status = NVSDK_NGX_VULKAN_GetCapabilityParameters(&capabilities);
    int available = 0;
    if (NVSDK_NGX_SUCCEED(status))
        status = NVSDK_NGX_Parameter_GetI(capabilities, NVSDK_NGX_Parameter_SuperSamplingDenoising_Available, &available);
    if (NVSDK_NGX_SUCCEED(status) && !available) {
        int reason = 0;
        if (NVSDK_NGX_SUCCEED(NVSDK_NGX_Parameter_GetI(capabilities,
                NVSDK_NGX_Parameter_SuperSamplingDenoising_FeatureInitResult, &reason))) {
            std::fprintf(stderr, "[pathtracer NGX] RR feature init result: 0x%x\n", static_cast<unsigned>(reason));
        }
    }
    if (NVSDK_NGX_SUCCEED(status) && !available) status = NVSDK_NGX_Result_FAIL_FeatureNotSupported;
    auto session = new (std::nothrow) Session{device};
    if (!session) status = NVSDK_NGX_Result_Fail;
    if (NVSDK_NGX_SUCCEED(status)) status = NVSDK_NGX_VULKAN_AllocateParameters(&session->params);
    if (NVSDK_NGX_FAILED(status)) {
        delete session;
        NVSDK_NGX_VULKAN_Shutdown1(device);
        return status;
    }
    *out = session;
    return status;
}

extern "C" __declspec(dllexport) uint32_t pt_rr_create(
    Session* session, VkCommandBuffer command, uint32_t width, uint32_t height) {
    if (session->feature) {
        NVSDK_NGX_VULKAN_ReleaseFeature(session->feature);
        session->feature = nullptr;
    }
    NVSDK_NGX_DLSSD_Create_Params create{};
    create.InWidth = create.InTargetWidth = width;
    create.InHeight = create.InTargetHeight = height;
    create.InPerfQualityValue = NVSDK_NGX_PerfQuality_Value_DLAA;
    create.InDenoiseMode = NVSDK_NGX_DLSS_Denoise_Mode_DLUnified;
    create.InRoughnessMode = NVSDK_NGX_DLSS_Roughness_Mode_Packed;
    create.InUseHWDepth = NVSDK_NGX_DLSS_Depth_Type_Linear;
    create.InFeatureCreateFlags = NVSDK_NGX_DLSS_Feature_Flags_IsHDR | NVSDK_NGX_DLSS_Feature_Flags_MVLowRes
        | NVSDK_NGX_DLSS_Feature_Flags_AutoExposure;
    session->width = width;
    session->height = height;
    return NGX_VULKAN_CREATE_DLSSD_EXT1(session->device, command, 1, 1, &session->feature, session->params, &create);
}

extern "C" __declspec(dllexport) uint32_t pt_rr_evaluate(
    Session* session, VkCommandBuffer command, const uint64_t* handles, const uint32_t* formats,
    int reset, float deltaMs) {
    constexpr VkImageSubresourceRange range{VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    NVSDK_NGX_Resource_VK resources[8]{};
    for (int i = 0; i < 8; ++i) {
        resources[i] = NVSDK_NGX_Create_ImageView_Resource_VK(
            reinterpret_cast<VkImageView>(handles[2 * i + 1]), reinterpret_cast<VkImage>(handles[2 * i]),
            range, static_cast<VkFormat>(formats[i]), session->width, session->height, i == 7);
    }
    NVSDK_NGX_VK_DLSSD_Eval_Params params{};
    params.pInColor = &resources[0];
    params.pInDiffuseAlbedo = &resources[1];
    params.pInSpecularAlbedo = &resources[2];
    params.pInNormals = params.pInRoughness = &resources[3];
    params.pInDepth = &resources[4];
    params.pInMotionVectors = &resources[5];
    params.pInSpecularHitDistance = &resources[6];
    params.pInOutput = &resources[7];
    params.InRenderSubrectDimensions = {session->width, session->height};
    params.InReset = reset;
    params.InMVScaleX = params.InMVScaleY = 1.0f;
    params.InPreExposure = params.InExposureScale = 1.0f;
    params.InFrameTimeDeltaInMsec = deltaMs;
    return NGX_VULKAN_EVALUATE_DLSSD_EXT(command, session->feature, session->params, &params);
}

extern "C" __declspec(dllexport) void pt_rr_close(Session* session) {
    if (session->feature) NVSDK_NGX_VULKAN_ReleaseFeature(session->feature);
    NVSDK_NGX_VULKAN_DestroyParameters(session->params);
    NVSDK_NGX_VULKAN_Shutdown1(session->device);
    delete session;
}
