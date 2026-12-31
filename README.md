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

1. Install the launcher APK when a build is available.
2. Open the launcher and select the game folder or ZIP containing `re2.exe`, `re_chunk_000.pak` and the matching game files and patches.
3. Wait for the import to finish.
4. Choose the resolution, frame rate and controls, then start the game.

The first launch may take longer while code and graphics caches are prepared. The game itself is not included.

### How it works

The runtime provides Windows functions on Android. Game CPU code is prepared for ARM64, while DXVK translates Direct3D 11 graphics to Vulkan. JIT prepares code as needed and caches it. AOT prepares code ahead of time and requires a separate build.

### Troubleshooting

If the game crashes or displays incorrectly, export the runtime log from the launcher if available. Include your device model, GPU, Android version, launcher version, driver, renderer and steps to reproduce the issue. A screenshot helps with visual problems. Remove personal information from logs before sharing.

### Building

Install the Android SDK and NDK. See the [original build documentation](README.upstream.md). From the project root run `sh tools/build.sh --lazy`.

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

1. Установите APK лаунчера, когда сборка будет доступна.
2. Выберите папку или ZIP с файлами `re2.exe`, `re_chunk_000.pak` и остальными файлами и патчами той же версии игры.
3. Дождитесь импорта.
4. Настройте разрешение, частоту кадров и управление, затем запустите игру.

Первый запуск может занять больше времени из-за подготовки кода и графических кешей. Файлы игры в комплект не входят.

### Как это работает

Рантайм предоставляет необходимые функции Windows на Android. Код игры подготавливается для ARM64, а DXVK переводит графические команды Direct3D 11 в Vulkan. JIT подготавливает код по мере необходимости и сохраняет кеш. AOT подготавливает код заранее и требует отдельной сборки.

### Диагностика

При сбое или графических ошибках экспортируйте журнал из лаунчера, если эта функция доступна. Укажите модель устройства, GPU, версию Android и лаунчера, драйвер, рендерер и шаги для воспроизведения. Для графических ошибок приложите скриншот. Перед отправкой удалите из журнала личные данные.

### Сборка

Установите Android SDK и NDK. См. [исходную документацию по сборке](README.upstream.md). Из корня проекта выполните `sh tools/build.sh --lazy`.

---

## Screenshots / Скриншоты

Screenshots will be added here. / Скриншоты будут добавлены позже.

## Credits / Авторы

- [CookieMonstaMan](https://github.com/CookieMonstaMan) — fork maintainer / автор форка
- [XHYN_PH](https://github.com/XHYN-PH/project-raccoon) — Project Raccoon
- [zwaetschge](https://github.com/zwaetschge) — original Android runtime / исходный Android-рантайм
- [ZeroFGLabs](https://github.com/ZeroFGLabs/ZeroFG) — ZeroFG

[License](LICENSE) · [Third-party notices](THIRD_PARTY_NOTICES.md)

Resident Evil 2 belongs to its respective owners. This unofficial project is not affiliated with Capcom. / Неофициальный проект, не связанный с Capcom.
