<div align="center">
  <img src="icon_512.png" width="160" height="160" alt="Project Raccoon Enhanced icon">
  <h1>Project Raccoon Enhanced</h1>
  <p><strong>Resident Evil 2 for Android</strong><br>
  An independent Android launcher fork by <a href="https://github.com/CookieMonstaMan">CookieMonstaMan</a></p>
  <p>
    <img alt="Version 1.0" src="https://img.shields.io/badge/Version-1.0-cc2535?style=flat">
    <img alt="Android 10+" src="https://img.shields.io/badge/Android-10%2B-3d855b?style=flat">
    <img alt="ARM64" src="https://img.shields.io/badge/Architecture-ARM64--v8a-2875a8?style=flat">
    <img alt="Graphics DXVK Vulkan" src="https://img.shields.io/badge/Graphics-DXVK%20%2F%20Vulkan-b35c30?style=flat">
    <img alt="License MIT" src="https://img.shields.io/badge/License-MIT-666666?style=flat">
  </p>
  <p><a href="https://github.com/CookieMonstaMan/Project-Raccoon-Enhanced/releases/tag/v1.0">Download v1.0 / Скачать</a></p>
  <p><a href="#english">English</a> · <a href="#русский">Русский</a> · <a href="#credits--авторы">Credits</a></p>
</div>

---

## English

### Overview

