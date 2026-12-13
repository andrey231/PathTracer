#include <vulkan/vulkan.h>
#include "nvsdk_ngx_helpers_vk.h"
#include "nvsdk_ngx_helpers_dlssd_vk.h"
#include "rr_project.h"

#include <filesystem>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>

namespace {

void check(VkResult result, const char* action) {
    if (result != VK_SUCCESS)
        throw std::runtime_error(std::string(action) + " VkResult=" + std::to_string(result));
}

void check(NVSDK_NGX_Result result, const char* action) {
    std::cout << action << " NGX=0x" << std::hex << result << std::dec << '\n';
    if (NVSDK_NGX_FAILED(result)) throw std::runtime_error(action);
}

struct Session {
    VkInstance instance{};
    VkDevice device{};
    VkCommandPool pool{};
    bool ngx{};
    NVSDK_NGX_Parameter* params{};
    NVSDK_NGX_Handle* feature{};

    ~Session() {
        if (device) vkDeviceWaitIdle(device);
        if (feature) NVSDK_NGX_VULKAN_ReleaseFeature(feature);
        if (params) NVSDK_NGX_VULKAN_DestroyParameters(params);
        if (ngx) NVSDK_NGX_VULKAN_Shutdown1(device);
        if (pool) vkDestroyCommandPool(device, pool, nullptr);
        if (device) vkDestroyDevice(device, nullptr);
        if (instance) vkDestroyInstance(instance, nullptr);
    }
};

std::vector<const char*> names(uint32_t count, const VkExtensionProperties* properties) {
    std::vector<const char*> result;
    for (uint32_t i = 0; i < count; ++i) {
        result.push_back(properties[i].extensionName);
        std::cout << "  " << result.back() << '\n';
    }
    return result;
}

void probe(const std::filesystem::path& data, const wchar_t* modelDirectory) {
    Session session;
    NVSDK_NGX_FeatureCommonInfo common{};
    if (modelDirectory) {
        common.PathListInfo.Length = 1;
        common.PathListInfo.Path = &modelDirectory;
    }
    NVSDK_NGX_FeatureDiscoveryInfo discovery{};
    discovery.SDKVersion = NVSDK_NGX_Version_API;
    discovery.FeatureID = NVSDK_NGX_Feature_RayReconstruction;
    discovery.Identifier.IdentifierType = NVSDK_NGX_Application_Identifier_Type_Project_Id;
    discovery.Identifier.v.ProjectDesc = {projectId, NVSDK_NGX_ENGINE_TYPE_CUSTOM, "0.1"};
    discovery.ApplicationDataPath = data.c_str();
    discovery.FeatureInfo = &common;

    uint32_t count = 0;
    VkExtensionProperties* extensions = nullptr;
    check(NVSDK_NGX_VULKAN_GetFeatureInstanceExtensionRequirements(&discovery, &count, &extensions),
          "RR instance requirements");
    const auto instanceNames = names(count, extensions);
    VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.pApplicationName = "Minecraft Path Tracer NGX probe";
    app.apiVersion = VK_API_VERSION_1_3;
    VkInstanceCreateInfo instanceInfo{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    instanceInfo.pApplicationInfo = &app;
    instanceInfo.enabledExtensionCount = static_cast<uint32_t>(instanceNames.size());
    instanceInfo.ppEnabledExtensionNames = instanceNames.data();
    check(vkCreateInstance(&instanceInfo, nullptr, &session.instance), "vkCreateInstance");

    check(vkEnumeratePhysicalDevices(session.instance, &count, nullptr), "enumerate device count");
    std::vector<VkPhysicalDevice> devices(count);
    check(vkEnumeratePhysicalDevices(session.instance, &count, devices.data()), "enumerate devices");
    VkPhysicalDevice physical{};
    for (auto candidate : devices) {
        VkPhysicalDeviceProperties properties{};
        vkGetPhysicalDeviceProperties(candidate, &properties);
        if (properties.vendorID != 0x10de) continue;
        NVSDK_NGX_FeatureRequirement requirement{};
        check(NVSDK_NGX_VULKAN_GetFeatureRequirements(session.instance, candidate, &discovery, &requirement),
              properties.deviceName);
        std::cout << "  RR support flags: " << requirement.FeatureSupported << '\n';
        if (requirement.FeatureSupported == NVSDK_NGX_FeatureSupportResult_Supported) {
            physical = candidate;
            break;
        }
    }
    if (!physical) throw std::runtime_error("No NVIDIA adapter advertises Ray Reconstruction");

    check(NVSDK_NGX_VULKAN_GetFeatureDeviceExtensionRequirements(session.instance, physical, &discovery,
          &count, &extensions), "RR device requirements");
    const auto deviceNames = names(count, extensions);
    vkGetPhysicalDeviceQueueFamilyProperties(physical, &count, nullptr);
    std::vector<VkQueueFamilyProperties> families(count);
    vkGetPhysicalDeviceQueueFamilyProperties(physical, &count, families.data());
    uint32_t family = 0;
    const auto queueFlags = VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT;
    while (family < count && (families[family].queueFlags & queueFlags) != queueFlags) ++family;
    if (family == count) throw std::runtime_error("No graphics/compute queue");
    const float priority = 1;
    VkDeviceQueueCreateInfo queueInfo{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
    queueInfo.queueFamilyIndex = family;
    queueInfo.queueCount = 1;
    queueInfo.pQueuePriorities = &priority;
    VkDeviceCreateInfo deviceInfo{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
    deviceInfo.queueCreateInfoCount = 1;
    deviceInfo.pQueueCreateInfos = &queueInfo;
    deviceInfo.enabledExtensionCount = static_cast<uint32_t>(deviceNames.size());
    deviceInfo.ppEnabledExtensionNames = deviceNames.data();
    check(vkCreateDevice(physical, &deviceInfo, nullptr, &session.device), "vkCreateDevice");

    check(NVSDK_NGX_VULKAN_Init_with_ProjectID(projectId, NVSDK_NGX_ENGINE_TYPE_CUSTOM, "0.1",
          data.c_str(), session.instance, physical, session.device, vkGetInstanceProcAddr, vkGetDeviceProcAddr,
          &common), "NGX init");
    session.ngx = true;
    NVSDK_NGX_Parameter* capabilities = nullptr;
    check(NVSDK_NGX_VULKAN_GetCapabilityParameters(&capabilities), "NGX capabilities");
    int available = 0;
    check(NVSDK_NGX_Parameter_GetI(capabilities, NVSDK_NGX_Parameter_SuperSamplingDenoising_Available, &available),
          "RR availability");
    if (!available) throw std::runtime_error("NGX reported Ray Reconstruction unavailable");

    check(NVSDK_NGX_VULKAN_AllocateParameters(&session.params), "RR allocate parameters");
    VkCommandPoolCreateInfo poolInfo{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    poolInfo.queueFamilyIndex = family;
    check(vkCreateCommandPool(session.device, &poolInfo, nullptr, &session.pool), "vkCreateCommandPool");
    VkCommandBufferAllocateInfo allocation{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    allocation.commandPool = session.pool;
    allocation.commandBufferCount = 1;
    VkCommandBuffer buffer{};
    check(vkAllocateCommandBuffers(session.device, &allocation, &buffer), "vkAllocateCommandBuffers");
    VkCommandBufferBeginInfo begin{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    check(vkBeginCommandBuffer(buffer, &begin), "vkBeginCommandBuffer");
    NVSDK_NGX_DLSSD_Create_Params create{};
    create.InWidth = create.InTargetWidth = 1280;
    create.InHeight = create.InTargetHeight = 720;
    create.InPerfQualityValue = NVSDK_NGX_PerfQuality_Value_DLAA;
    create.InDenoiseMode = NVSDK_NGX_DLSS_Denoise_Mode_DLUnified;
    create.InRoughnessMode = NVSDK_NGX_DLSS_Roughness_Mode_Packed;
    create.InUseHWDepth = NVSDK_NGX_DLSS_Depth_Type_Linear;
    create.InFeatureCreateFlags = NVSDK_NGX_DLSS_Feature_Flags_IsHDR | NVSDK_NGX_DLSS_Feature_Flags_MVLowRes;
    check(NGX_VULKAN_CREATE_DLSSD_EXT1(session.device, buffer, 1, 1, &session.feature, session.params, &create),
          "RR create");
    check(vkEndCommandBuffer(buffer), "vkEndCommandBuffer");
    VkQueue queue{};
    vkGetDeviceQueue(session.device, family, 0, &queue);
    VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    submit.commandBufferCount = 1;
    submit.pCommandBuffers = &buffer;
    check(vkQueueSubmit(queue, 1, &submit, VK_NULL_HANDLE), "vkQueueSubmit");
    check(vkQueueWaitIdle(queue), "vkQueueWaitIdle");
    std::cout << "Ray Reconstruction feature created and submitted. No frame evaluated.\n";
}
}

int wmain(int argc, wchar_t** argv) {
    try {
        if (argc < 2 || argc > 3) throw std::runtime_error("Usage: rr_probe <writable data directory> [model directory]");
        const auto data = std::filesystem::absolute(argv[1]);
        std::filesystem::create_directories(data);
        probe(data, argc == 3 ? argv[2] : nullptr);
        return 0;
    } catch (const std::exception& e) {
        std::cerr << e.what() << '\n';
        return 1;
    }
}
