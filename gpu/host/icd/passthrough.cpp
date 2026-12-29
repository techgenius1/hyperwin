// Passthrough wrapper with PowerVR D-Series compatibility hooks (DWM shadows, blending, TBDR, cross-process sync).
// Inert on non-PowerVR GPUs; disable on PowerVR with `setprop debug.hwgpu.pvr_compat 0`.
#include "wrap.h"

#include <dlfcn.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <algorithm>
#include <mutex>
#include <string>
#include <unordered_map>
#include <unordered_set>
#include <vector>

#ifdef __ANDROID__
#include <android/log.h>
#include <sys/system_properties.h>
#define PVR_LOG(...) __android_log_print(ANDROID_LOG_INFO, "hwgpu-icd", __VA_ARGS__)
#else
#define PVR_LOG(...) ((void)0)
#endif

namespace {

struct CmdBlendState {
    VkDevice dev = VK_NULL_HANDLE;
    bool set = false;
    float c[4] = {};
};

std::mutex g_pvr_lock;
std::unordered_map<VkPhysicalDevice, bool> g_is_pvr;
std::unordered_map<VkDevice, bool> g_dev_is_pvr;
std::unordered_map<VkCommandBuffer, CmdBlendState> g_cmd_blend;

bool pvr_compat_enabled() {
#ifdef __ANDROID__
    static int enabled = -1;
    if (enabled < 0) {
        char v[PROP_VALUE_MAX] = "";
        __system_property_get("debug.hwgpu.pvr_compat", v);
        enabled = (v[0] == '0') ? 0 : 1;
    }
    return enabled != 0;
#else
    return true;
#endif
}

bool pvr_diag_enabled() {
#ifdef __ANDROID__
    static int enabled = -1;
    if (enabled < 0) {
        char v[PROP_VALUE_MAX] = "";
        __system_property_get("debug.hwgpu.pvr_diag", v);
        enabled = (v[0] == '1') ? 1 : 0;
    }
    return enabled != 0;
#else
    return false;
#endif
}

std::mutex g_diag_lock;
std::unordered_set<std::string> g_diag_seen;

void diag_log(const char* fmt, ...) {
    if (!pvr_diag_enabled()) return;
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    {
        std::lock_guard<std::mutex> l(g_diag_lock);
        if (g_diag_seen.size() >= 200) return;
        if (!g_diag_seen.insert(buf).second) return;
    }
    PVR_LOG("DIAG %s", buf);
}

bool is_powervr(VkPhysicalDevice pd) {
    if (!pd || !pvr_compat_enabled()) return false;
    {
        std::lock_guard<std::mutex> l(g_pvr_lock);
        auto it = g_is_pvr.find(pd);
        if (it != g_is_pvr.end()) return it->second;
    }
    VkInstance inst = wrap::instance_of(pd);
    bool pvr = false;
    if (inst) {
        VkPhysicalDeviceProperties props{};
        NEXT_I(inst, vkGetPhysicalDeviceProperties)(pd, &props);
        if (props.vendorID == 0x1010) {
            pvr = true;
        } else if (auto get2 = NEXT_I(inst, vkGetPhysicalDeviceProperties2)) {
            VkPhysicalDeviceDriverProperties drv{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES};
            VkPhysicalDeviceProperties2 p2{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, &drv};
            get2(pd, &p2);
            pvr = (drv.driverID == VK_DRIVER_ID_IMAGINATION_PROPRIETARY);
        }
    }
    std::lock_guard<std::mutex> l(g_pvr_lock);
    g_is_pvr[pd] = pvr;
    return pvr;
}

bool is_pvr_device(VkDevice dev) {
    if (!dev) return false;
    std::lock_guard<std::mutex> l(g_pvr_lock);
    auto it = g_dev_is_pvr.find(dev);
    return it != g_dev_is_pvr.end() && it->second;
}

bool is_hidden_pvr_ext(const char* name) {
    static const char* const kHide[] = {
        "VK_EXT_extended_dynamic_state",
        "VK_EXT_extended_dynamic_state2",
        "VK_EXT_extended_dynamic_state3",
        "VK_EXT_graphics_pipeline_library",
        "VK_KHR_pipeline_library",
        "VK_EXT_shader_object",
        "VK_EXT_custom_border_color",
        "VK_EXT_border_color_swizzle",
        "VK_EXT_color_write_enable",
        "VK_KHR_load_store_op_none",
        "VK_EXT_load_store_op_none",
        "VK_KHR_dynamic_rendering_local_read",
        "VK_KHR_push_descriptor",
        "VK_KHR_shader_float_controls",
        "VK_KHR_shader_float_controls2",
        "VK_EXT_shader_demote_to_helper_invocation",
        "VK_EXT_hdr_metadata",
        "VK_EXT_swapchain_maintenance1",
        "VK_KHR_fragment_shading_rate",
        "VK_EXT_fragment_shading_rate",
    };
    for (const char* h : kHide)
        if (!strcmp(name, h)) return true;
    return false;
}

void scrub_pvr_features(void* pNext) {
    for (auto* s = static_cast<VkBaseOutStructure*>(pNext); s; s = s->pNext) {
        switch (s->sType) {
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTENDED_DYNAMIC_STATE_FEATURES_EXT:
            reinterpret_cast<VkPhysicalDeviceExtendedDynamicStateFeaturesEXT*>(s)->extendedDynamicState = VK_FALSE;
            break;
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTENDED_DYNAMIC_STATE_2_FEATURES_EXT: {
            auto* f = reinterpret_cast<VkPhysicalDeviceExtendedDynamicState2FeaturesEXT*>(s);
            f->extendedDynamicState2 = VK_FALSE;
            f->extendedDynamicState2LogicOp = VK_FALSE;
            f->extendedDynamicState2PatchControlPoints = VK_FALSE;
            break;
        }
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTENDED_DYNAMIC_STATE_3_FEATURES_EXT: {
            auto* f = reinterpret_cast<VkPhysicalDeviceExtendedDynamicState3FeaturesEXT*>(s);
            constexpr size_t off = offsetof(VkPhysicalDeviceExtendedDynamicState3FeaturesEXT, extendedDynamicState3TessellationDomainOrigin);
            memset(reinterpret_cast<char*>(f) + off, 0, sizeof(*f) - off);
            break;
        }
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_CUSTOM_BORDER_COLOR_FEATURES_EXT: {
            auto* f = reinterpret_cast<VkPhysicalDeviceCustomBorderColorFeaturesEXT*>(s);
            f->customBorderColors = VK_FALSE;
            f->customBorderColorWithoutFormat = VK_FALSE;
            break;
        }
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_BORDER_COLOR_SWIZZLE_FEATURES_EXT: {
            auto* f = reinterpret_cast<VkPhysicalDeviceBorderColorSwizzleFeaturesEXT*>(s);
            f->borderColorSwizzle = VK_FALSE;
            f->borderColorSwizzleFromImage = VK_FALSE;
            break;
        }
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_COLOR_WRITE_ENABLE_FEATURES_EXT:
            reinterpret_cast<VkPhysicalDeviceColorWriteEnableFeaturesEXT*>(s)->colorWriteEnable = VK_FALSE;
            break;
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_GRAPHICS_PIPELINE_LIBRARY_FEATURES_EXT:
            reinterpret_cast<VkPhysicalDeviceGraphicsPipelineLibraryFeaturesEXT*>(s)->graphicsPipelineLibrary = VK_FALSE;
            break;
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FRAGMENT_SHADING_RATE_FEATURES_KHR: {
            auto* f = reinterpret_cast<VkPhysicalDeviceFragmentShadingRateFeaturesKHR*>(s);
            f->pipelineFragmentShadingRate = VK_FALSE;
            f->primitiveFragmentShadingRate = VK_FALSE;
            f->attachmentFragmentShadingRate = VK_FALSE;
            break;
        }
#ifdef VK_KHR_dynamic_rendering_local_read
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DYNAMIC_RENDERING_LOCAL_READ_FEATURES_KHR:
            reinterpret_cast<VkPhysicalDeviceDynamicRenderingLocalReadFeaturesKHR*>(s)->dynamicRenderingLocalRead = VK_FALSE;
            break;
#endif
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_DEMOTE_TO_HELPER_INVOCATION_FEATURES:
            reinterpret_cast<VkPhysicalDeviceShaderDemoteToHelperInvocationFeatures*>(s)->shaderDemoteToHelperInvocation = VK_FALSE;
            break;
        case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES:
            reinterpret_cast<VkPhysicalDeviceVulkan13Features*>(s)->shaderDemoteToHelperInvocation = VK_FALSE;
            break;
        default:
            break;
        }
    }
}

VKAPI_ATTR VkResult VKAPI_CALL enumerate_device_extensions(VkPhysicalDevice pd, const char* layer, uint32_t* count,
                                                           VkExtensionProperties* props) {
    auto real = NEXT_I(wrap::instance_of(pd), vkEnumerateDeviceExtensionProperties);
    if (layer || !is_powervr(pd)) return real(pd, layer, count, props);
    uint32_t n = 0;
    VkResult r = real(pd, nullptr, &n, nullptr);
    if (r != VK_SUCCESS) return r;
    std::vector<VkExtensionProperties> all(n);
    r = real(pd, nullptr, &n, all.data());
    if (r != VK_SUCCESS && r != VK_INCOMPLETE) return r;
    all.resize(n);
    all.erase(std::remove_if(all.begin(), all.end(),
                             [](const VkExtensionProperties& e) { return is_hidden_pvr_ext(e.extensionName); }),
              all.end());
    if (!props) {
        *count = uint32_t(all.size());
        return VK_SUCCESS;
    }
    uint32_t give = std::min<uint32_t>(*count, uint32_t(all.size()));
    std::copy(all.begin(), all.begin() + give, props);
    *count = give;
    return give < all.size() ? VK_INCOMPLETE : VK_SUCCESS;
}

VKAPI_ATTR void VKAPI_CALL get_features(VkPhysicalDevice pd, VkPhysicalDeviceFeatures* f) {
    NEXT_I(wrap::instance_of(pd), vkGetPhysicalDeviceFeatures)(pd, f);
}

VKAPI_ATTR void VKAPI_CALL get_features2(VkPhysicalDevice pd, VkPhysicalDeviceFeatures2* f) {
    NEXT_I(wrap::instance_of(pd), vkGetPhysicalDeviceFeatures2)(pd, f);
    if (is_powervr(pd)) scrub_pvr_features(f->pNext);
}

// Guard PowerVR TBDR from discarding prior contents when loadOp is DONT_CARE on preserved images.
VKAPI_ATTR VkResult VKAPI_CALL create_render_pass(VkDevice dev, const VkRenderPassCreateInfo* info,
                                                  const VkAllocationCallbacks* alloc, VkRenderPass* out) {
    auto real = NEXT_D(dev, vkCreateRenderPass);
    if (!is_pvr_device(dev) || !info || !info->attachmentCount || !info->pAttachments)
        return real(dev, info, alloc, out);
    bool patched = false;
    std::vector<VkAttachmentDescription> atts(info->pAttachments, info->pAttachments + info->attachmentCount);
    for (auto& a : atts) {
        if (a.loadOp == VK_ATTACHMENT_LOAD_OP_DONT_CARE && a.initialLayout != VK_IMAGE_LAYOUT_UNDEFINED) {
            a.loadOp = VK_ATTACHMENT_LOAD_OP_LOAD;
            patched = true;
        }
        diag_log("RP fmt=%d load=%d store=%d init=%d final=%d deps=%u",
                 int(a.format), int(a.loadOp), int(a.storeOp), int(a.initialLayout), int(a.finalLayout),
                 unsigned(info->dependencyCount));
    }
    if (!patched) return real(dev, info, alloc, out);
    VkRenderPassCreateInfo copy = *info;
    copy.pAttachments = atts.data();
    return real(dev, &copy, alloc, out);
}

VkResult create_render_pass2_with(PFN_vkCreateRenderPass2 real, VkDevice dev, const VkRenderPassCreateInfo2* info,
                                 const VkAllocationCallbacks* alloc, VkRenderPass* out) {
    if (!is_pvr_device(dev) || !info || !info->attachmentCount || !info->pAttachments)
        return real(dev, info, alloc, out);
    bool patched = false;
    std::vector<VkAttachmentDescription2> atts(info->pAttachments, info->pAttachments + info->attachmentCount);
    for (auto& a : atts) {
        if (a.loadOp == VK_ATTACHMENT_LOAD_OP_DONT_CARE && a.initialLayout != VK_IMAGE_LAYOUT_UNDEFINED) {
            a.loadOp = VK_ATTACHMENT_LOAD_OP_LOAD;
            patched = true;
        }
        diag_log("RP2 fmt=%d load=%d store=%d init=%d final=%d deps=%u",
                 int(a.format), int(a.loadOp), int(a.storeOp), int(a.initialLayout), int(a.finalLayout),
                 unsigned(info->dependencyCount));
    }
    if (!patched) return real(dev, info, alloc, out);
    VkRenderPassCreateInfo2 copy = *info;
    copy.pAttachments = atts.data();
    return real(dev, &copy, alloc, out);
}

VKAPI_ATTR VkResult VKAPI_CALL create_render_pass2(VkDevice dev, const VkRenderPassCreateInfo2* info,
                                                   const VkAllocationCallbacks* alloc, VkRenderPass* out) {
    return create_render_pass2_with(NEXT_D(dev, vkCreateRenderPass2), dev, info, alloc, out);
}

VKAPI_ATTR VkResult VKAPI_CALL create_render_pass2_khr(VkDevice dev, const VkRenderPassCreateInfo2* info,
                                                       const VkAllocationCallbacks* alloc, VkRenderPass* out) {
    return create_render_pass2_with(NEXT_D(dev, vkCreateRenderPass2KHR), dev, info, alloc, out);
}

void clear_cmd_blend(VkCommandBuffer cmd) {
    std::lock_guard<std::mutex> l(g_pvr_lock);
    g_cmd_blend.erase(cmd);
}

void replay_cmd_blend(VkDevice dev, VkCommandBuffer cmd) {
    if (!is_pvr_device(dev)) return;
    CmdBlendState st{};
    {
        std::lock_guard<std::mutex> l(g_pvr_lock);
        auto it = g_cmd_blend.find(cmd);
        if (it == g_cmd_blend.end() || !it->second.set) return;
        st = it->second;
    }
    if (auto set_fn = NEXT_D(dev, vkCmdSetBlendConstants)) set_fn(cmd, st.c);
}

VKAPI_ATTR VkResult VKAPI_CALL begin_command_buffer(VkCommandBuffer cmd, const VkCommandBufferBeginInfo* info) {
    clear_cmd_blend(cmd);
    return NEXT_D(wrap::device_of(cmd), vkBeginCommandBuffer)(cmd, info);
}

VKAPI_ATTR VkResult VKAPI_CALL reset_command_buffer(VkCommandBuffer cmd, VkCommandBufferResetFlags flags) {
    clear_cmd_blend(cmd);
    return NEXT_D(wrap::device_of(cmd), vkResetCommandBuffer)(cmd, flags);
}

VKAPI_ATTR void VKAPI_CALL cmd_set_blend_constants(VkCommandBuffer cmd, const float blendConstants[4]) {
    VkDevice dev = wrap::device_of(cmd);
    if (is_pvr_device(dev) && blendConstants) {
        std::lock_guard<std::mutex> l(g_pvr_lock);
        CmdBlendState& st = g_cmd_blend[cmd];
        st.dev = dev;
        st.set = true;
        memcpy(st.c, blendConstants, sizeof(st.c));
    }
    NEXT_D(dev, vkCmdSetBlendConstants)(cmd, blendConstants);
}

VKAPI_ATTR void VKAPI_CALL cmd_bind_pipeline(VkCommandBuffer cmd, VkPipelineBindPoint bindPoint, VkPipeline pipeline) {
    VkDevice dev = wrap::device_of(cmd);
    NEXT_D(dev, vkCmdBindPipeline)(cmd, bindPoint, pipeline);
    if (bindPoint == VK_PIPELINE_BIND_POINT_GRAPHICS) replay_cmd_blend(dev, cmd);
}

VKAPI_ATTR void VKAPI_CALL cmd_begin_render_pass(VkCommandBuffer cmd, const VkRenderPassBeginInfo* info, VkSubpassContents contents) {
    VkDevice dev = wrap::device_of(cmd);
    NEXT_D(dev, vkCmdBeginRenderPass)(cmd, info, contents);
    replay_cmd_blend(dev, cmd);
}

VKAPI_ATTR void VKAPI_CALL cmd_begin_render_pass2(VkCommandBuffer cmd, const VkRenderPassBeginInfo* rp, const VkSubpassBeginInfo* sub) {
    VkDevice dev = wrap::device_of(cmd);
    NEXT_D(dev, vkCmdBeginRenderPass2)(cmd, rp, sub);
    replay_cmd_blend(dev, cmd);
}

VKAPI_ATTR void VKAPI_CALL cmd_begin_render_pass2_khr(VkCommandBuffer cmd, const VkRenderPassBeginInfo* rp, const VkSubpassBeginInfo* sub) {
    VkDevice dev = wrap::device_of(cmd);
    NEXT_D(dev, vkCmdBeginRenderPass2KHR)(cmd, rp, sub);
    replay_cmd_blend(dev, cmd);
}

using WaitGameFramesFn = void (*)(uint32_t);
WaitGameFramesFn wait_game_frames_fn() {
    static WaitGameFramesFn fn = []() -> WaitGameFramesFn {
        void* host = dlopen("libhwgpu.so", RTLD_NOW | RTLD_NOLOAD);
        return host ? reinterpret_cast<WaitGameFramesFn>(dlsym(host, "hwgpu_host_wait_game_frames")) : nullptr;
    }();
    return fn;
}

bool is_desktop_role() {
    static const bool desktop = []() {
        const char* role = getenv("HWGPU_ROLE");
        return !role || strcmp(role, "games") != 0;
    }();
    return desktop;
}

std::mutex g_pvr_submit_lock;
VkDevice g_last_submit_dev = VK_NULL_HANDLE;
VkQueue g_last_submit_queue = VK_NULL_HANDLE;

void prepare_pvr_submit(VkDevice dev, uint32_t submitCount) {
    if (!submitCount || !is_pvr_device(dev)) return;
    if (is_desktop_role()) {
        if (auto wait_fn = wait_game_frames_fn()) wait_fn(60);
    }
    VkDevice prev_dev = VK_NULL_HANDLE;
    VkQueue prev_q = VK_NULL_HANDLE;
    {
        std::lock_guard<std::mutex> l(g_pvr_submit_lock);
        if (g_last_submit_dev && g_last_submit_dev != dev && g_last_submit_queue) {
            prev_dev = g_last_submit_dev;
            prev_q = g_last_submit_queue;
        }
    }
    if (prev_dev && prev_q) {
        if (auto wait_idle = NEXT_D(prev_dev, vkQueueWaitIdle)) wait_idle(prev_q);
    }
}

void note_pvr_submit(VkDevice dev, VkQueue queue, uint32_t submitCount, VkResult r) {
    if (r == VK_SUCCESS && submitCount > 0 && is_pvr_device(dev)) {
        std::lock_guard<std::mutex> l(g_pvr_submit_lock);
        g_last_submit_dev = dev;
        g_last_submit_queue = queue;
    }
}

VKAPI_ATTR VkResult VKAPI_CALL queue_submit(VkQueue queue, uint32_t submitCount, const VkSubmitInfo* submits, VkFence fence) {
    VkDevice dev = wrap::device_of(queue);
    prepare_pvr_submit(dev, submitCount);
    VkResult r = NEXT_D(dev, vkQueueSubmit)(queue, submitCount, submits, fence);
    note_pvr_submit(dev, queue, submitCount, r);
    return r;
}

VKAPI_ATTR VkResult VKAPI_CALL queue_submit2(VkQueue queue, uint32_t submitCount, const VkSubmitInfo2* submits, VkFence fence) {
    VkDevice dev = wrap::device_of(queue);
    prepare_pvr_submit(dev, submitCount);
    VkResult r = NEXT_D(dev, vkQueueSubmit2)(queue, submitCount, submits, fence);
    note_pvr_submit(dev, queue, submitCount, r);
    return r;
}

VKAPI_ATTR VkResult VKAPI_CALL queue_submit2_khr(VkQueue queue, uint32_t submitCount, const VkSubmitInfo2* submits, VkFence fence) {
    VkDevice dev = wrap::device_of(queue);
    prepare_pvr_submit(dev, submitCount);
    VkResult r = NEXT_D(dev, vkQueueSubmit2KHR)(queue, submitCount, submits, fence);
    note_pvr_submit(dev, queue, submitCount, r);
    return r;
}

VKAPI_ATTR VkResult VKAPI_CALL create_image(VkDevice dev, const VkImageCreateInfo* info,
                                            const VkAllocationCallbacks* alloc, VkImage* out) {
    if (info && is_pvr_device(dev)) {
        diag_log("IMG fmt=%d usage=0x%x flags=0x%x tiling=%d samples=%u",
                 int(info->format), unsigned(info->usage), unsigned(info->flags),
                 int(info->tiling), unsigned(info->samples));
    }
    return NEXT_D(dev, vkCreateImage)(dev, info, alloc, out);
}

VKAPI_ATTR VkResult VKAPI_CALL create_image_view(VkDevice dev, const VkImageViewCreateInfo* info,
                                                 const VkAllocationCallbacks* alloc, VkImageView* out) {
    if (info && is_pvr_device(dev)) {
        diag_log("VIEW fmt=%d type=%d swz=(%d,%d,%d,%d)",
                 int(info->format), int(info->viewType), int(info->components.r), int(info->components.g),
                 int(info->components.b), int(info->components.a));
    }
    return NEXT_D(dev, vkCreateImageView)(dev, info, alloc, out);
}

VKAPI_ATTR VkResult VKAPI_CALL create_sampler(VkDevice dev, const VkSamplerCreateInfo* info,
                                              const VkAllocationCallbacks* alloc, VkSampler* out) {
    if (info && is_pvr_device(dev)) {
        diag_log("SAMP mag=%d min=%d mip=%d addr=(%d,%d) border=%d aniso=%d",
                 int(info->magFilter), int(info->minFilter), int(info->mipmapMode),
                 int(info->addressModeU), int(info->addressModeV), int(info->borderColor),
                 int(info->anisotropyEnable));
    }
    return NEXT_D(dev, vkCreateSampler)(dev, info, alloc, out);
}

VKAPI_ATTR VkResult VKAPI_CALL create_graphics_pipelines(VkDevice dev, VkPipelineCache cache, uint32_t n,
                                                         const VkGraphicsPipelineCreateInfo* infos,
                                                         const VkAllocationCallbacks* alloc, VkPipeline* out) {
    if (infos && is_pvr_device(dev) && pvr_diag_enabled()) {
        for (uint32_t i = 0; i < n; i++) {
            uint32_t dyn = 0;
            if (infos[i].pDynamicState) {
                for (uint32_t d = 0; d < infos[i].pDynamicState->dynamicStateCount; d++) {
                    uint32_t st = uint32_t(infos[i].pDynamicState->pDynamicStates[d]);
                    if (st < 32) dyn |= (1u << st);
                }
            }
            const auto* cb = infos[i].pColorBlendState;
            if (cb && cb->attachmentCount && cb->pAttachments) {
                for (uint32_t a = 0; a < cb->attachmentCount; a++) {
                    const auto& att = cb->pAttachments[a];
                    diag_log("PIPE blend=%d srcC=%d dstC=%d opC=%d srcA=%d dstA=%d opA=%d mask=0x%x logic=%d dyn=0x%x",
                             int(att.blendEnable), int(att.srcColorBlendFactor), int(att.dstColorBlendFactor),
                             int(att.colorBlendOp), int(att.srcAlphaBlendFactor), int(att.dstAlphaBlendFactor),
                             int(att.alphaBlendOp), unsigned(att.colorWriteMask),
                             int(cb->logicOpEnable ? cb->logicOp : -1), dyn);
                }
            }
        }
    }
    return NEXT_D(dev, vkCreateGraphicsPipelines)(dev, cache, n, infos, alloc, out);
}

}  // namespace

