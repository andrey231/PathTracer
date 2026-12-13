# Path Tracer (Minecraft Java, Vulkan, Fabric)

Мод трассировки пути для Minecraft Java 26.3 на Vulkan-бэкенде. [Установка и ограничения бета-версии](docs/RELEASE.md).
Требования и архитектура: [docs/Архитектура и требования мода трассировки пути.md](docs/Архитектура%20и%20требования%20мода%20трассировки%20пути.md).

## Сборка с VOLT

[Шейдерпак VOLT](https://github.com/andrey231/VOLT) подключён как отдельный репозиторий. Для сборки только мода достаточно Gradle Wrapper и JDK 25. Для полного комплекта с VOLT выполните из корня проекта:

```powershell
git submodule update --init --recursive
python tools/release.py
```

Готовые файлы появятся в `build/public/`. Для запуска клиента из исходников используется тестовый Agent Bridge. В релизный JAR он не входит.

## Среда

| Компонент | Версия |
|---|---|
| JDK | Temurin 25 (`JAVA_HOME`) |
| Minecraft | 26.3 (Vulkan-бэкенд `com.mojang.renderpearl`) |
| Fabric Loader / API / Loom | 0.20.1 / 0.168.0+26.3 / 1.19 |
| LWJGL (vulkan, vma, shaderc) | 3.4.3 — из Minecraft |
| Vulkan SDK | 1.4.363 (`VULKAN_SDK`: glslc, validation layers) |
| Отладка GPU | NVIDIA Nsight Graphics 2026.3 |

## Команды

```powershell
.\gradlew.bat build                                  # сборка: build/libs/pathtracer-*.jar
.\gradlew.bat vkProbe                                # проверка RTX-устройства и RT-расширений
.\gradlew.bat runClient                              # запуск игры с модом (Vulkan)
.\gradlew.bat runClient "-Ppathtracer.world=New World"  # сразу в сохранённый мир
.\gradlew.bat runClient -Ppathtracer.validation=true # то же с Vulkan validation layers
.\gradlew.bat packCheck                              # компиляция встроенного пака вне игры
.\gradlew.bat runClient -Ppathtracer.gpuav=true      # GPU-assisted validation (выход за буферы в шейдерах)
.\gradlew.bat runClient -Ppathtracer.debug=nocompact # сравнение VRAM без compaction BLAS секций
.\gradlew.bat runClient -Ppathtracer.debug=checktlas # отладка: проверка согласованности TLAS (медленно)
.\gradlew.bat runClient -Ppathtracer.zgc=true        # generational ZGC вместо G1
.\gradlew.bat genSources                             # декомпилированные исходники Minecraft для IDE
```

## Проверка вывода окна

Для профилирования проходов трассировки запустите `gradlew.bat runClient -Ppathtracer.profilePasses=true`. Agent Bridge публикует сглаженные значения времени GPU в `pt_status.timing.gpu_pass_ms`. В режиме NVIDIA поля `diffuse_or_rr_inputs` и `specular_or_rr_evaluate` измеряют подготовку входов и выполнение Ray Reconstruction соответственно.

Для проверки артефактов вывода сравни обычный `screenshot` Agent Bridge с захватом окна Windows. Команда сохраняет клиентскую область Minecraft. Нужен Python с Pillow 11.2.1 или новее. Для фонового захвата Vulkan установи пакет `windows-capture` версии 2.0.1 или новее. Захват не изменяет фокус окна.

```powershell
python tools/capture_minecraft_window.py run/agent-bridge/endpoint.json build/minecraft-window.png
```

## Структура

- `dev.pathtracer.core` — рендер-ядро, не зависит от классов Minecraft.
- `dev.pathtracer.mc` — интеграция с игрой (Fabric, миксины).
- `dev.pathtracer.tools` — утилиты разработки.
- [agent-bridge/](agent-bridge/README.md) — отдельный мод для тестирования игры ИИ-агентом (HTTP + MCP), только в dev-клиенте.

## Что умеет сейчас

- Трассировка через `VK_KHR_ray_query` включает прямой свет солнца, луны и светящихся блоков,
  цветные тени, диффузное непрямое освещение и отражения.
- BLAS на секцию 16³ (три геометрии: непрозрачная, вырезы с альфа-тестом, полупрозрачная).
  BLAS секций уплотняются после сборки. TLAS собирается каждый кадр.
  `pt_status.memory.section_blas_compaction_saved` показывает экономию на текущих BLAS секций в байтах.
- Сборка BLAS переиспользует staging и scratch по слотам кадра. UV блоков хранятся как
  пары UNORM16, поэтому статический квад занимает 72 байта. Геометрия сущностей хранит UV в float32.
- Встроенный пак использует ACES 2.0 SDR 100 нит (Rec.709) с выходом sRGB.
  Преобразование запечено через OpenColorIO в 3D LUT 65³, логарифмический вход охватывает
  линейные значения 0–1024 после экспозиции. Скрипт запекания — `tools/bake_aces_lut.py`
  (OpenColorIO 2.5.1 и NumPy).
- **Настройки → Настройки графики → HDR (Path Tracer)** переключает Vulkan-вывод на scRGB
  при доступности подходящего режима дисплея. Для мира используется отдельная LUT ACES 2.0
  HDR 1000 нит. Встроенный интерфейс сохраняет SDR-яркость, включая пиксели с прозрачными
  наложениями. При недоступности scRGB вывод автоматически остаётся в SDR.
- Ванильный режим **Границы чанков** рисуется поверх трассируемого кадра.
- Меши секций строятся ванильной тесселяцией в фоновых потоках, ближние секции первыми; изменения
  блоков приходят через `LevelExtractor.setSectionDirty`.
- Заставка загрузки ресурсов ждёт компиляцию выбранного пака, создание Vulkan-пайплайна
  и загрузку на GPU таблицы ACES и найденных карт LabPBR. При смене ресурспака LabPBR
  готовится по новой раскладке атласов. Текстуры без карт используют нейтральные карты 1×1.
- При выключенной трассировке мод пропускает подготовку своих ресурсов и сборку мешей.
  Сборка и уплотнение BLAS секций имеют отдельные бюджеты.
- LabPBR 1.3: атласы `_n`/`_s` той же раскладки, что и атлас блоков, пересобираются при перезагрузке ресурсов.
- Светящиеся блоки — точечные источники в сетке ячеек 16³ (до 64 источников на пиксель).
  Версии сетки по очереди используют два буфера. Новые данные копируются порциями до 2 МиБ
  за кадр, а шейдер получает новую версию после завершения копирования. Время публикации видно в
  `pt_status.timing.cpu.light_grid_upload`.
- Мод выключается сам, если игра не на Vulkan, GPU не NVIDIA RTX или установлен Iris (причина в чате).

В меню **Настройки → Шейдерпаки** можно выбрать один встроенный или внешний пак либо выключить
трассировку. Папки и ZIP читаются из `shaderpacks/pathtracer/`. Иконка внешнего пака — `pack.png`
рядом с `pack.json`. Выбор применяется кнопкой **Готово**.

Кнопка **Настройки шейдера** открывает параметры выбранного пака. Во встроенном паке здесь
настраиваются экспозиция, ACES 2.0, яркость непрямого света неба и параметры материалов.
В общих настройках графики доступны HDR-вывод, денойзер, отражения и качество диффузной трассировки.
На Windows x64 доступен [NVIDIA DLSS Ray Reconstruction](tools/ngx/README.md): NGX и модель
берутся из установленного драйвера, мод вызывает их из Java через Panama — ничего дополнительно
ставить не нужно.
**Применить** сохраняет значения и сразу обновляет активный пак. **Сбросить** возвращает
исходные значения в редакторе. Чтобы сохранить сброс, нажмите **Применить** или **Готово**.

От первого лица тело игрока отбрасывает трассируемую тень. Камера показывает ванильную руку,
а от третьего лица отображается обычная модель игрока.

Управление: **F7** — вкл/выкл трассировку (сцена остаётся в памяти, переключение мгновенное — для сравнения с ваниллой), **F8** — перекомпилировать пак. В dev-режиме пак
перекомпилируется сам при изменении исходников шейдеров. Настройки: `config/pathtracer.json`
(`pack`: `builtin` или имя папки/zip в `shaderpacks/pathtracer/`, `shaderPackOptions`: значения по идентификатору пака).

## Pack API v1 (кратко)

`pack.json` + пять точек расширения (GLSL), которые ядро встраивает в свой шейдер:

| Точка | Сигнатура |
|---|---|
| `material` | `PtSurface pt_material(PtMaterialInput m)` |
| `brdf` | `vec3 pt_brdf(PtSurface s, vec3 ng, vec3 wi, vec3 wo)` — BRDF·cos |
| `sky` | `vec3 pt_sky(vec3 dir)`, `vec3 pt_sun_irradiance()`, `vec3 pt_moon_irradiance()` |
| `lights` | `vec3 pt_block_light(vec3 color, float level, float dist)` |
| `tonemap` | `vec3 pt_tonemap(vec3 hdr)` |

Структуры и данные кадра (`pt.*`) — в [pt/api.glsl](src/main/resources/assets/pathtracer/shaders/pt/api.glsl),
эталонное декодирование LabPBR — в [pt/labpbr.glsl](src/main/resources/assets/pathtracer/shaders/pt/labpbr.glsl).
Для объявления настроек в GLSL добавьте `"options_file": "options.glsl"` в `pack.json`.
Пример из формата встроенного пака:

```glsl
// @group Image
#define PT_TONE_MAPPING true // [false true] Tone mapping | Uses the pack's tone mapping.
#define EXPOSURE 1.0 // [0.05..8.0] Exposure | Adjusts brightness before tone mapping.
#define QUALITY 2 // [1 2 4] Quality
```

`[false true]` даёт переключатель, `[min..max]` — ползунок, а список чисел — кнопку перебора
значений. После списка можно указать название и подсказку через `|`. Компилятор подставляет
выбранные значения как глобальные макросы, а логические значения передаёт как `0` или `1`
для `#if`. Файл можно подключить через `#include "options.glsl"` с тем же путём, что в манифесте.
Параметры, ранее заданные в `pack.json` через массив `options`, по-прежнему читаются.
[Объявления встроенного пака](src/main/resources/assets/pathtracer/shaderpacks/default/options.glsl).

Внешний пак может вызвать `pt_aces2_srgb(hdr)` из своей функции `pt_tonemap`. Функция
принимает линейный Rec.709 и возвращает уже закодированный sRGB.

Пак, чей `pt_block_light` возвращает ноль при расстоянии от `level + 1` и дальше, может объявить `PT_BLOCK_LIGHT_BOUNDED_RANGE` в GLSL-реализации источников света. Трассировщик отсечёт такие источники до вычисления расстояния и вызова функции пака.
Пак может объявить `PT_SKY_LIGHT_PERCENT` для усиления рассеянного света неба и
`PT_TONE_MAPPING` для переключения своего тонемаппинга. По умолчанию используются
200% и включённый тонемаппинг.

## Отличия от архитектуры на этом этапе

- Первичная видимость тоже через ray query, а не растровым G-buffer'ом (проход 3) — проще и без
  дублирования мешей; растровый G-buffer вернётся вместе с motion vectors для денойзера.
- Полупрозрачное (вода, стекло) пока рисуется как поверхность с альфа-тестом и не отбрасывает тени.
- Сущности, блочные сущности, предметы, текст и частицы трассируются (LabPBR-карты сущностей и любых атласов — `_n`/`_s` рядом с текстурой): их вершины перехватываются из ванильных `RenderTypeFeatureRenderer` и каждый кадр собираются в динамические BLAS; облака трассируются аналитически по `clouds.png`. Дождь пока не трассируется.
- Ванильный террейн под трассировкой не рисуется (меши ванилы продолжают строиться, чтобы F7 переключал мгновенно).
- `#include` раскрываются в Java: колбэки shaderc из нативного кода роняют JVM (LWJGL 3.4 + JDK 25).
- Ось Y нормалей LabPBR взята как DirectX (опция пака `LABPBR_NORMAL_OPENGL`) — **[проверить]**.
