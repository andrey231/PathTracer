# LuxelWave · 0.1.0-beta.8 | VOLT · 0.2.3

## Установка

Клиентский мод для Minecraft Java Edition 26.3. Проверенная конфигурация — Windows x64, Java 25, Fabric Loader 0.20.1, Fabric API 0.168.0+26.3, NVIDIA GeForce RTX 5090. Требуется NVIDIA RTX с поддержкой Vulkan Ray Query. При установленном Iris трассировка отключается. Совместимость с другими модами рендеринга не проверена.

1. Создайте профиль Fabric для 26.3 и установите Fabric API для этой версии. Закройте игру. Удалите из папки mods предыдущую версию LuxelWave или Path Tracer, если она есть.
2. Скопируйте LuxelWave-0.1.0-beta.8.jar в mods игрового профиля. На сервер мод устанавливать не нужно.
3. По желанию положите VOLT-0.2.3.zip в shaderpacks/ того же профиля. При обновлении перенесите ZIP из старой подпапки pathtracer в shaderpacks/. Оставьте ZIP упакованным. Папка resourcepacks предназначена для обычных текстур, включая LabPBR.
4. Запустите игру с графическим бэкендом Vulkan. При необходимости добавьте --graphicsBackend vulkan в аргументы игры. Дождитесь компиляции шейдеров на экране загрузки.
5. По умолчанию используется встроенный шейдер. Для VOLT откройте «Настройки → Шейдерпаки», выберите VOLT и нажмите «Готово».

F7 переключает трассировку, F8 перезагружает шейдер. Если частота кадров низкая, уменьшите дальность прорисовки и число диффузных лучей. При проблемах с NVIDIA Ray Reconstruction выберите встроенный денойзер. HDR требует совместимого дисплея и включённого HDR в Windows. Для сброса настроек закройте игру и переименуйте config/pathtracer.json. К отчёту об ошибке приложите модель GPU, версию драйвера, список модов и относящиеся к сбою строки logs/latest.log без личных данных.

## Installation

Client only. Use Minecraft Java Edition 26.3 with Java 25, Fabric Loader 0.20.1 and Fabric API 0.168.0+26.3. Tested on Windows x64 and a GeForce RTX 5090. Requires an NVIDIA RTX GPU with Vulkan ray queries. Iris disables tracing. Other rendering mods are untested.

1. Close the game. Remove any older Path Tracer or LuxelWave JAR. Install Fabric API and one copy of LuxelWave-0.1.0-beta.8.jar in the profile's mods folder.
2. Optionally copy VOLT-0.2.3.zip into shaderpacks/ without extracting it. When upgrading, move the ZIP from the old pathtracer subfolder into shaderpacks/. LabPBR textures go in resourcepacks separately.
3. Use Vulkan. If necessary add --graphicsBackend vulkan to the game arguments. Allow shader compilation to finish at startup.
4. The built-in pack is selected initially. Choose Options → Shader Packs → VOLT → Done to switch.

F7 toggles tracing. F8 reloads the pack. Reduce render distance and diffuse rays to improve performance. Switch to the built-in denoiser if NVIDIA Ray Reconstruction fails. HDR requires a compatible display and Windows HDR. To reset settings, close the game and rename config/pathtracer.json.

## Credits and distribution

[LuxelWave source code](https://github.com/andrey231/PathTracer) and [VOLT source code](https://github.com/andrey231/VOLT) are available under the [Mozilla Public License 2.0](https://www.mozilla.org/MPL/2.0/). The license is included in the mod JAR at `META-INF/LICENSE` and in the shader pack ZIP at `LICENSE`.

ACES 2.0 output LUTs baked using OpenColorIO 2.5.1 and the CG configuration v4.0.0. NVIDIA NGX components are loaded from the installed driver where available. No game files, reference footage, NVIDIA binaries or Fabric dependencies are included.

Unofficial Minecraft mod. Not approved by or associated with Mojang or Microsoft.