namespace wrap {

void patch_device_create(VkPhysicalDevice pd, VkDeviceCreateInfo* info) {
    if (!is_powervr(pd)) return;
    static bool logged = false;
    if (!logged) {
        logged = true;
        PVR_LOG("PowerVR D-Series desktop compatibility hooks active");
    }
    static thread_local std::vector<const char*> names;
    names.clear();
    for (uint32_t i = 0; i < info->enabledExtensionCount; i++) {
        const char* ext = info->ppEnabledExtensionNames[i];
        if (!is_hidden_pvr_ext(ext)) names.push_back(ext);
    }
    info->enabledExtensionCount = uint32_t(names.size());
    info->ppEnabledExtensionNames = names.data();
    scrub_pvr_features(const_cast<void*>(info->pNext));
    if (pvr_diag_enabled()) {
        std::string exts;
        for (uint32_t i = 0; i < info->enabledExtensionCount; i++) {
            if (i) exts += ',';
            exts += info->ppEnabledExtensionNames[i];
        }
        diag_log("DEV_EXTS: %s", exts.c_str());
        const VkPhysicalDeviceFeatures* f = info->pEnabledFeatures;
        if (!f) {
            for (auto* s = static_cast<const VkBaseInStructure*>(info->pNext); s; s = s->pNext) {
                if (s->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2) {
                    f = &reinterpret_cast<const VkPhysicalDeviceFeatures2*>(s)->features;
                    break;
                }
            }
        }
        if (f) {
            diag_log("DEV_FEATS dualSrc=%u indep=%u logicOp=%u clip=%u robust=%u",
                     f->dualSrcBlend, f->independentBlend, f->logicOp, f->shaderClipDistance, f->robustBufferAccess);
        }
    }
}

void on_device(VkPhysicalDevice pd, VkDevice dev, const VkDeviceCreateInfo*) {
    const bool pvr = is_powervr(pd);
    std::lock_guard<std::mutex> l(g_pvr_lock);
    g_dev_is_pvr[dev] = pvr;
}

void on_device_destroy(VkDevice dev) {
    {
        std::lock_guard<std::mutex> sl(g_pvr_submit_lock);
        if (g_last_submit_dev == dev) {
            g_last_submit_dev = VK_NULL_HANDLE;
            g_last_submit_queue = VK_NULL_HANDLE;
        }
    }
    std::lock_guard<std::mutex> l(g_pvr_lock);
    g_dev_is_pvr.erase(dev);
    for (auto it = g_cmd_blend.begin(); it != g_cmd_blend.end();) {
        it = (it->second.dev == dev) ? g_cmd_blend.erase(it) : ++it;
    }
}

const Hook* hooks() {
    static const Hook table[] = {
        {"vkEnumerateDeviceExtensionProperties", reinterpret_cast<PFN_vkVoidFunction>(enumerate_device_extensions)},
        {"vkGetPhysicalDeviceFeatures", reinterpret_cast<PFN_vkVoidFunction>(get_features)},
        {"vkGetPhysicalDeviceFeatures2", reinterpret_cast<PFN_vkVoidFunction>(get_features2)},
        {"vkGetPhysicalDeviceFeatures2KHR", reinterpret_cast<PFN_vkVoidFunction>(get_features2)},
        {"vkCreateImage", reinterpret_cast<PFN_vkVoidFunction>(create_image)},
        {"vkCreateImageView", reinterpret_cast<PFN_vkVoidFunction>(create_image_view)},
        {"vkCreateSampler", reinterpret_cast<PFN_vkVoidFunction>(create_sampler)},
        {"vkCreateGraphicsPipelines", reinterpret_cast<PFN_vkVoidFunction>(create_graphics_pipelines)},
        {"vkCreateRenderPass", reinterpret_cast<PFN_vkVoidFunction>(create_render_pass)},
        {"vkCreateRenderPass2", reinterpret_cast<PFN_vkVoidFunction>(create_render_pass2)},
        {"vkCreateRenderPass2KHR", reinterpret_cast<PFN_vkVoidFunction>(create_render_pass2_khr)},
        {"vkBeginCommandBuffer", reinterpret_cast<PFN_vkVoidFunction>(begin_command_buffer)},
        {"vkResetCommandBuffer", reinterpret_cast<PFN_vkVoidFunction>(reset_command_buffer)},
        {"vkCmdSetBlendConstants", reinterpret_cast<PFN_vkVoidFunction>(cmd_set_blend_constants)},
        {"vkCmdBindPipeline", reinterpret_cast<PFN_vkVoidFunction>(cmd_bind_pipeline)},
        {"vkCmdBeginRenderPass", reinterpret_cast<PFN_vkVoidFunction>(cmd_begin_render_pass)},
        {"vkCmdBeginRenderPass2", reinterpret_cast<PFN_vkVoidFunction>(cmd_begin_render_pass2)},
        {"vkCmdBeginRenderPass2KHR", reinterpret_cast<PFN_vkVoidFunction>(cmd_begin_render_pass2_khr)},
        {"vkQueueSubmit", reinterpret_cast<PFN_vkVoidFunction>(queue_submit)},
        {"vkQueueSubmit2", reinterpret_cast<PFN_vkVoidFunction>(queue_submit2)},
        {"vkQueueSubmit2KHR", reinterpret_cast<PFN_vkVoidFunction>(queue_submit2_khr)},
        {nullptr, nullptr},
    };
    return table;
}

}  // namespace wrap
