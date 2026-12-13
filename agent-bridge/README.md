# Agent Bridge

Отдельный Fabric-мод, через который ИИ-агент управляет запущенной игрой и проверяет её: создаёт
миры, ставит камеру, выполняет команды, снимает кадры прямо с GPU и читает логи и ошибки.
Работает только в dev-окружении (`gradlew runClient`) или при `"enabled": true` в
`config/agentbridge.json`. В релизный JAR мода трассировки не входит.

## Подключение

Сервер слушает только `127.0.0.1`, порт 25599 (если занят — следующий свободный до 25608).
Токен создаётся один раз: `run/agent-bridge/token.txt`. Актуальные адрес и токен —
`run/agent-bridge/endpoint.json`.

Подключить как MCP-сервер к Claude Code (один раз; токен взять из `token.txt`):

```powershell
claude mcp add --transport http minecraft http://127.0.0.1:25599/mcp --header "Authorization: Bearer <token>"
```

Обычный HTTP (для скриптов):

```powershell
curl.exe -s -X POST http://127.0.0.1:25599/api/get_state -H "Authorization: Bearer <token>"
curl.exe -s -X POST "http://127.0.0.1:25599/api/screenshot?raw=1" -H "Authorization: Bearer <token>" -d "{\"hud\":false}" -o shot.png
```

`GET /health` — без токена; `GET /api/tools` — список инструментов со схемами аргументов.

## Инструменты (этап 1)

| Инструмент | Что делает |
|---|---|
| `get_state` | Экран (`title`, `world_select`, `create_world`, `loading`, `loading_resources`, `in_game`, `pause`, `chat`, `inventory`, `options`, `death`, `disconnected`, `other`), мир загружен/готов, пауза, фокус, FPS |
| `get_player` | Позиция, yaw/pitch, измерение, режим, здоровье, полёт, блок под ногами, на что смотрит прицел |
| `get_world` | Имя, сид, время, погода, дальность прорисовки, чанки |
| `get_client` | Версия игры, бэкенд (Vulkan/OpenGL), GPU, окно, моды |
| `list_worlds` / `create_world` / `load_world` / `leave_world` / `quit_game` | Миры без прокликивания меню; `create_world`: `preset` normal/flat/large_biomes/amplified/single_biome_surface, режим, сид, читы |
| `set_camera` | Телепорт и/или поворот одним вызовом, ждёт применения (позиция через `/tp`, нужны читы) |
| `look_at`, `rotate` | Повернуть камеру на точку / относительно |
| `run_command` | Любая команда; возвращает ответ из чата |
| `screenshot` | Кадр из рендер-таргета игры (без фокуса окна), `hud`, `max_width`, `crop`; PNG в `run/agent-bridge/screenshots` |
| `wait_frames`, `wait_until` | Ожидание без блокировки игры: `world_ready`, `chunks_rendered`, `in_game`, `title`, `screen:<имя>`, `not_screen:<имя>` |
| `get_log`, `get_errors`, `get_chat` | Логи с курсором `since`; ошибки, исключения и сообщения валидации Vulkan (шум офлайн-клиента отфильтрован) |
| `get_options`, `set_option`, `apply_graphics_preset`, `set_window_size` | Настройки графики с немедленным применением (`fabulous` = максимум, `max_fps` 0 = без ограничения, `vsync`), размер окна для сравнимых кадров |
| `pt_status`, `pt_set_enabled`, `pt_reload_pack` | Регистрирует мод трассировки: счётчики сцены, время GPU (сборка структур, трассировка), CPU, FPS, VRAM (`pathtracer_total`, `vanilla_total`, `process_vram_usage` через `VK_EXT_memory_budget`); вкл/выкл трассировки для сравнения с ваниллой |
| `pt_frame_benchmark` | `action: "start"` начинает измерять отдельные кадры мира. `action: "finish"` возвращает число кадров, p99, время худшего кадра и этапы 12 самых длинных кадров. Вложенные этапы уже входят во время родительского этапа. Счётчик GC показывает изменение времени сборок JVM за интервал кадра. |