Project Raccoon Enhanced builds on [Project Raccoon](https://github.com/XHYN-PH/project-raccoon) by XHYN_PH, which originated from the Android runtime by zwaetschge. It launches the PC version of Resident Evil 2 (2019) on Android.

### Enhanced features

- Redesigned launcher and Russian game settings
- Touch controls and gamepad-aware interface
- Display aspect ratio and resolution settings
- FSR scaling and ZeroFG frame generation

### Requirements

- ARM64 Android device, Android 10 or newer, with Vulkan support
- Your own legally obtained Resident Evil 2 PC files, using the DirectX 11 non-RT branch
- Free storage for the game and generated caches

Compatibility and performance depend on the GPU, driver and device. The upstream project has primarily been tested on Adreno hardware. Other GPUs may have limited compatibility. Long sessions can cause heating and reduced performance.

### Getting started

1. Download and install the APK from [Releases](https://github.com/CookieMonstaMan/Project-Raccoon-Enhanced/releases/tag/v1.0).
2. Open the launcher and select the game folder or ZIP containing `re2.exe`, `re_chunk_000.pak` and the matching game files and patches.
3. Wait for the import to finish.
4. Choose the resolution, frame rate and controls, then start the game.

The first launch may take longer while code and graphics caches are prepared. The game itself is not included.

### Project architecture

The launcher is implemented in Java. `Re2Activity` passes settings and window geometry to the native runtime. `DisplayResolution` calculates the render size, output rectangle and aspect-preserving viewport. `PadView` draws touch controls.

The native runtime supplies Win64 APIs and runs the game through the ARM64 JIT or a separately prepared AOT build. DXVK 1.9.2 or 2.6.9 translates D3D11 to Vulkan. The optional FSR 1.0 pass provides EASU upscaling and optional RCAS sharpening.

Experimental ZeroFG x2 uses the DXVK 2.6.9 backend. Its adaptive and priority modes interpolate frames when presentation and GPU resources allow. Generated frames do not increase the game's simulation rate. The display must have enough refresh headroom for the intended output.

### Source layout

| Path | Purpose |
| --- | --- |
| `android/app/` | Launcher, settings, importer and touch controls |
| `android/native/` | Android native entry point and integration |
| `runtime/` | Windows API compatibility and input |
| `jit/` | Rust code translation and AOT tooling |
| `gfx/dxvk/` | DXVK integration and presentation |
| `gfx/fsr/` | FSR shaders and viewport handling |
| `gfx/fg/` | ZeroFG bridge and presentation scheduling |
| `tools/` | Build and dependency scripts |

### Recommended ZeroFG setup

Select DXVK 2.6.9 and enable ZeroFG in the launcher before starting the game. For a 120 Hz display, try a 60 FPS game cap. Actual output depends on device refresh policy, GPU load and frame pacing. Use the FPS HUD and runtime logs to diagnose fallback or skipped generation.

### Troubleshooting

If the game crashes or displays incorrectly, export the runtime log from the launcher if available. Include your device model, GPU, Android version, launcher version, driver, renderer and steps to reproduce the issue. A screenshot helps with visual problems. Remove personal information from logs before sharing.

### Building

With the full source checkout, install the Android SDK, NDK 27.x and Rust toolchain. See the [upstream build notes](README.upstream.md). From the source root run `sh tools/build.sh --lazy`.

---

## Русский

### Обзор

Project Raccoon Enhanced основан на [Project Raccoon](https://github.com/XHYN-PH/project-raccoon) от XHYN_PH. Основой исходного проекта стал Android-рантайм zwaetschge. Лаунчер предназначен для запуска ПК-версии Resident Evil 2 (2019) на Android.

### Улучшения форка

- Обновлённый лаунчер и русское меню настроек игры
- Сенсорное управление и интерфейс с учётом подключения геймпада
- Настройки пропорций и разрешения
- Масштабирование FSR и генерация кадров ZeroFG

### Требования

- Устройство ARM64 с Android 10 или новее и поддержкой Vulkan
- Собственные легально полученные файлы ПК-версии Resident Evil 2 на ветке DirectX 11 без RT
- Свободное место для игры и кешей

Совместимость и производительность зависят от GPU, драйвера и устройства. Исходный проект преимущественно тестировался на Adreno. На других GPU возможны проблемы. При длительной игре устройство может нагреваться, а FPS снижаться.

### Первый запуск

1. Скачайте и установите APK из [Releases](https://github.com/CookieMonstaMan/Project-Raccoon-Enhanced/releases/tag/v1.0).
2. Выберите папку или ZIP с файлами `re2.exe`, `re_chunk_000.pak` и остальными файлами и патчами той же версии игры.
3. Дождитесь импорта.
4. Настройте разрешение, частоту кадров и управление, затем запустите игру.

Первый запуск может занять больше времени из-за подготовки кода и графических кешей. Файлы игры в комплект не входят.

### Архитектура проекта

Лаунчер написан на Java. `Re2Activity` передаёт настройки и геометрию окна нативному рантайму. `DisplayResolution` рассчитывает размер рендера, область вывода и viewport с сохранением пропорций. `PadView` отображает сенсорное управление.

Нативный рантайм реализует API Win64 и запускает игру через ARM64 JIT или отдельную AOT-сборку. DXVK 1.9.2 или 2.6.9 переводит D3D11 в Vulkan. Опциональный FSR 1.0 выполняет апскейл EASU и повышение резкости RCAS.

Экспериментальная генерация ZeroFG x2 работает с DXVK 2.6.9. Адаптивный и приоритетный режимы интерполируют кадры при наличии ресурсов GPU и очереди показа. Сгенерированные кадры не повышают частоту симуляции игры. Для вывода нужна достаточная частота обновления экрана.

### Структура исходников

| Путь | Назначение |
| --- | --- |
| `android/app/` | Лаунчер, настройки, импорт и сенсорное управление |
| `android/native/` | Нативная точка входа Android и интеграция |
| `runtime/` | Совместимость с API Windows и ввод |
| `jit/` | Трансляция кода на Rust и инструменты AOT |
| `gfx/dxvk/` | Интеграция DXVK и показ кадров |
| `gfx/fsr/` | Шейдеры FSR и обработка viewport |
| `gfx/fg/` | Связка с ZeroFG и планирование показа |
| `tools/` | Скрипты сборки и загрузки зависимостей |

### Настройка ZeroFG

Перед запуском выберите DXVK 2.6.9 и включите ZeroFG в лаунчере. Для экрана 120 Гц попробуйте ограничение игры в 60 FPS. Фактический вывод зависит от политики частоты экрана, нагрузки GPU и синхронизации кадров. Для диагностики пропусков используйте HUD и журнал рантайма.

### Диагностика

При сбое или графических ошибках экспортируйте журнал из лаунчера, если эта функция доступна. Укажите модель устройства, GPU, версию Android и лаунчера, драйвер, рендерер и шаги для воспроизведения. Для графических ошибок приложите скриншот. Перед отправкой удалите из журнала личные данные.

### Сборка

Для сборки полного дерева исходников установите Android SDK, NDK 27.x и Rust. См. [документацию исходного проекта](README.upstream.md). Из корня исходников выполните `sh tools/build.sh --lazy`.

---

## Screenshots / Скриншоты

### Launcher / Лаунчер

![Project Raccoon Enhanced launcher](launcher.jpg)

### Gameplay / Игровой процесс

<p align="center">
  <img src="gameplay-01.jpg" width="49%" alt="Gameplay with touch controls">
  <img src="gameplay-02.jpg" width="49%" alt="Gameplay in the police station">
  <img src="gameplay-03.jpg" width="49%" alt="Police station hall">
  <img src="gameplay-04.jpg" width="49%" alt="Police station balcony">
</p>

The HUD shows game FPS and generated frames separately. / HUD отдельно показывает игровые и сгенерированные кадры.

## Credits / Авторы

- [CookieMonstaMan](https://github.com/CookieMonstaMan) — fork maintainer / автор форка
- [XHYN_PH](https://github.com/XHYN-PH/project-raccoon) — Project Raccoon
- [zwaetschge](https://github.com/zwaetschge) — original Android runtime / исходный Android-рантайм
- [ZeroFGLabs](https://github.com/ZeroFGLabs/ZeroFG) — ZeroFG

[License](LICENSE) · [Third-party notices](THIRD_PARTY_NOTICES.md)

Resident Evil 2 belongs to its respective owners. This unofficial project is not affiliated with Capcom. / Неофициальный проект, не связанный с Capcom.
