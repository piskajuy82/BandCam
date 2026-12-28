<div align="center">
<img src="band/src/common/icon.png" width="104" alt="BandCam icon">

# BandCam

### Камера телефона — на твоём запястье
### Your phone camera. On your wrist.

![Android](https://img.shields.io/badge/Android-10%2B-8cd5c0?style=flat-square)
![Android release](https://img.shields.io/badge/APK-1.4.1-8cd5c0?style=flat-square)
![Band release](https://img.shields.io/badge/RPK-1.4.0-8cd5c0?style=flat-square)
![Platform](https://img.shields.io/badge/Xiaomi-Vela-8cd5c0?style=flat-square)

**[Скачать / Download](https://github.com/piskajuy82/BandCam/releases/latest)** · **[Что нового / Changelog](CHANGELOG.md)** · **[Автор / Author](https://github.com/piskajuy82)**

Превью · Фото · Видео · Зум · Таймер

</div>

> Проверено пользователем на Xiaomi Smart Band 11. Поддержка Band 9/10 не подтверждена тестированием. Лимиты FPS в таблице — настройки, а не гарантированная частота: результат зависит от связи, сцены и устройства.
>
> User-tested on Xiaomi Smart Band 11. Band 9/10 compatibility is not verified. FPS caps are targets, not guaranteed performance.

---
[Скачать APK и RPK / Download APK + RPK](https://github.com/piskajuy82/BandCam/releases/latest)

[Русский](#русский) · [English](#english)

## Русский

BandCam — видоискатель, зум, дистанционный затвор и запись видео для Android-телефона и Xiaomi Smart Band. Телефон кодирует превью камеры в компактный JPEG, передаёт его через Xiaomi Interconnect, а браслет показывает картинку и управляет съёмкой. Фото сохраняются в `Pictures/BandCam`, видео — в `Movies/BandCam`.

### Возможности

- **Живое превью на браслете** с настраиваемым буфером **0 / 200 / 450 мс** (по умолчанию 200 мс) и тремя фиксированными пресетами.
- **Единый затвор** на телефоне и браслете: короткое нажатие — фото (на браслете с таймером **0 / 3 / 10 с**), удержание — старт записи видео, повторное нажатие во время записи — остановка.
- **Запись и трансляция в фоне** — переключатель **«Снимать при блокировке»** (по умолчанию **вкл**): при блокировке или сворачивании экрана отвязывается только превью, а поток и запись продолжаются; полное завершение — кнопкой **«Остановить»** в уведомлении.
- **Зум** — ползунок на телефоне (0–100%), кнопки `−/+` (по 10%) и вертикальные свайпы на главном экране браслета.
- **Фокусировка касанием** по превью на телефоне (`CameraControl.startFocusAndMetering`).
- **Переключение основной / фронтальной камеры** (при смене камеры зум сбрасывается в 0%).
- **Синхронизация с браслетом** — отдельная строка статуса связи и кнопка **«Синхронизировать с браслетом»**.
- Чистый релизный интерфейс без отладочной телеметрии.

### Пресеты

| Режим | Базовый кадр | JPEG | Лимит FPS | Бюджет | Особенности |
| :--- | :---: | :---: | :---: | :---: | :--- |
| **Плавно** | `128×170` | 60% | 12 | 1500 Б | Адаптивное сжатие, пачки дельт |
| **Баланс** | `160×212` | 85% | 8 | 3400 Б | Адаптивное сжатие, префиксные дельты |
| **Качество** | `192×256` | 70% | 4 | 3400 Б | Максимальное разрешение, префиксные дельты |

Все сообщения Xiaomi Interconnect ограничены **≤3900 символов**; используется только JPEG с уникальными временными файлами кэша на браслете.

### Установка

1. Скачай оба файла из [Releases](https://github.com/piskajuy82/BandCam/releases/latest). В актуальном релизе идут **Android APK `1.4.1`** (`versionCode 21`) и **браслет RPK `1.4.0`** (`versionCode 21`).
2. Установи APK на телефон с Android 10+ и выдай разрешения на камеру, ближайшие устройства, уведомления и микрофон (для звука в видео).
3. Подключи браслет в совместимой версии Mi Fitness с поддержкой Interconnect и установи RPK через меню сторонних приложений.
4. Открой BandCam на телефоне, подтверди запрос Mi Fitness и запусти BandCam на браслете.

### Управление на браслете

- **Центральная кнопка:** тап — фото (с учётом таймера; повторный тап отменяет отсчёт); удержание — старт видео; тап во время записи — стоп видео.
- **Левая кнопка (`⇄`):** смена камеры (основная / фронтальная).
- **Правая кнопка (`⚙`):** выбор пресета, буфер `0 / 200 / 450 мс`, таймер `0 / 3 / 10 с`, «Назад» и подпись `Автор: piskajuy82`.
- **Зум:** кнопки `−/+` или свайпы вверх/вниз на главном экране.
- **Свайп справа налево:** назад из настроек, выход с главного экрана.

### Сборка

Требуются JDK 17, Gradle 8.10.2, Android SDK 35, Node.js 20 и `aiot-toolkit 2.0.5` (зависимость `xms-wearable-lib_*.aar` кладётся в `android/app/libs/`). Ключи подписи хранятся вне репозитория в `~/.android/bandcam-sign/{debug,release}`.

```powershell
# Android release APK
gradle -p android :app:assembleXiaomiRelease --offline --no-daemon --console=plain

# Band test & release RPK
cd band
node test/receiver.cjs
$env:BANDCAM_SIGN_ROOT = "<path-to-bandcam-sign>"
npm run release
```

---

## English

BandCam brings a live camera viewfinder, zoom, remote shutter and video recording to Xiaomi Smart Band. Your Android phone encodes compact JPEG previews over Xiaomi Interconnect while the band shows the feed and sends camera commands. Full-size photos are saved to `Pictures/BandCam` and videos to `Movies/BandCam`.

### Features

- **Live preview on your wrist** with a configurable **0 / 200 / 450 ms** playout buffer (200 ms default) and three fixed presets.
- **Unified shutter** on phone and band: tap for a photo (0 / 3 / 10 s timer on the band), hold to start video, tap again while recording to stop.
- **Background & lock-screen capture** — toggle **«Снимать при блокировке»** (on by default): locking or leaving the app only detaches the phone preview while streaming and video recording continue in the foreground service until you tap **«Остановить»** in the notification.
- **Zoom** — slider on the phone (0–100%), `−/+` buttons (10% steps) and vertical swipes on the band.
- **Tap-to-focus** on the phone preview (`CameraControl.startFocusAndMetering`).
- **Front / back camera switching** (resets zoom to 0%).
- **Connection status & manual sync button** for Xiaomi Interconnect.
- Clean release UI with no debug telemetry.

### Presets

| Preset | Base size | JPEG | FPS cap | Budget | Notes |
| :--- | :---: | :---: | :---: | :---: | :--- |
| **Smooth** (`Плавно`) | `128×170` | 60% | 12 | 1500 B | Adaptive compression, delta batches |
| **Balance** (`Баланс`) | `160×212` | 85% | 8 | 3400 B | Adaptive compression, prefix deltas |
| **Quality** (`Качество`) | `192×256` | 70% | 4 | 3400 B | Highest resolution, prefix deltas |

All Xiaomi Interconnect messages stay **≤3900 chars**; JPEG-only with unique temp cache files on the band.

### Installation

1. Download both files from [Releases](https://github.com/piskajuy82/BandCam/releases/latest): **Android APK `1.4.1`** (`versionCode 21`) and **band RPK `1.4.0`** (`versionCode 21`).
2. Install the APK on Android 10+ and grant camera, nearby devices, notifications and microphone permissions (mic is optional for video audio).
3. Pair your band in a Mi Fitness build with Interconnect support and install the RPK via the third-party apps menu.
4. Open BandCam on both devices and approve the Mi Fitness permission prompt.

### Structure

- `android/app/src/main/java/com/bandcam/app/` — `Protocol.kt`, `MainActivity.kt`, `CameraStreamService.kt`, `Encoder.kt`, `FramePump.kt`
- `android/app/src/xiaomi/java/com/bandcam/app/Transport.kt` — Xiaomi Interconnect transport
- `band/src/pages/index/index.ux`, `band/src/common/frames.js` — band QuickApp UI and frame assembler
- `band/test/receiver.cjs` — Node.js receiver test suite
- [docs/PROTOCOL.md](docs/PROTOCOL.md) · [CHANGELOG.md](CHANGELOG.md)

Target device tested: **Xiaomi Smart Band 11**. Compatibility depends on firmware and Mi Fitness version.

Автор / Author: **piskajuy82**
