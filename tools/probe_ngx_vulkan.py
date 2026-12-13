"""Query driver-supplied NVIDIA Ray Reconstruction support on Windows without opening a window."""

import ctypes as C
from pathlib import Path
import tempfile
import winreg


U32 = C.c_uint32
ADDRESS = C.c_void_p
NVIDIA_VENDOR = 0x10DE
NGX_API_VERSION = 0x15
RAY_RECONSTRUCTION = 13
NGX_SUCCESS = 1
PROJECT_ID = b"64fc45b3-2b89-4160-a6c5-a3ba71577762"


class Project(C.Structure):
    _fields_ = [("id", C.c_char_p), ("engine_type", U32), ("engine_version", C.c_char_p)]


class ApplicationIdentifier(C.Structure):
    # The project description is the largest member of the SDK's identifier union.
    _fields_ = [("kind", U32), ("project", Project)]


class Discovery(C.Structure):
    _fields_ = [
        ("sdk_version", U32), ("feature", U32), ("identifier", ApplicationIdentifier),
        ("application_data_path", C.c_wchar_p), ("feature_info", ADDRESS),
    ]


class Requirement(C.Structure):
    _fields_ = [("unsupported", U32), ("min_architecture", U32), ("min_os", C.c_char * 255)]


class Extension(C.Structure):
    _fields_ = [("name", C.c_char * 256), ("version", U32)]


class Application(C.Structure):
    _fields_ = [
        ("type", U32), ("next", ADDRESS), ("name", C.c_char_p), ("version", U32),
        ("engine", C.c_char_p), ("engine_version", U32), ("api_version", U32),
    ]


class Instance(C.Structure):
    _fields_ = [
        ("type", U32), ("next", ADDRESS), ("flags", U32), ("application", C.POINTER(Application)),
        ("layer_count", U32), ("layers", ADDRESS), ("extension_count", U32),
        ("extensions", C.POINTER(C.c_char_p)),
    ]


def function(library, name, return_type, *arguments):
    entry = getattr(library, name)
    entry.argtypes = arguments
    entry.restype = return_type
    return entry


def query_extensions(entry, discovery, *handles):
    count = U32()
    properties = C.POINTER(Extension)()
    result = entry(*handles, C.byref(discovery), C.byref(count), C.byref(properties))
    names = [properties[i].name for i in range(count.value)] if result == NGX_SUCCESS else []
    return result, names


def probe(ngx, vulkan, logs):
    discovery = Discovery(
        NGX_API_VERSION, RAY_RECONSTRUCTION,
        ApplicationIdentifier(1, Project(PROJECT_ID, 0, b"0.0.1")), logs, None,
    )
    extension_args = (C.POINTER(Discovery), C.POINTER(U32), C.POINTER(C.POINTER(Extension)))
    instance_extensions = function(ngx, "NVSDK_NGX_VULKAN_GetFeatureInstanceExtensionRequirements",
                                   U32, *extension_args)
    device_extensions = function(ngx, "NVSDK_NGX_VULKAN_GetFeatureDeviceExtensionRequirements",
                                 U32, ADDRESS, ADDRESS, *extension_args)
    requirement = function(ngx, "NVSDK_NGX_VULKAN_GetFeatureRequirements",
                           U32, ADDRESS, ADDRESS, C.POINTER(Discovery), C.POINTER(Requirement))
    create = function(vulkan, "vkCreateInstance", C.c_int, C.POINTER(Instance), ADDRESS, C.POINTER(ADDRESS))
    destroy = function(vulkan, "vkDestroyInstance", None, ADDRESS, ADDRESS)
    enumerate_devices = function(vulkan, "vkEnumeratePhysicalDevices", C.c_int,
                                 ADDRESS, C.POINTER(U32), C.POINTER(ADDRESS))
    device_properties = function(vulkan, "vkGetPhysicalDeviceProperties", None, ADDRESS, ADDRESS)

    result, names = query_extensions(instance_extensions, discovery)
    print(f"NGX instance extensions [0x{result:08x}]:", ", ".join(n.decode("ascii") for n in names))
    extensions = (C.c_char_p * len(names))(*names)
    application = Application(0, None, b"Path Tracer", 1, b"Path Tracer", 1, (1 << 22) | (3 << 12))
    config = Instance(1, None, 0, C.pointer(application), 0, None, len(names), extensions)
    instance = ADDRESS()
    result = create(C.byref(config), None, C.byref(instance))
    if result != 0:
        raise RuntimeError(f"vkCreateInstance returned {result}")
    try:
        count = U32()
        result = enumerate_devices(instance, C.byref(count), None)
        if result != 0:
            raise RuntimeError(f"vkEnumeratePhysicalDevices returned {result}")
        devices = (ADDRESS * count.value)()
        result = enumerate_devices(instance, C.byref(count), devices)
        if result != 0:
            raise RuntimeError(f"vkEnumeratePhysicalDevices returned {result}")
        found_nvidia = False
        for device in devices:
            # VkPhysicalDeviceProperties has a fixed prefix and a larger limits tail.
            properties = (C.c_uint64 * 512)()
            device_properties(device, properties)
            if U32.from_buffer(properties, 8).value != NVIDIA_VENDOR:
                continue
            found_nvidia = True
            name = C.string_at(C.addressof(properties) + 20, 256).split(b"\0", 1)[0].decode("utf-8")
            support = Requirement()
            result = requirement(instance, device, C.byref(discovery), C.byref(support))
            mask = f"0x{support.unsupported:x}" if result == NGX_SUCCESS else "unknown"
            print(f"{name}: Ray Reconstruction requirements [0x{result:08x}], unsupported mask {mask}")
            result, names = query_extensions(device_extensions, discovery, instance, device)
            print(f"NGX device extensions [0x{result:08x}]:", ", ".join(n.decode("ascii") for n in names))
        if not found_nvidia:
            print("No NVIDIA Vulkan physical device found.")
    finally:
        destroy(instance, None)


def main():
    key_name = r"SOFTWARE\NVIDIA Corporation\Global\NGXCore"
    with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, key_name, access=winreg.KEY_READ | winreg.KEY_WOW64_64KEY) as key:
        path = Path(winreg.QueryValueEx(key, "FullPath")[0])
    ngx = C.CDLL(str(path / "_nvngx.dll"))
    vulkan = C.WinDLL("vulkan-1.dll", winmode=0x800)  # LOAD_LIBRARY_SEARCH_SYSTEM32
    with tempfile.TemporaryDirectory(prefix="pathtracer-ngx-") as logs:
        probe(ngx, vulkan, logs)


if __name__ == "__main__":
    try:
        main()
    except (OSError, AttributeError, RuntimeError) as error:
        raise SystemExit(f"NGX Vulkan probe failed: {error}") from None
