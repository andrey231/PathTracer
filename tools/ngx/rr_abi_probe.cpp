// Source-correlated listing helper: shows how the SDK shim reaches the
// NGX_Parameter object for each accessor. Build with /FAcs, read rr_abi_probe.cod.
#include "nvsdk_ngx_params.h"

extern "C" void abi_set_ui(NVSDK_NGX_Parameter* p, const char* n, unsigned v) { NVSDK_NGX_Parameter_SetUI(p, n, v); }
extern "C" void abi_set_i(NVSDK_NGX_Parameter* p, const char* n, int v) { NVSDK_NGX_Parameter_SetI(p, n, v); }
extern "C" void abi_set_f(NVSDK_NGX_Parameter* p, const char* n, float v) { NVSDK_NGX_Parameter_SetF(p, n, v); }
extern "C" void abi_set_vp(NVSDK_NGX_Parameter* p, const char* n, void* v) { NVSDK_NGX_Parameter_SetVoidPointer(p, n, v); }
extern "C" void abi_set_ull(NVSDK_NGX_Parameter* p, const char* n, unsigned long long v) { NVSDK_NGX_Parameter_SetULL(p, n, v); }
extern "C" NVSDK_NGX_Result abi_get_i(NVSDK_NGX_Parameter* p, const char* n, int* v) { return NVSDK_NGX_Parameter_GetI(p, n, v); }
extern "C" NVSDK_NGX_Result abi_get_f(NVSDK_NGX_Parameter* p, const char* n, float* v) { return NVSDK_NGX_Parameter_GetF(p, n, v); }
